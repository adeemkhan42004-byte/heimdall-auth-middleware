package com.srmcem.fam.auth;

/**
 * Outcome of an OTP verification attempt.
 *
 * <p>The design gives {@code verifyOTP()} a boolean return. A boolean cannot distinguish "wrong
 * code, two tries left" from "attempt cap reached" from "the challenge expired", and the P3
 * checkpoint requires all three to be told apart, so the richer type is returned instead and
 * {@link #verified()} preserves the boolean reading.
 *
 * @param outcome            what happened
 * @param attemptsRemaining  guesses left before the challenge locks; zero once locked or
 *                           expired
 */
public record VerificationResult(Outcome outcome, int attemptsRemaining) {

    public enum Outcome {
        /** Correct code. The challenge has been deleted and cannot be replayed. */
        VERIFIED,
        /** Wrong code, and at least one attempt remains. */
        INVALID,
        /** Attempt cap reached. The challenge is dead even if the next guess is right. */
        LOCKED,
        /** No such challenge: the TTL elapsed, or it was already used. */
        EXPIRED
    }

    public static VerificationResult verified() {
        return new VerificationResult(Outcome.VERIFIED, 0);
    }

    public static VerificationResult invalid(int attemptsRemaining) {
        return new VerificationResult(Outcome.INVALID, attemptsRemaining);
    }

    public static VerificationResult locked() {
        return new VerificationResult(Outcome.LOCKED, 0);
    }

    public static VerificationResult expired() {
        return new VerificationResult(Outcome.EXPIRED, 0);
    }

    /** True only for {@link Outcome#VERIFIED} - the boolean reading of the original signature. */
    public boolean isVerified() {
        return outcome == Outcome.VERIFIED;
    }
}
