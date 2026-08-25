package com.srmcem.fam.shield;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the shield concluded about one request, and why.
 *
 * <p>The component scores are kept alongside the total on purpose. P9 logs every decision
 * with its components, and a bare number is unarguable in the wrong way: when a legitimate
 * customer is blocked, "score 0.87" explains nothing, while "cross-address 1.0, everything
 * else 0" points straight at the cause.
 *
 * @param score        combined risk in [0,1]
 * @param bot          true when {@code score} reached {@code fam.scoring.bot-threshold}
 * @param ipVelocity   attempts from this address within the velocity window
 * @param deviceVelocity attempts from this device within the velocity window
 * @param cardVelocity attempts against this card hash within the velocity window
 * @param addressSpread distinct addresses this device has used within the longer horizon
 * @param components   each normalised signal in [0,1], by name, for logging
 */
public record ShieldAssessment(
        double score,
        boolean bot,
        long ipVelocity,
        long deviceVelocity,
        long cardVelocity,
        long addressSpread,
        Map<String, Double> components) {

    public ShieldAssessment {
        components = components == null
                ? Map.of()
                : Map.copyOf(new LinkedHashMap<>(components));
    }

    /** The signal that contributed most, for a one-line explanation of a decision. */
    public String dominantSignal() {
        return components.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .filter(e -> e.getValue() > 0.0)
                .map(Map.Entry::getKey)
                .orElse("none");
    }

    /** Compact form for a log line: {@code 0.91 bot [crossAddress=1.00 device=0.53]}. */
    public String summary() {
        StringBuilder sb = new StringBuilder(String.format("%.2f", score));
        if (bot) {
            sb.append(" BOT");
        }
        sb.append(" [");
        boolean first = true;
        for (Map.Entry<String, Double> e : components.entrySet()) {
            if (e.getValue() <= 0.0) {
                continue;
            }
            if (!first) {
                sb.append(' ');
            }
            sb.append(e.getKey()).append('=').append(String.format("%.2f", e.getValue()));
            first = false;
        }
        return sb.append(']').toString();
    }
}
