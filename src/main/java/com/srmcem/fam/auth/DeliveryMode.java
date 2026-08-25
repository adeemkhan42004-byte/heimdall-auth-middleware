package com.srmcem.fam.auth;

/**
 * Whether OTP messages actually leave the building.
 *
 * <p>Exists because load and attack simulation drive thousands of transactions through
 * {@code /txn/initiate}, and every one of those would otherwise send a real message. A
 * provider quota is exhausted long before the run finishes, and the run ends up measuring
 * the mail provider rather than the middleware.
 *
 * <p>It is a deliberate switch rather than a silent optimisation: a run with delivery off
 * must be visibly different from one with it on, because a demonstration that quietly sent
 * nothing would be worthless.
 */
public enum DeliveryMode {

    /** Normal operation. Messages are sent over the configured channel. */
    EMAIL,

    /**
     * Nothing is sent. Codes are still generated and still stored in Redis with their TTL,
     * so verification works exactly as normal for anyone who can read the code from Redis.
     * For load runs (P15) and bot simulation, where no one reads the code at all.
     */
    NONE
}
