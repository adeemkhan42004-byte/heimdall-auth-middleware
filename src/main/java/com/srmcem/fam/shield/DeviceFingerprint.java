package com.srmcem.fam.shield;

import com.srmcem.fam.model.TransactionRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;

/**
 * The device behind a transaction, as one stable id plus the signals it was derived from.
 *
 * <p>This is the signal that catches TC05. Distributed low-and-slow card testing spreads a
 * few attempts across many source IPs, so no per-IP counter ever crosses a threshold. One
 * fingerprint appearing across many IPs is the thing that stays visible, and P8 scores
 * exactly that.
 *
 * <p>The id is computed client-side from a canvas raster, the WebGL vendor and renderer, the
 * installed font subset and stable platform facts. It is never trusted blindly: a caller can
 * send whatever it likes, so the id is treated as a correlation handle, not as identity.
 * That is why it can be absent - a hardened browser or a blocked probe still gets a
 * transaction, scored with less to go on.
 */
public record DeviceFingerprint(
        String id,
        String canvas,
        String webglVendor,
        String webglRenderer,
        int fontCount,
        String platform,
        String timezone,
        boolean webdriverFlag,
        boolean present) {

    /** Placeholder id for a request that carried no usable fingerprint. */
    public static final String ABSENT = "unknown";

    static final String KEY_ID = "fingerprint";
    static final String KEY_CANVAS = "canvas";
    static final String KEY_WEBGL_VENDOR = "webglVendor";
    static final String KEY_WEBGL_RENDERER = "webglRenderer";
    static final String KEY_FONT_COUNT = "fontCount";
    static final String KEY_PLATFORM = "platform";
    static final String KEY_TZ = "tz";
    static final String KEY_WEBDRIVER = "webdriver";

    /** A fingerprint id is a hex digest; anything else is treated as absent. */
    private static final int MIN_ID_LENGTH = 16;

    /**
     * Reads the fingerprint out of a transaction's device signals.
     *
     * <p>When the client sent no id but did send signals, one is derived server-side from
     * what did arrive. A caller that strips the id to avoid correlation therefore does not
     * escape correlation - it just gets a coarser handle.
     */
    public static DeviceFingerprint from(TransactionRequest request) {
        Map<String, String> signals =
                request == null ? Map.of() : request.deviceSignals();

        String claimed = trimmed(signals.get(KEY_ID));
        boolean usable = claimed != null && claimed.length() >= MIN_ID_LENGTH;

        String id;
        boolean present;
        if (usable) {
            id = claimed.toLowerCase();
            present = true;
        } else {
            String derived = deriveFrom(signals);
            id = derived == null ? ABSENT : derived;
            present = false;
        }

        return new DeviceFingerprint(
                id,
                orAbsent(signals.get(KEY_CANVAS)),
                orAbsent(signals.get(KEY_WEBGL_VENDOR)),
                orAbsent(signals.get(KEY_WEBGL_RENDERER)),
                parseInt(signals.get(KEY_FONT_COUNT)),
                orAbsent(signals.get(KEY_PLATFORM)),
                orAbsent(signals.get(KEY_TZ)),
                "true".equalsIgnoreCase(trimmed(signals.get(KEY_WEBDRIVER))),
                present);
    }

    /** True when nothing usable arrived and nothing could be derived either. */
    public boolean isAbsent() {
        return ABSENT.equals(id);
    }

    /**
     * Short form for logs and for Redis key suffixes. The full digest is long and adds
     * nothing to a velocity key, where collisions across 16 hex characters are not a
     * practical concern at this scale.
     */
    public String shortId() {
        return id.length() <= 16 ? id : id.substring(0, 16);
    }

    private static String deriveFrom(Map<String, String> signals) {
        String material = String.join("|",
                orAbsent(signals.get(KEY_CANVAS)),
                orAbsent(signals.get(KEY_WEBGL_VENDOR)),
                orAbsent(signals.get(KEY_WEBGL_RENDERER)),
                orAbsent(signals.get(KEY_PLATFORM)),
                orAbsent(signals.get(KEY_TZ)),
                orAbsent(signals.get("screen")),
                orAbsent(signals.get("ua")));
        if (material.chars().allMatch(c -> c == '|' || c == 'u' || c == 'n'
                || c == 'k' || c == 'o' || c == 'w' || c == 'n')) {
            return null;   // nothing but placeholders
        }
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return HexFormat.of()
                    .formatHex(sha.digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is required of every JVM; unreachable in practice.
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String orAbsent(String value) {
        String t = trimmed(value);
        return t == null ? ABSENT : t;
    }

    private static String trimmed(String value) {
        if (value == null) {
            return null;
        }
        String t = value.trim();
        return t.isEmpty() ? null : t;
    }

    private static int parseInt(String value) {
        String t = trimmed(value);
        if (t == null) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(t));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof DeviceFingerprint f && Objects.equals(id, f.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
