package com.srmcem.fam.shield;

import com.srmcem.fam.config.FamProperties;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Module 2 - the anti-carding shield.
 *
 * <p>Turns the counters from P6 and P7 into one number in [0,1]. P9 decides what to do with
 * it; this class only judges.
 *
 * <p><strong>Combination.</strong> Signals are combined with a noisy-or,
 * {@code 1 - Π(1 - wᵢcᵢ)}, rather than a weighted average. An average dilutes: a single
 * saturated signal weighted 0.3 yields 0.3, so a textbook single-IP flood would score low
 * simply because the other four signals were quiet. Under noisy-or any one strong signal
 * carries on its own, and several compound without ever exceeding 1. That property is what
 * lets TC04 (one address, huge volume) and TC05 (many addresses, trivial volume) both cross
 * the line, despite looking nothing like each other.
 *
 * <p><strong>Thresholds are config, weights are not.</strong> Every threshold comes from
 * {@code fam.scoring.*} so a demonstration can be tuned without a rebuild. The weights below
 * are constants because they encode how much each signal is worth relative to the others -
 * a judgement about the design, not a knob to turn between runs.
 *
 * <p>Machine learning is future scope. This is threshold arithmetic, and
 * deliberately so: it is inspectable, which matters more here than being clever.
 */
@Component
public class AntiCardingShield {

    /*
      Weights cap what one saturated signal can contribute on its own.

      Card and cross-address sit highest because both are hard to explain innocently: one
      card retried repeatedly, or one browser behind many addresses. IP sits slightly lower
      because a college or an office behind a single NAT genuinely does produce concentrated
      traffic. Anomaly is lowest - it is suggestive rather than damning, and a privacy-minded
      user with a hardened browser must not be treated as an attacker on that alone.
    */
    private static final double W_IP_VELOCITY = 0.80;
    private static final double W_DEVICE_VELOCITY = 0.85;
    private static final double W_CARD_VELOCITY = 0.90;
    private static final double W_ADDRESS_SPREAD = 0.90;
    private static final double W_ANOMALY = 0.55;

    static final String C_IP = "ipVelocity";
    static final String C_DEVICE = "deviceVelocity";
    static final String C_CARD = "cardVelocity";
    static final String C_SPREAD = "crossAddress";
    static final String C_ANOMALY = "anomaly";

    private final VelocityEngine velocityEngine;
    private final FingerprintSpread fingerprintSpread;

    /** {@code velocityWindow}, in seconds. */
    private final int velocityWindow;
    private final FamProperties.Scoring config;

    public AntiCardingShield(
            VelocityEngine velocityEngine,
            FingerprintSpread fingerprintSpread,
            FamProperties properties) {
        this.velocityEngine = velocityEngine;
        this.fingerprintSpread = fingerprintSpread;
        this.velocityWindow = properties.velocityWindow();
        this.config = properties.scoring();
    }

    /**
     * Scores a request that has already been counted.
     *
     * <p>Takes the counts rather than fetching them, because {@code /txn/initiate} records
     * velocity in a single Redis round trip and re-reading the same windows here would
     * double the cost of the hot path for numbers already in hand.
     *
     * @param counts  per-dimension counts from {@link VelocityEngine#record}
     * @param device  the fingerprint from P6
     * @param ip      the resolved client address, used for cross-address correlation
     */
    public ShieldAssessment assess(
            Map<VelocityDimension, Long> counts, DeviceFingerprint device, String ip) {

        long ipVelocity = countOf(counts, VelocityDimension.IP);
        long deviceVelocity = countOf(counts, VelocityDimension.DEVICE);
        long cardVelocity = countOf(counts, VelocityDimension.CARD);

        long spread = device.isAbsent()
                ? 0L
                : fingerprintSpread.recordAndCount(device.shortId(), ip);

        Map<String, Double> components = new LinkedHashMap<>();
        components.put(C_IP, ratio(ipVelocity, config.ipVelocityThreshold()));
        components.put(C_DEVICE, ratio(deviceVelocity, config.deviceVelocityThreshold()));
        components.put(C_CARD, ratio(cardVelocity, config.cardVelocityThreshold()));
        components.put(C_SPREAD, ratio(spread, config.crossIpThreshold()));
        components.put(C_ANOMALY, anomalyScore(device));

        double score = noisyOr(components);
        boolean bot = score >= config.botThreshold();

        return new ShieldAssessment(
                score, bot, ipVelocity, deviceVelocity, cardVelocity, spread, components);
    }

