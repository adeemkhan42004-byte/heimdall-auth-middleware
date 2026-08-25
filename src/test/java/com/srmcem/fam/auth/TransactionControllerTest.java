package com.srmcem.fam.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.srmcem.fam.session.SessionStore;
import com.srmcem.fam.session.TransactionState;
import com.srmcem.fam.session.TransactionStateStore;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The transaction endpoints, at the HTTP layer.
 *
 * <p>These exist because TC03 was previously proven only by checkpoint scripts run by hand.
 * A gate that is verified manually is a gate that can be broken silently - {@code mvn test}
 * would have stayed green. The headline claim of the project belongs in the suite.
 *
 * <p>Delivery is switched off: these drive real transactions, and a test run that quietly
 * consumed a mail provider's allowance would be its own kind of defect.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "fam.otp-delivery=NONE",
        "fam.step-up-amount=5000.00"
})
@EnabledIf("com.srmcem.fam.RedisAvailable#isReachable")
class TransactionControllerTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper mapper;

    @Autowired
    SessionStore sessionStore;

    @Autowired
    TransactionStateStore transactionStates;

    /* ------------------------------------------------------------ helpers */

    private String initiateBody(BigDecimal amount, String fingerprint) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("merchantId", "merchant-001");
        body.put("deviceSignals", Map.of(
                "fingerprint", fingerprint,
                "canvas", "c0ffee1234567890",
                "webglRenderer", "ANGLE (NVIDIA GeForce RTX 3050)",
                "fontCount", "29",
                "platform", "Win32",
                "webdriver", "false"));
        body.put("amount", amount);
        body.put("timestamp", Instant.now().toString());
        return mapper.writeValueAsString(body);
    }

    /** A fingerprint nothing else in the suite shares, so counters stay isolated. */
    private static String freshFingerprint() {
        return "ctrl" + UUID.randomUUID().toString().replace("-", "");
    }

    private Map<String, Object> initiate(BigDecimal amount) throws Exception {
        MvcResult result = mvc.perform(post("/txn/initiate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Forwarded-For", "198.51.100." + (int) (Math.random() * 250))
                        .content(initiateBody(amount, freshFingerprint())))
                .andExpect(status().isOk())
                .andReturn();
        return mapper.readValue(result.getResponse().getContentAsString(),
                new TypeReference<Map<String, Object>>() {});
    }

    private String codeFor(String txnId) {
        return sessionStore.getAll(AuthenticationService.otpKey(txnId))
                .get(AuthenticationService.FIELD_CODE);
    }

    private String verifyBody(String txnId, String code) throws Exception {
        return mapper.writeValueAsString(Map.of("txnId", txnId, "code", code));
    }

    /* ------------------------------------------------------------- TC01 */

    @Test
    @DisplayName("TC01: ordinary value, correct code, completes without a biometric")
    void tc01_completesOnOtpAlone() throws Exception {
        Map<String, Object> started = initiate(new BigDecimal("1999.00"));
        assertThat(started.get("stepUpRequired")).isEqualTo(false);

        String txnId = (String) started.get("txnId");

        mvc.perform(post("/txn/verify-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody(txnId, codeFor(txnId))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VERIFIED"));

        assertThat(transactionStates.find(txnId))
                .as("a completed transaction must not remain completable")
                .isEmpty();
    }

    @Test
    @DisplayName("the initiate response never reveals the score or the risk level")
    void initiateLeaksNoRiskDetail() throws Exception {
        Map<String, Object> started = initiate(new BigDecimal("1999.00"));

        assertThat(started.keySet())
                .as("a caller who can see its score has an oracle to tune against")
                .containsExactlyInAnyOrder(
                        "txnId", "challengeId", "otpLength", "expiresInSeconds",
                        "maxAttempts", "stepUpRequired");
    }

    /* ------------------------------------------------------------- TC03 */

    @Test
    @DisplayName("TC03: high value, CORRECT code, no biometric -> 401 and NOT authorised")
    void tc03_correctCodeIsNotEnough() throws Exception {
        Map<String, Object> started = initiate(new BigDecimal("9000.00"));
        assertThat(started.get("stepUpRequired")).isEqualTo(true);

        String txnId = (String) started.get("txnId");
        String realCode = codeFor(txnId);

        mvc.perform(post("/txn/verify-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody(txnId, realCode)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value("STEP_UP_REQUIRED"));

        TransactionState state = transactionStates.find(txnId).orElseThrow();
        assertThat(state.otpVerified()).as("the code really was correct").isTrue();
        assertThat(state.biometricVerified()).isFalse();
        assertThat(state.isAuthorised())
                .as("TC03: a stolen device produces a valid code and must still be refused")
                .isFalse();

        transactionStates.delete(txnId);
    }

    /* ------------------------------------------------- the failure paths */

    @Test
    @DisplayName("a wrong code counts down, and the third locks the transaction")
    void wrongCodesLockAfterThree() throws Exception {
        String txnId = (String) initiate(new BigDecimal("1999.00")).get("txnId");
        String wrong = "000000".equals(codeFor(txnId)) ? "111111" : "000000";

        mvc.perform(post("/txn/verify-otp").contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody(txnId, wrong)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.attemptsRemaining").value(2));

        mvc.perform(post("/txn/verify-otp").contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody(txnId, wrong)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.attemptsRemaining").value(1));

        mvc.perform(post("/txn/verify-otp").contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody(txnId, wrong)))
                .andExpect(status().isLocked())
                .andExpect(jsonPath("$.status").value("LOCKED"));

        transactionStates.delete(txnId);
    }

    @Test
    @DisplayName("an unknown transaction is 410, indistinguishable from an expired one")
    void unknownTransactionIsGone() throws Exception {
        mvc.perform(post("/txn/verify-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody(UUID.randomUUID().toString(), "123456")))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.status").value("EXPIRED"));
    }

    @Test
    @DisplayName("a malformed request is rejected before any code is issued")
    void malformedRequestIsRejected() throws Exception {
        // Blank merchant, and an amount of zero.
        String body = mapper.writeValueAsString(Map.of(
                "merchantId", "   ",
                "deviceSignals", Map.of(),
                "amount", new BigDecimal("0.00"),
                "timestamp", Instant.now().toString()));

        mvc.perform(post("/txn/initiate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("a non-numeric code is refused by validation, not by the OTP service")
    void nonNumericCodeIsRejected() throws Exception {
        mvc.perform(post("/txn/verify-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(verifyBody(UUID.randomUUID().toString(), "abcdef")))
                .andExpect(status().isBadRequest());
    }

    /* ----------------------------------------------------------- config */

    @Test
    @DisplayName("the checkout config carries what the page needs and nothing more")
    void configEndpointIsMinimal() throws Exception {
        MvcResult r = mvc.perform(post("/txn/initiate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(initiateBody(new BigDecimal("100.00"), freshFingerprint())))
                .andExpect(status().isOk())
                .andReturn();

        assertThat(r.getResponse().getContentAsString()).doesNotContain("score", "riskLevel");
    }
}
