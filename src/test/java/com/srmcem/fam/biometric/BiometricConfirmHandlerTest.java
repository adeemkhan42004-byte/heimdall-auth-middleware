package com.srmcem.fam.biometric;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.srmcem.fam.risk.Route;
import com.srmcem.fam.session.SessionStore;
import com.srmcem.fam.session.TransactionState;
import com.srmcem.fam.session.TransactionStateStore;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The step-up gate against real Redis.
 *
 * <p>A genuine assertion cannot be forged in a test - it needs hardware holding a private
 * key - so what is asserted here is every way an assertion can be <em>refused</em>. That is
 * the half that matters: TC03 is a test about refusal, and a gate that fails open under any
 * of these conditions would pass a live demo while being worthless.
 */
@SpringBootTest
@EnabledIf("com.srmcem.fam.RedisAvailable#isReachable")
class BiometricConfirmHandlerTest {

    private static final String USER = "test-user-p11";

    @Autowired
    BiometricConfirmHandler handler;

    @Autowired
    CredentialStore credentialStore;

    @Autowired
    TransactionStateStore transactionStates;

    @Autowired
    SessionStore sessionStore;

    private final String txnId = "txn-" + UUID.randomUUID();
    private final String otherTxnId = "txn-" + UUID.randomUUID();

    @AfterEach
    void clean() {
        credentialStore.delete(USER);
        transactionStates.delete(txnId);
        transactionStates.delete(otherTxnId);
    }

    private void registerAuthenticator() {
        credentialStore.save(new StoredCredential(
                USER, "Y3JlZC1pZC1kZW1v", "BASE64-ATTESTED-CREDENTIAL-DATA",
                0L, "example.ngrok-free.dev", System.currentTimeMillis()));
    }

    private void transaction(String id, Route route, boolean otpVerified) {
        transactionStates.save(new TransactionState(
                id, new BigDecimal("9000.00"), route, otpVerified, false, USER,
                System.currentTimeMillis()));
    }

    /* ------------------------------------------------ requestConfirmation */

    @Test
    @DisplayName("a challenge is issued, bound to the transaction, and expires in 60s")
    void challengeIsIssuedAndBound() {
        registerAuthenticator();
        transaction(txnId, Route.OTP_WITH_STEP_UP, true);

        var request = handler.requestConfirmation(txnId);

        assertThat(request.challenge()).hasSize(43);          // 32 bytes, base64url
        assertThat(request.credentialIds()).containsExactly("Y3JlZC1pZC1kZW1v");
        assertThat(request.amount()).isEqualByComparingTo("9000.00");

        String key = BiometricConfirmHandler.challengeKey(request.challengeId());
        assertThat(sessionStore.getAll(key)).containsEntry("txnId", txnId);
        assertThat(sessionStore.timeToLive(key))
                .isPresent().get()
                .satisfies(ttl -> assertThat(ttl).isBetween(
                        Duration.ofSeconds(50), Duration.ofSeconds(60)));

        sessionStore.delete(key);
    }

    @Test
    @DisplayName("no biometric prompt before the OTP has been verified")
    void refusesBeforeOtp() {
        registerAuthenticator();
        transaction(txnId, Route.OTP_WITH_STEP_UP, false);

        assertThatThrownBy(() -> handler.requestConfirmation(txnId))
                .isInstanceOf(BiometricException.class)
                .hasMessageContaining("one-time code has not been verified");
    }

    @Test
    @DisplayName("no biometric prompt on a route that does not demand one")
    void refusesWhenStepUpNotRequired() {
        registerAuthenticator();
        transaction(txnId, Route.OTP_ONLY, true);

        assertThatThrownBy(() -> handler.requestConfirmation(txnId))
                .isInstanceOf(BiometricException.class)
                .hasMessageContaining("does not require step-up");
    }

    @Test
    @DisplayName("an unknown transaction gets no challenge")
    void refusesUnknownTransaction() {
        assertThatThrownBy(() -> handler.requestConfirmation("txn-does-not-exist"))
                .isInstanceOf(BiometricException.class)
                .hasMessageContaining("unknown or has expired");
    }