    /** Combined risk in [0,1]. The {@code scoreRequest():double} of the design. */
    public double scoreRequest(
            Map<VelocityDimension, Long> counts, DeviceFingerprint device, String ip) {
        return assess(counts, device, ip).score();
    }

    /** Whether this request looks automated. The {@code flagBot():boolean} of the design. */
    public boolean flagBot(
            Map<VelocityDimension, Long> counts, DeviceFingerprint device, String ip) {
        return assess(counts, device, ip).bot();
    }

    /** Whether an already-computed score clears the bot threshold. */
    public boolean flagBot(double score) {
        return score >= config.botThreshold();
    }

    /** Width of the velocity window these counts were taken over, in seconds. */
    public int velocityWindow() {
        return velocityWindow;
    }

    /**
     * How suspicious the device itself looks, independent of volume. The strongest single
     * indication wins rather than accumulating, because these overlap heavily - a headless
     * browser trips several at once and should not be scored as though they were
     * independent observations.
     */
    private static double anomalyScore(DeviceFingerprint device) {
        double worst = 0.0;

        // An automation framework announcing itself. Trivial to hide, so its absence proves
        // nothing - but its presence is not something a real customer's browser reports.
        if (device.webdriverFlag()) {
            worst = Math.max(worst, 1.0);
        }
        // Nothing usable arrived and nothing could be derived: no canvas, no WebGL, no fonts.
        if (device.isAbsent()) {
            worst = Math.max(worst, 0.7);
        }
        // Headless images ship with almost no fonts. A real desktop has dozens.
        if (device.fontCount() == 0) {
            worst = Math.max(worst, 0.6);
        } else if (device.fontCount() < 5) {
            worst = Math.max(worst, 0.35);
        }
        // Canvas or WebGL refused to answer, which a stripped-down runtime tends to do.
        if (DeviceFingerprint.ABSENT.equals(device.canvas())
                || DeviceFingerprint.ABSENT.equals(device.webglRenderer())) {
            worst = Math.max(worst, 0.4);
        }
        return worst;
    }

    /**
     * Noisy-or over the weighted components. Reads as: the probability that at least one
     * signal is telling the truth, if each were independent. They are not entirely
     * independent, which is why the weights are conservative.
     */
    private static double noisyOr(Map<String, Double> components) {
        double survival = 1.0;
        survival *= 1.0 - W_IP_VELOCITY * components.get(C_IP);
        survival *= 1.0 - W_DEVICE_VELOCITY * components.get(C_DEVICE);
        survival *= 1.0 - W_CARD_VELOCITY * components.get(C_CARD);
        survival *= 1.0 - W_ADDRESS_SPREAD * components.get(C_SPREAD);
        survival *= 1.0 - W_ANOMALY * components.get(C_ANOMALY);
        return clamp(1.0 - survival);
    }

    private static double ratio(long observed, int threshold) {
        if (threshold <= 0) {
            return 0.0;
        }
        return clamp((double) observed / threshold);
    }

    private static double clamp(double value) {
        if (Double.isNaN(value)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static long countOf(Map<VelocityDimension, Long> counts, VelocityDimension d) {
        if (counts == null) {
            return 0L;
        }
        Long value = counts.get(d);
        return value == null ? 0L : value;
    }
}
