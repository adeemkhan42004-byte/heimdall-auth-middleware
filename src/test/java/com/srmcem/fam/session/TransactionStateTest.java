package com.srmcem.fam.session;

import static org.assertj.core.api.Assertions.assertThat;

import com.srmcem.fam.risk.Route;
import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * TC03 stated as a unit test.
 *
 * <p>{@code isAuthorised()} is the single arbiter of whether a payment may complete, so its
 * truth table is the most important one in the project. Every case here is a way a
 * transaction might try to be authorised without having earned it.
 */
class TransactionStateTest {

    private static TransactionState state(
            Route route, boolean otp, boolean biometric) {
        return new TransactionState(
                "txn-1", new BigDecimal("9000.00"), route, otp, biometric,
                "demo-user", System.currentTimeMillis());
    }

    /* --------------------------------------------------------------- TC03 */

    @Test
    @DisplayName("TC03: valid OTP, biometric withheld, step-up route -> NOT authorised")
    void tc03_validOtpWithoutBiometricIsRefused() {
        TransactionState stolen = state(Route.OTP_WITH_STEP_UP, true, false);

        assertThat(stolen.otpVerified())
                .as("the code really was correct - a stolen device receives it")
                .isTrue();
        assertThat(stolen.isAuthorised())
                .as("and the payment is still refused")
                .isFalse();
        assertThat(stolen.awaitingStepUp()).isTrue();
    }

    @Test
    @DisplayName("TC03 completed: OTP and biometric together -> authorised")
    void bothFactorsAuthorise() {
        assertThat(state(Route.OTP_WITH_STEP_UP, true, true).isAuthorised()).isTrue();
    }

    @Test
    @DisplayName("a biometric alone does NOT authorise - it is additive, not a replacement")
    void biometricAloneIsNotEnough() {
        assertThat(state(Route.OTP_WITH_STEP_UP, false, true).isAuthorised()).isFalse();
        assertThat(state(Route.OTP_ONLY, false, true).isAuthorised()).isFalse();
    }

    /* ------------------------------------------------------- the easy path */

    @Test
    @DisplayName("TC01: low risk, ordinary value, correct OTP -> authorised on OTP alone")
    void tc01_otpOnlyRouteCompletesOnOtp() {
        TransactionState s = state(Route.OTP_ONLY, true, false);

        assertThat(s.isAuthorised()).isTrue();
        assertThat(s.awaitingStepUp()).isFalse();
    }

    @Test
    void nothingVerifiedIsNotAuthorised() {
        assertThat(state(Route.OTP_ONLY, false, false).isAuthorised()).isFalse();
        assertThat(state(Route.OTP_WITH_STEP_UP, false, false).isAuthorised()).isFalse();
    }

    /* ------------------------------------------------------- failing closed */

    @Test
    @DisplayName("a rejected route can never be authorised, whatever was verified")
    void rejectedRouteStaysRejected() {
        assertThat(state(Route.REJECT, true, true).isAuthorised()).isFalse();
    }

    @Test
    @DisplayName("an unknown route fails closed rather than defaulting to permitted")
    void nullRouteFailsClosed() {
        assertThat(state(null, true, true).isAuthorised()).isFalse();
        assertThat(state(null, true, false).awaitingStepUp()).isFalse();
    }

    /* -------------------------------------------------------- transitions */

    @Test
    @DisplayName("marking the OTP verified does not quietly satisfy the biometric")
    void otpTransitionDoesNotGrantBiometric() {
        TransactionState after = state(Route.OTP_WITH_STEP_UP, false, false).withOtpVerified();

        assertThat(after.otpVerified()).isTrue();
        assertThat(after.biometricVerified()).isFalse();
        assertThat(after.isAuthorised()).isFalse();
    }

    @Test
    @DisplayName("marking the biometric verified does not quietly satisfy the OTP")
    void biometricTransitionDoesNotGrantOtp() {
        TransactionState after =
                state(Route.OTP_WITH_STEP_UP, false, false).withBiometricVerified();

        assertThat(after.biometricVerified()).isTrue();
        assertThat(after.otpVerified()).isFalse();
        assertThat(after.isAuthorised()).isFalse();
    }

    @Test
    @DisplayName("transitions preserve the route and amount - neither can be edged downward")
    void transitionsPreserveTheDecision() {
        TransactionState s = state(Route.OTP_WITH_STEP_UP, false, false)
                .withOtpVerified()
                .withBiometricVerified();

        assertThat(s.route()).isEqualTo(Route.OTP_WITH_STEP_UP);
        assertThat(s.amount()).isEqualByComparingTo("9000.00");
        assertThat(s.txnId()).isEqualTo("txn-1");
        assertThat(s.userId()).isEqualTo("demo-user");
    }
}
