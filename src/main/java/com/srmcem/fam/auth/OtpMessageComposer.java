package com.srmcem.fam.auth;

import com.srmcem.fam.config.FamProperties;
import org.springframework.stereotype.Component;

/**
 * Builds the OTP message body.
 *
 * <p>This class exists for one line: the last one. Both the WebOTP API on Android/Chrome and
 * iOS Security Code AutoFill will only offer a code to a page when the message ends with an
 * origin-bound suffix of exactly this shape:
 *
 * <pre>
 * &#64;example.com #123456
 * </pre>
 *
 * <p>Three rules the browser enforces silently - it does not warn, it simply never offers the
 * code:
 *
 * <ul>
 *   <li>the suffix must be the <strong>last line</strong> of the message
 *   <li>the domain must match the page's origin <strong>exactly</strong>, with no scheme and
 *       no trailing slash
 *   <li>the {@code @} and {@code #} markers are required, separated by a single space
 * </ul>
 *
 * <p>The sender does not matter. Only the format does, which is why the same body works for
 * an SMS typed by hand from a second handset.
 */
@Component
public class OtpMessageComposer {

    private final String staticDomain;
    private final String brandName;

    public OtpMessageComposer(FamProperties properties) {
        this.staticDomain = normaliseDomain(properties.staticDomain());
        this.brandName = properties.brandName();
    }

    /**
     * Subject line for the email channel. The code is included because both Android and iOS
     * will surface it in a notification preview, saving the customer opening the message.
     */
    public String subject(OtpChallenge challenge) {
        return brandName + " verification code: " + challenge.code();
    }

    /** Product name shown to customers. */
    public String brandName() {
        return brandName;
    }

    /**
     * The full message body, ending in the origin-bound suffix.
     *
     * <p>The code appears twice on purpose: once in prose for a human reading it, and once in
     * the suffix for the browser parsing it. Removing either breaks one of those two readers.
     */
    public String body(OtpChallenge challenge) {
        long minutes = Math.max(1, challenge.ttl().toMinutes());
        return """
                Your %s verification code is %s.

                It expires in %d minute(s) and can be used once. If you did not
                start this payment, ignore this message - no action is needed.

                @%s #%s"""
                .formatted(brandName, challenge.code(), minutes, staticDomain, challenge.code());
    }

    /** The suffix alone, exposed so tests can assert its exact shape. */
    public String originBoundSuffix(String code) {
        return "@" + staticDomain + " #" + code;
    }

    /** The domain the suffix is bound to, after normalisation. */
    public String staticDomain() {
        return staticDomain;
    }

    /**
     * Strips anything the browser will not tolerate. A configured value of
     * {@code https://example.com/} would silently break auto-fill, so it is corrected here
     * rather than trusted.
     */
    private static String normaliseDomain(String configured) {
        String domain = configured == null ? "" : configured.trim();
        domain = domain.replaceFirst("^[a-zA-Z][a-zA-Z0-9+.-]*://", "");
        while (domain.endsWith("/")) {
            domain = domain.substring(0, domain.length() - 1);
        }
        if (domain.isBlank()) {
            throw new IllegalStateException(
                    "fam.static-domain must be set; the OTP suffix and the WebAuthn RP ID "
                            + "both derive from it");
        }
        return domain;
    }
}