    @Test
    @DisplayName("no registered authenticator means no challenge to answer")
    void refusesWhenNothingRegistered() {
        transaction(txnId, Route.OTP_WITH_STEP_UP, true);

        assertThatThrownBy(() -> handler.requestConfirmation(txnId))
                .isInstanceOf(BiometricException.class)
                .hasMessageContaining("no authenticator is registered");
    }

    /* ---------------------------------------------------- verifyAssertion */

    @Test
    @DisplayName("an unknown challenge is refused")
    void unknownChallengeIsRefused() {
        assertThat(handler.verifyAssertion(
                txnId, "no-such-challenge", new byte[]{1}, new byte[]{1},
                new byte[]{1}, new byte[]{1}, null)).isFalse();
    }

    @Test
    @DisplayName("REPLAY: an assertion for one transaction is refused against another")
    void assertionIsBoundToItsTransaction() {
        registerAuthenticator();
        transaction(txnId, Route.OTP_WITH_STEP_UP, true);
        transaction(otherTxnId, Route.OTP_WITH_STEP_UP, true);

        // A challenge issued while confirming one payment...
        var request = handler.requestConfirmation(txnId);

        // ...presented against a different one. This is the replay the binding exists for.
        boolean verified = handler.verifyAssertion(
                otherTxnId, request.challengeId(),
                java.util.Base64.getUrlDecoder().decode("Y3JlZC1pZC1kZW1v"),
                new byte[]{1}, new byte[]{1}, new byte[]{1}, null);

        assertThat(verified).isFalse();
        assertThat(transactionStates.find(otherTxnId))
                .get().extracting(TransactionState::isAuthorised).isEqualTo(false);
    }

    @Test
    @DisplayName("a challenge is burned on FAILURE too, so it cannot be retried")
    void challengeIsConsumedEvenOnFailure() {
        registerAuthenticator();
        transaction(txnId, Route.OTP_WITH_STEP_UP, true);
        var request = handler.requestConfirmation(txnId);
        String key = BiometricConfirmHandler.challengeKey(request.challengeId());

        handler.verifyAssertion(txnId, request.challengeId(),
                new byte[]{9, 9}, new byte[]{1}, new byte[]{1}, new byte[]{1}, null);

        assertThat(sessionStore.getAll(key))
                .as("a challenge consumed only on success could be retried indefinitely")
                .isEmpty();
    }

    @Test
    @DisplayName("a credential the user never registered is refused")
    void unrecognisedCredentialIsRefused() {
        registerAuthenticator();
        transaction(txnId, Route.OTP_WITH_STEP_UP, true);
        var request = handler.requestConfirmation(txnId);

        boolean verified = handler.verifyAssertion(
                txnId, request.challengeId(),
                "some-other-credential".getBytes(),
                new byte[]{1}, new byte[]{1}, new byte[]{1}, null);

        assertThat(verified).isFalse();
    }

    @Test
    @DisplayName("a forged assertion for the right credential is still refused")
    void forgedSignatureIsRefused() {
        registerAuthenticator();
        transaction(txnId, Route.OTP_WITH_STEP_UP, true);
        var request = handler.requestConfirmation(txnId);

        boolean verified = handler.verifyAssertion(
                txnId, request.challengeId(),
                java.util.Base64.getUrlDecoder().decode("Y3JlZC1pZC1kZW1v"),
                "{\"type\":\"webauthn.get\"}".getBytes(),
                new byte[]{0, 1, 2, 3},
                new byte[]{4, 5, 6, 7},
                null);

        assertThat(verified).isFalse();
        assertThat(transactionStates.find(txnId))
                .get().extracting(TransactionState::isAuthorised).isEqualTo(false);
    }

    @Test
    @DisplayName("a refused assertion leaves the transaction unauthorised, not half-open")
    void refusalLeavesTransactionUnauthorised() {
        registerAuthenticator();
        transaction(txnId, Route.OTP_WITH_STEP_UP, true);
        var request = handler.requestConfirmation(txnId);

        handler.verifyAssertion(txnId, request.challengeId(),
                new byte[]{9}, new byte[]{1}, new byte[]{1}, new byte[]{1}, null);

        TransactionState after = transactionStates.find(txnId).orElseThrow();
        assertThat(after.biometricVerified()).isFalse();
        assertThat(after.isAuthorised()).isFalse();
        assertThat(after.awaitingStepUp()).isTrue();
    }
}
