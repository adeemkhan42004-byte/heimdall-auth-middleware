package com.srmcem.fam.session;

import com.srmcem.fam.risk.Route;
import java.math.BigDecimal;

/**
 * What a transaction has satisfied so far, measured against what its route demands.
 *
 * <p>This type exists because of TC03. Before P11, verifying the OTP was the end of the
 * story - a correct code meant an authorised payment. That is exactly the assumption TC03
 * is designed to break: a stolen device can produce a perfectly valid OTP, because the code
 * arrives on the device the thief is holding.
 *
 * <p>So authorisation is no longer an event, it is a state, and {@link #isAuthorised()} is
 * the single place that decides it.
 *
 * @param txnId             the transaction
 * @param amount            value, which may have forced step-up regardless of risk
 * @param route             what the decision engine demanded at initiate time
 * @param otpVerified       whether the one-time code has been accepted
 * @param biometricVerified whether an assertion from a registered authenticator has been
 *                          verified for <strong>this</strong> transaction
 * @param userId            whose authenticator is expected
 * @param createdAtEpochMs  when the transaction started
 */
public record TransactionState(
        String txnId,
        BigDecimal amount,
        Route route,
        boolean otpVerified,
        boolean biometricVerified,
        String userId,
        long createdAtEpochMs) {

    /**
     * Whether this transaction may complete.
     *
     * <p><strong>Fails closed.</strong> Every path returns false unless a requirement has
     * been positively satisfied - there is no branch that authorises by falling through. A
     * step-up route without a verified assertion is refused however correct the OTP was,
     * which is TC03 stated as code.
     */
    public boolean isAuthorised() {
        if (!otpVerified) {
            return false;
        }
        if (route == null) {
            // An unknown route cannot be shown to be satisfied, so it is not satisfied.
            return false;
        }
        if (route == Route.REJECT) {
            return false;
        }
        if (route.requiresStepUp()) {
            return biometricVerified;
        }
        return true;
    }

    /** Whether this transaction is waiting on a biometric confirmation. */
    public boolean awaitingStepUp() {
        return otpVerified && route != null && route.requiresStepUp() && !biometricVerified;
    }

    public TransactionState withOtpVerified() {
        return new TransactionState(
                txnId, amount, route, true, biometricVerified, userId, createdAtEpochMs);
    }

    public TransactionState withBiometricVerified() {
        return new TransactionState(
                txnId, amount, route, otpVerified, true, userId, createdAtEpochMs);
    }
}
