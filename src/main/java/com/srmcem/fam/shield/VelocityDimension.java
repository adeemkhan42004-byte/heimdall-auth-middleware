package com.srmcem.fam.shield;

import com.srmcem.fam.session.SessionStore;

/**
 * What a velocity window is counted against.
 *
 * <p>Three dimensions, because carding traffic hides from any one of them:
 *
 * <ul>
 *   <li>{@link #IP} catches the naive flood - many attempts from one source (TC04). It is
 *       also the easiest to evade, which is why it is not alone.
 *   <li>{@link #DEVICE} catches the same browser spread across many IPs at a low per-IP
 *       rate. Nothing in a per-IP counter ever fires on that traffic (TC05).
 *   <li>{@link #CARD} catches one card being retried across sources - the signature of a
 *       stolen number being validated.
 * </ul>
 */
public enum VelocityDimension {

    /** Hash of the processor token. Never a PAN - no card number reaches this server. */
    CARD("card"),

    /** Client source address, as resolved from the proxy chain. */
    IP("ip"),

    /** Browser/device fingerprint id from P6. */
    DEVICE("device");

    private static final String PREFIX = SessionStore.EPHEMERAL_PREFIX + "velocity:";

    private final String slug;

    VelocityDimension(String slug) {
        this.slug = slug;
    }

    /** Redis key for one subject in this dimension. Always ephemeral, always TTL'd. */
    public String keyFor(String subject) {
        return PREFIX + slug + ":" + subject;
    }

    public String slug() {
        return slug;
    }
}
