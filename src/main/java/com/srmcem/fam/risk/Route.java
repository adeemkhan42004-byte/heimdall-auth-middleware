package com.srmcem.fam.risk;

/**
 * What actually happens to a transaction.
 *
 * <p>Distinct from {@link RiskLevel} because the mapping is not one-to-one: a perfectly
 * ordinary high-value transaction is LOW risk and still takes the step-up route, on value
 * alone.
 */
public enum Route {

    /** Auto-filled OTP and nothing more. The frictionless path, and the common case. */
    OTP_ONLY,

    /**
     * OTP <strong>and</strong> a biometric confirmation. Additive, never a replacement -
     * the code must still be correct. Wired to the WebAuthn gate at P11.
     */
    OTP_WITH_STEP_UP,

    /** Refused. No code is issued and nothing reaches the processor. */
    REJECT;

    /** Whether this route demands biometric confirmation before the payment completes. */
    public boolean requiresStepUp() {
        return this == OTP_WITH_STEP_UP;
    }
}
