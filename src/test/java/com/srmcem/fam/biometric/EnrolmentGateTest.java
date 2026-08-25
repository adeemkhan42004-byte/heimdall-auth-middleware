package com.srmcem.fam.biometric;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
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
 * The gate on adding an authenticator.
 *
 * <p>Enrolment used to be open: a POST carrying a userId and nothing else returned a valid
 * registration challenge, so anyone who could reach the API could put their own fingerprint
 * on any account. Since an account may now hold several credentials, that attack became
 * silent - the attacker's key would sit alongside the real one and both would open the gate.
 *
 * <p>These tests pin the rule that replaced it: the first authenticator may be added freely,
 * every one after it requires proof of an authenticator already on file. A genuine assertion
 * cannot be produced without hardware, so what is asserted here is every way in that must NOT
 * work - which is the half worth protecting, because a gate that fails open looks exactly
 * like one that works.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = "fam.otp-delivery=NONE")
@EnabledIf("com.srmcem.fam.RedisAvailable#isReachable")
class EnrolmentGateTest {

    private static final String USER = "test-enrolment-gate";
    private static final String RP_ID = "example.ngrok-free.dev";
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper mapper;

    @Autowired
    CredentialStore credentialStore;

    @Autowired
    EnrolmentReauth enrolmentReauth;

    @AfterEach
    void clean() {
        credentialStore.delete(USER);
    }

    private String json(Map<String, ?> body) throws Exception {
        return mapper.writeValueAsString(body);
    }

    /** A body that may carry an explicit null, which Map.of forbids. */
    private static Map<String, Object> body(String userId, String ticket) {
        Map<String, Object> m = new HashMap<>();
        m.put("userId", userId);
        m.put("ticket", ticket);
        return m;
    }

    private void enrol(String credentialId) {
        credentialStore.save(new StoredCredential(
                USER, credentialId, "BASE64-ATTESTED-CREDENTIAL-DATA", 0L, RP_ID,
                System.currentTimeMillis()));
    }

    private static String b64(String s) {
        return B64URL.encodeToString(s.getBytes());
    }

    /* --------------------------------------------------- the first device */

    @Test
    @DisplayName("the FIRST authenticator may be added without proof - nothing exists to prove")
    void firstEnrolmentIsNotGated() throws Exception {
        mvc.perform(post("/webauthn/register/start")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(body(USER, null))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.challenge").isNotEmpty());
    }

    /* -------------------------------------------------- every one after it */

    @Test
    @DisplayName("adding a SECOND authenticator with no ticket is refused")
    void secondEnrolmentWithoutProofIsRefused() throws Exception {
        enrol("Y3JlZC1waG9uZQ");

        mvc.perform(post("/webauthn/register/start")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(body(USER, null))))
                .andExpect(status().isUnauthorized());

        assertThat(credentialStore.count(USER))
                .as("a refused enrolment must not have added anything")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a fabricated ticket is refused")
    void fabricatedTicketIsRefused() throws Exception {
        enrol("Y3JlZC1waG9uZQ");

        mvc.perform(post("/webauthn/register/start")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(body(USER, "a-ticket-that-was-never-issued"))))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("a ticket is single-use - one proof buys exactly one enrolment")
    void ticketCannotBeSpentTwice() {
        enrol("Y3JlZC1waG9uZQ");

        // Minted directly: producing one over HTTP needs a real authenticator.
        var ticket = mintTicket();

        assertThat(enrolmentReauth.consume(ticket, USER)).isTrue();
        assertThat(enrolmentReauth.consume(ticket, USER))
                .as("a captured ticket must not be replayable")
                .isFalse();
    }

    @Test
    @DisplayName("one account's ticket cannot enrol a device on another account")
    void ticketIsBoundToItsAccount() {
        enrol("Y3JlZC1waG9uZQ");
        var ticket = mintTicket();

        assertThat(enrolmentReauth.consume(ticket, "somebody-else"))
                .as("proof for one account must not authorise another")
                .isFalse();
    }

    /** Writes a ticket the way a successful re-auth would, without hardware. */
    private String mintTicket() {
        var reauth = enrolmentReauth.start(USER);
        assertThat(reauth.credentialIds()).containsExactly("Y3JlZC1waG9uZQ");
        // finish() needs a real signature, so the ticket is placed directly.
        String ticket = "test-ticket-" + java.util.UUID.randomUUID();
        sessionStore.setAll(EnrolmentReauth.ticketKey(ticket), Map.of("userId", USER),
                java.time.Duration.ofSeconds(120));
        return ticket;
    }

    @Autowired
    com.srmcem.fam.session.SessionStore sessionStore;

    /* --------------------------------------------------------- the re-auth */

    @Test
    @DisplayName("re-auth is refused for an account with nothing enrolled")
    void reauthNeedsSomethingToProve() throws Exception {
        mvc.perform(post("/webauthn/reauth/start")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(body(USER, null))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("re-auth offers every enrolled device, so any of them can confirm")
    void reauthOffersEveryDevice() throws Exception {
        enrol("Y3JlZC1waG9uZQ");
        enrol("Y3JlZC1sYXB0b3A");

        mvc.perform(post("/webauthn/reauth/start")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(body(USER, null))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.credentialIds.length()").value(2));
    }

    @Test
    @DisplayName("a fabricated assertion yields no ticket")
    void fabricatedAssertionYieldsNoTicket() throws Exception {
        enrol("Y3JlZC1waG9uZQ");

        mvc.perform(post("/webauthn/reauth/finish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of(
                                "userId", USER,
                                "challengeId", "never-issued",
                                "credentialId", b64("Y3JlZC1waG9uZQ"),
                                "clientDataJSON", b64("{\"type\":\"webauthn.get\"}"),
                                "authenticatorData", b64("not-real"),
                                "signature", b64("not-a-signature")))))
                .andExpect(status().isUnauthorized());
    }
}
