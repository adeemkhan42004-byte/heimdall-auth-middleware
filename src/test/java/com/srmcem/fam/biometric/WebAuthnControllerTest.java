package com.srmcem.fam.biometric;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.srmcem.fam.risk.Route;
import com.srmcem.fam.session.TransactionState;
import com.srmcem.fam.session.TransactionStateStore;
import java.math.BigDecimal;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The biometric endpoints, at the HTTP layer.
 *
 * <p>A genuine assertion cannot be produced in a test - it needs hardware holding a private
 * key - so what is covered here is every way in that must NOT work. That is the half worth
 * protecting: a gate that fails open is indistinguishable from a working one until someone
 * looks, and {@code assert/finish} is where TC03 is actually enforced over HTTP.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = "fam.otp-delivery=NONE")
@EnabledIf("com.srmcem.fam.RedisAvailable#isReachable")
class WebAuthnControllerTest {

    private static final String USER = "demo-user";
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper mapper;

    @Autowired
    TransactionStateStore transactionStates;

    @Autowired
    CredentialStore credentialStore;

    private final String txnId = "txn-" + UUID.randomUUID();

    @AfterEach
    void clean() {
        transactionStates.delete(txnId);
    }

    private String json(Map<String, ?> body) throws Exception {
        return mapper.writeValueAsString(body);
    }

    private void transaction(Route route, boolean otpVerified) {
        transactionStates.save(new TransactionState(
                txnId, new BigDecimal("9000.00"), route, otpVerified, false,
                USER, System.currentTimeMillis()));
    }

    private static String b64(String s) {
        return B64URL.encodeToString(s.getBytes());
    }

    /* ------------------------------------------------------- assert/start */

    @Test
    @DisplayName("no challenge for a transaction that does not exist")
    void assertStartRefusesUnknownTransaction() throws Exception {
        mvc.perform(post("/webauthn/assert/start")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("txnId", "txn-does-not-exist"))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("no challenge before the one-time code has been verified")
    void assertStartRefusesBeforeOtp() throws Exception {
        transaction(Route.OTP_WITH_STEP_UP, false);

        mvc.perform(post("/webauthn/assert/start")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("txnId", txnId))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("no challenge on a route that never asked for a biometric")
    void assertStartRefusesNonStepUpRoute() throws Exception {
        transaction(Route.OTP_ONLY, true);

        mvc.perform(post("/webauthn/assert/start")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("txnId", txnId))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("a blank txnId is rejected by validation")
    void assertStartRejectsBlankTxnId() throws Exception {
        mvc.perform(post("/webauthn/assert/start")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("txnId", "  "))))
                .andExpect(status().isBadRequest());
    }

    /* ------------------------------------------------------ assert/finish */

    @Test
    @DisplayName("a fabricated assertion is refused, and the payment is NOT authorised")
    void fabricatedAssertionIsRefused() throws Exception {
        transaction(Route.OTP_WITH_STEP_UP, true);

        mvc.perform(post("/webauthn/assert/finish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "txnId", txnId,
                                "challengeId", "a-challenge-that-was-never-issued",
                                "credentialId", b64("some-credential"),
                                "clientDataJSON", b64("{\"type\":\"webauthn.get\"}"),
                                "authenticatorData", b64("not-real-authenticator-data"),
                                "signature", b64("not-a-real-signature")))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value("BLOCKED"));

        // The gate must leave the transaction exactly as it found it.
        TransactionState after = transactionStates.find(txnId).orElseThrow();
        org.assertj.core.api.Assertions.assertThat(after.biometricVerified()).isFalse();
        org.assertj.core.api.Assertions.assertThat(after.isAuthorised()).isFalse();
    }

    @Test
    @DisplayName("a missing field is rejected by validation, not by the verifier")
    void incompleteAssertionIsRejected() throws Exception {
        mvc.perform(post("/webauthn/assert/finish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("txnId", txnId))))
                .andExpect(status().isBadRequest());
    }

    /* ------------------------------------------------------------ status */

    @Test
    @DisplayName("status reports honestly when nothing is registered")
    void statusReportsUnregistered() throws Exception {
        credentialStore.delete("nobody-here");

        mvc.perform(get("/webauthn/status").param("userId", "nobody-here"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.registered").value(false));
    }

    /* ---------------------------------------------------- register/start */

    @Test
    @DisplayName("registration options are issued for a named user")
    void registerStartIssuesOptions() throws Exception {
        mvc.perform(post("/webauthn/register/start")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("userId", "test-user-controller"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.challenge").isNotEmpty())
                .andExpect(jsonPath("$.rpId").isNotEmpty());
    }

    @Test
    @DisplayName("a fabricated attestation is refused")
    void registerFinishRefusesFabricatedAttestation() throws Exception {
        mvc.perform(post("/webauthn/register/finish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "userId", "test-user-controller",
                                "challengeId", "never-issued",
                                "clientDataJSON", b64("{\"type\":\"webauthn.create\"}"),
                                "attestationObject", b64("not-an-attestation")))))
                .andExpect(status().isBadRequest());
    }
}
