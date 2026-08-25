package com.srmcem.fam.auth;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Answer to {@code POST /txn/verify-otp}.
 *
 * @param status            VERIFIED, STEP_UP_REQUIRED, INVALID, LOCKED or EXPIRED.
 *                          STEP_UP_REQUIRED is NOT a success: the code was correct, and the
 *                          transaction is still unauthorised. That distinction is TC03
 * @param attemptsRemaining present only while guesses remain
 * @param message           short human-readable explanation for the checkout page
 * @param reference         the processor's own identifier for the payment, shown on the
 *                          confirmation so the customer - and an examiner - can match it
 *                          against the processor's dashboard. Absent on any outcome that
 *                          never reached a processor
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record VerifyOtpResponse(
        String status, Integer attemptsRemaining, String message, String reference) {

    /** The code was right, and the payment still cannot proceed without a biometric. */
    static VerifyOtpResponse stepUpRequired() {
        return new VerifyOtpResponse(
                "STEP_UP_REQUIRED", null,
                "Code accepted. Confirm with your fingerprint to complete this payment.", null);
    }

    static VerifyOtpResponse from(VerificationResult result) {
        return switch (result.outcome()) {
            case VERIFIED -> new VerifyOtpResponse(
                    "VERIFIED", null, "Code accepted.", null);
            case INVALID -> new VerifyOtpResponse(
                    "INVALID", result.attemptsRemaining(),
                    "Incorrect code. " + result.attemptsRemaining() + " attempt(s) remaining.", null);
            case LOCKED -> new VerifyOtpResponse(
                    "LOCKED", 0,
                    "Too many incorrect attempts. Start a new transaction.", null);
            case EXPIRED -> new VerifyOtpResponse(
                    "EXPIRED", null,
                    "This code has expired or was already used. Start a new transaction.", null);
        };
    }
}
