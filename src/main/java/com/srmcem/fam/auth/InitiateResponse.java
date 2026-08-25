package com.srmcem.fam.auth;

/**
 * Answer to {@code POST /txn/initiate}.
 *
 * <p>Deliberately does not carry the OTP. The code travels only over the delivery channel;
 * returning it here would defeat the entire factor.
 *
 * @param txnId            identifier the client quotes when verifying
 * @param challengeId      identifier of this OTP challenge
 * @param otpLength        digits to expect, so the input can size itself
 * @param expiresInSeconds lifetime of the code
 * @param maxAttempts      guesses allowed before the transaction locks
 * @param stepUpRequired   whether biometric confirmation will also be demanded, so the
 *                         page can prepare for it. Deliberately the ONLY risk information
 *                         returned: the score, the level and the component signals all stay
 *                         server-side, because telling a caller how close it came to being
 *                         blocked hands an attacker a free oracle to tune against
 */
public record InitiateResponse(
        String txnId,
        String challengeId,
        int otpLength,
        long expiresInSeconds,
        int maxAttempts,
        boolean stepUpRequired) {
}
