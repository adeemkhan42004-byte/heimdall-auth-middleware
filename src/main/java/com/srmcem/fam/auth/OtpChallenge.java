package com.srmcem.fam.auth;

import java.time.Duration;

/**
 * A freshly issued OTP challenge.
 *
 * <p>Carries the code itself, so this type must never be serialised into an HTTP response.
 * It exists to hand the code to the delivery channel (email, from P4) and nowhere else.
 *
 * @param txnId       the transaction this challenge authenticates
 * @param challengeId identifier for this particular challenge, distinct from the transaction
 *                    so that a later step-up can be bound to it (P11)
 * @param code        the one-time code, plaintext, alive only for {@code ttl}
 * @param ttl         how long the code remains valid
 */
public record OtpChallenge(String txnId, String challengeId, String code, Duration ttl) {
}
