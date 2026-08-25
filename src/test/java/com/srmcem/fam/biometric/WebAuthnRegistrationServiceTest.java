package com.srmcem.fam.biometric;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.srmcem.fam.session.SessionStore;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
@EnabledIf("com.srmcem.fam.RedisAvailable#isReachable")
class WebAuthnRegistrationServiceTest {

    private static final String USER = "test-user-p10-svc";

    @Autowired
    WebAuthnRegistrationService service;

    @Autowired
    SessionStore sessionStore;

    @Autowired
    CredentialStore credentialStore;

    @Autowired
    WebAuthnProperties rp;

    @AfterEach
    void clean() {
        credentialStore.delete(USER);
    }

    @Test
    @DisplayName("a challenge is ephemeral and expires in 60 seconds")
    void challengeIsEphemeralAndShortLived() {
        var options = service.start(USER);

        String key = WebAuthnRegistrationService.challengeKey(options.challengeId());
        assertThat(key).startsWith("ephemeral:challenge:");
        assertThat(sessionStore.timeToLive(key))
                .isPresent()
                .get()
                .satisfies(ttl -> assertThat(ttl).isBetween(
                        Duration.ofSeconds(50), Duration.ofSeconds(60)));

        sessionStore.delete(key);
    }

    @Test
    @DisplayName("every challenge is unique and 32 bytes of SecureRandom")
    void challengesAreUnpredictable() {
        var a = service.start(USER);
        var b = service.start(USER);

        assertThat(a.challenge()).isNotEqualTo(b.challenge());
        assertThat(a.challengeId()).isNotEqualTo(b.challengeId());
        // 32 raw bytes, base64url without padding.
        assertThat(a.challenge()).hasSize(43);

        sessionStore.delete(WebAuthnRegistrationService.challengeKey(a.challengeId()));
        sessionStore.delete(WebAuthnRegistrationService.challengeKey(b.challengeId()));
    }

    @Test
    @DisplayName("options carry the RP ID derived from the configured static domain")
    void optionsCarryTheRelyingParty() {
        var options = service.start(USER);

        assertThat(options.rpId()).isEqualTo(rp.rpId());
        assertThat(options.rpName()).isNotBlank();
        assertThat(options.userName()).isEqualTo(USER);
        assertThat(options.timeoutSeconds()).isEqualTo(60);

        sessionStore.delete(WebAuthnRegistrationService.challengeKey(options.challengeId()));
    }

    @Test
    @DisplayName("an unknown or expired challenge is refused, and says nothing about which")
    void unknownChallengeIsRefused() {
        assertThatThrownBy(() -> service.finish("no-such-challenge", new byte[]{1}, new byte[]{1}))
                .isInstanceOf(BiometricException.class)
                .hasMessageContaining("unknown or expired");
    }

    @Test
    @DisplayName("a challenge is burned on use, so a replay finds nothing")
    void challengeIsSingleUse() {
        var options = service.start(USER);
        String key = WebAuthnRegistrationService.challengeKey(options.challengeId());
        assertThat(sessionStore.getAll(key)).isNotEmpty();

        // Garbage attestation: verification fails, but the challenge must still be consumed.
        assertThatThrownBy(() ->
                service.finish(options.challengeId(), new byte[]{1, 2}, new byte[]{3, 4}))
                .isInstanceOf(BiometricException.class);

        assertThat(sessionStore.getAll(key))
                .as("a failed attempt must not leave the challenge available for a retry")
                .isEmpty();
    }

    @Test
    @DisplayName("a forged attestation is rejected")
    void forgedAttestationIsRejected() {
        var options = service.start(USER);

        assertThatThrownBy(() -> service.finish(
                options.challengeId(),
                "{\"type\":\"webauthn.create\"}".getBytes(),
                new byte[]{0, 1, 2, 3}))
                .isInstanceOf(BiometricException.class);

        assertThat(credentialStore.isRegistered(USER)).isFalse();
    }

    @Test
    void rejectsABlankUserId() {
        assertThatThrownBy(() -> service.start("  "))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
