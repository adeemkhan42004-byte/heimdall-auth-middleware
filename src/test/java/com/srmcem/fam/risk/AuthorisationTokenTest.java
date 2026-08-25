package com.srmcem.fam.risk;

import static org.assertj.core.api.Assertions.assertThat;

import com.srmcem.fam.TestProperties;
import com.srmcem.fam.session.TransactionState;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The token is the only thing that reaches the processor, so what it refuses to sign matters
 * more than what it signs.
 */
class AuthorisationTokenTest {

    private final AuthorisationToken tokens =
            new AuthorisationToken(TestProperties.defaults());

    private static TransactionState state(Route route, boolean otp, boolean biometric) {
        return new TransactionState(
                "txn-42", new BigDecimal("9000.00"), route, otp, biometric,
                "demo-user", System.currentTimeMillis());
    }

    /* ------------------------------------------------------ what is refused */

    @Test
    @DisplayName("TC03: no token is issued for a correct OTP without the biometric")
    void tc03ProducesNoToken() {
        assertThat(tokens.issue(state(Route.OTP_WITH_STEP_UP, true, false), "m1"))
                .as("a refused step-up must not produce a token the processor might honour")
                .isEmpty();
    }

    @Test
    @DisplayName("no token without a verified OTP, biometric or not")
    void noTokenWithoutOtp() {
        assertThat(tokens.issue(state(Route.OTP_ONLY, false, false), "m1")).isEmpty();
        assertThat(tokens.issue(state(Route.OTP_WITH_STEP_UP, false, true), "m1")).isEmpty();
    }

    @Test
    @DisplayName("no token for a rejected transaction, however much was verified")
    void noTokenForRejectedRoute() {
        assertThat(tokens.issue(state(Route.REJECT, true, true), "m1")).isEmpty();
    }

    @Test
    void noTokenForNullState() {
        assertThat(tokens.issue(null, "m1")).isEmpty();
    }

    /* ------------------------------------------------------ what is issued */

    @Test
    @DisplayName("TC01: an OTP-only route that passed its code gets a token")
    void otpOnlyAuthorisedGetsToken() {
        assertThat(tokens.issue(state(Route.OTP_ONLY, true, false), "m1")).isPresent();
    }

    @Test
    @DisplayName("TC02: a step-up route with both factors gets a token")
    void stepUpSatisfiedGetsToken() {
        assertThat(tokens.issue(state(Route.OTP_WITH_STEP_UP, true, true), "m1")).isPresent();
    }

    /* -------------------------------------------------------- verification */

    @Test
    @DisplayName("an issued token verifies, and carries the transaction it authorised")
    void tokenRoundTrips() {
        String jwt = tokens.issue(state(Route.OTP_WITH_STEP_UP, true, true), "merchant-001")
                .orElseThrow();

        assertThat(tokens.verify(jwt)).isPresent().get().satisfies(v -> {
            assertThat(v.txnId()).isEqualTo("txn-42");
            assertThat(v.amount()).isEqualByComparingTo("9000.00");
            assertThat(v.route()).isEqualTo(Route.OTP_WITH_STEP_UP);
            assertThat(v.merchantId()).isEqualTo("merchant-001");
            assertThat(v.expiresAt()).isAfter(Instant.now());
        });
    }

    @Test
    @DisplayName("a tampered payload no longer verifies")
    void tamperedTokenIsRejected() {
        String jwt = tokens.issue(state(Route.OTP_ONLY, true, false), "m1").orElseThrow();
        String[] parts = jwt.split("\\.");

        // Re-encode a payload claiming a different transaction, keeping the old signature.
        String forgedPayload = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"txn-other\"}".getBytes());
        String forged = parts[0] + "." + forgedPayload + "." + parts[2];

        assertThat(tokens.verify(forged)).isEmpty();
    }

    @Test
    @DisplayName("an unsigned token is rejected - the classic alg:none bypass")
    void unsignedTokenIsRejected() {
        var b64 = java.util.Base64.getUrlEncoder().withoutPadding();
        String header = b64.encodeToString("{\"alg\":\"none\"}".getBytes());
        String payload = b64.encodeToString(
                "{\"iss\":\"heimdall-fam\",\"sub\":\"txn-42\"}".getBytes());

        assertThat(tokens.verify(header + "." + payload + ".")).isEmpty();
    }

    @Test
    @DisplayName("a token signed with a different key is rejected")
    void wrongKeyIsRejected() {
        AuthorisationToken other = new AuthorisationToken(
                TestProperties.withDomain("someone-elses-domain.example"));

        String theirs = other.issue(state(Route.OTP_ONLY, true, false), "m1").orElseThrow();

        assertThat(tokens.verify(theirs)).isEmpty();
    }

    @Test
    void rubbishIsRejectedRatherThanThrowing() {
        assertThat(tokens.verify("not-a-token")).isEmpty();
        assertThat(tokens.verify("")).isEmpty();
    }

    @Test
    @DisplayName("tokens are short-lived - a captured one is worthless quickly")
    void tokenIsShortLived() {
        assertThat(tokens.lifetime().toSeconds()).isLessThanOrEqualTo(120);
    }
}
