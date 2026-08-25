package com.srmcem.fam.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.srmcem.fam.auth.VerificationResult.Outcome;
import com.srmcem.fam.session.SessionStore;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

/**
 * The three P3 checkpoint scenarios, against real Redis: verify succeeds, three wrong codes
 * lock the transaction, and an elapsed TTL expires it.
 *
 * <p>The TTL is overridden to 2 seconds so the expiry case does not require a two-minute
 * test. Everything else runs at the configured values.
 */
@SpringBootTest
@TestPropertySource(properties = "fam.otp-ttl-seconds=30")
@EnabledIf("com.srmcem.fam.RedisAvailable#isReachable")
class AuthenticationServiceTest {

    private static final Pattern SIX_DIGITS = Pattern.compile("[0-9]{6}");

    @Autowired
    AuthenticationService service;

    @Autowired
    SessionStore sessionStore;

    private final Set<String> issued = new HashSet<>();

    private String newTxnId() {
        String id = UUID.randomUUID().toString();
        issued.add(id);
        return id;
    }

    @AfterEach
    void cleanUp() {
        issued.forEach(id -> sessionStore.delete(AuthenticationService.otpKey(id)));
        issued.clear();
    }

    @Test
    @DisplayName("a generated code is six digits and stored with a TTL")
    void generatesSixDigitCode() {
        OtpChallenge challenge = service.generateOTP(newTxnId());

        assertThat(challenge.code()).matches(SIX_DIGITS);
        assertThat(challenge.challengeId()).isNotBlank();
        assertThat(challenge.ttl()).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    @DisplayName("codes are not predictable across issuances")
    void codesVary() {
        Set<String> codes = new HashSet<>();
        for (int i = 0; i < 40; i++) {
            codes.add(service.generateOTP(newTxnId()).code());
        }
        // 40 draws from 10^6; more than a couple of collisions would mean a broken generator.
        assertThat(codes).hasSizeGreaterThan(37);
    }

    @Test
    @DisplayName("TC-P3a: correct code verifies, and cannot be replayed")
    void correctCodeVerifiesOnceOnly() {
        String txnId = newTxnId();
        OtpChallenge challenge = service.generateOTP(txnId);

        assertThat(service.verifyOTP(txnId, challenge.code()).outcome())
                .isEqualTo(Outcome.VERIFIED);

        // Replaying the same correct code must fail: the challenge was deleted on success.
        assertThat(service.verifyOTP(txnId, challenge.code()).outcome())
                .isEqualTo(Outcome.EXPIRED);
    }

    @Test
    @DisplayName("TC-P3b: three wrong codes lock the transaction")
    void threeWrongCodesLock() {
        String txnId = newTxnId();
        OtpChallenge challenge = service.generateOTP(txnId);
        String wrong = wrongCodeFor(challenge.code());

        assertThat(service.verifyOTP(txnId, wrong))
                .isEqualTo(VerificationResult.invalid(2));
        assertThat(service.verifyOTP(txnId, wrong))
                .isEqualTo(VerificationResult.invalid(1));
        assertThat(service.verifyOTP(txnId, wrong).outcome())
                .isEqualTo(Outcome.LOCKED);
    }

    @Test
    @DisplayName("a locked transaction stays locked even if the next guess is correct")
    void lockSurvivesACorrectGuess() {
        String txnId = newTxnId();
        OtpChallenge challenge = service.generateOTP(txnId);
        String wrong = wrongCodeFor(challenge.code());

        service.verifyOTP(txnId, wrong);
        service.verifyOTP(txnId, wrong);
        service.verifyOTP(txnId, wrong);

        assertThat(service.verifyOTP(txnId, challenge.code()).outcome())
                .isNotEqualTo(Outcome.VERIFIED);
    }

    @Test
    @DisplayName("TC-P3c: the challenge expires once its TTL elapses")
    void challengeExpires() throws InterruptedException {
        String txnId = newTxnId();
        OtpChallenge challenge = service.generateOTP(txnId);

        assertThat(service.verifyOTP(txnId, wrongCodeFor(challenge.code())).outcome())
                .isEqualTo(Outcome.INVALID);

        // Genuine Redis TTL expiry, just accelerated: shorten the challenge to one second
        // rather than waiting out the configured lifetime.
        sessionStore.expire(AuthenticationService.otpKey(txnId), Duration.ofSeconds(1));
        Thread.sleep(1_500);

        assertThat(service.verifyOTP(txnId, challenge.code()).outcome())
                .isEqualTo(Outcome.EXPIRED);
    }

    @Test
    @DisplayName("an unknown transaction is indistinguishable from an expired one")
    void unknownTxnLooksExpired() {
        assertThat(service.verifyOTP(UUID.randomUUID().toString(), "123456").outcome())
                .isEqualTo(Outcome.EXPIRED);
    }

    @Test
    void rejectsABlankTxnId() {
        assertThatThrownBy(() -> service.generateOTP("  "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.verifyOTP(null, "123456").outcome()).isEqualTo(Outcome.EXPIRED);
    }

    private static String wrongCodeFor(String code) {
        String candidate = "000000";
        return candidate.equals(code) ? "111111" : candidate;
    }
}
