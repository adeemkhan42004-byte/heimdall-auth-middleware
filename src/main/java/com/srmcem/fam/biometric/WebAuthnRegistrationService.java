package com.srmcem.fam.biometric;

import com.srmcem.fam.session.SessionStore;
import com.webauthn4j.WebAuthnManager;
import com.webauthn4j.converter.AttestedCredentialDataConverter;
import com.webauthn4j.converter.util.ObjectConverter;
import com.webauthn4j.data.RegistrationData;
import com.webauthn4j.data.RegistrationParameters;
import com.webauthn4j.data.RegistrationRequest;
import com.webauthn4j.data.client.Origin;
import com.webauthn4j.data.client.challenge.Challenge;
import com.webauthn4j.data.client.challenge.DefaultChallenge;
import com.webauthn4j.server.ServerProperty;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Module 4, part one - enrolling an authenticator.
 *
 * <p>Registration is separate from confirmation on purpose. The design gives
 * {@code BiometricConfirmHandler} only {@code requestConfirmation()} and
 * {@code verifyAssertion()}, both of which are per-transaction operations; enrolment happens
 * once, well before any payment, and mixing the two would put a one-time setup path inside
 * the class that guards every transaction.
 *
 * <p>This is not passwordless login. A registered authenticator gates a payment above a risk
 * or value threshold and nothing else - the OTP is still required, every time.
 */
@Service
public class WebAuthnRegistrationService {

    private static final Logger log =
            LoggerFactory.getLogger(WebAuthnRegistrationService.class);

    private static final String CHALLENGE_PREFIX = SessionStore.EPHEMERAL_PREFIX + "challenge:";

    /**
     * A challenge is answered by a human touching a sensor. Sixty seconds is long enough for
     * that and short enough that a captured challenge is worthless before it can be replayed.
     */
    private static final Duration CHALLENGE_TTL = Duration.ofSeconds(60);

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64URL_DEC = Base64.getUrlDecoder();

    private final SessionStore sessionStore;
    private final CredentialStore credentialStore;
    private final WebAuthnProperties rp;
    private final WebAuthnManager webAuthnManager;
    private final AttestedCredentialDataConverter attestedConverter;

    public WebAuthnRegistrationService(
            SessionStore sessionStore, CredentialStore credentialStore, WebAuthnProperties rp) {
        this.sessionStore = sessionStore;
        this.credentialStore = credentialStore;
        this.rp = rp;
        // No attestation verification: this is a payment step-up, not a regulated enrolment,
        // and demanding attestation would reject perfectly good platform authenticators for
        // no gain. Formal certification is out of scope.
        this.webAuthnManager = WebAuthnManager.createNonStrictWebAuthnManager();
        this.attestedConverter = new AttestedCredentialDataConverter(new ObjectConverter());
    }

    /**
     * Starts enrolment: mints a challenge, stores it briefly, and returns everything the
     * browser needs to call {@code navigator.credentials.create()}.
     */
    public RegistrationOptions start(String userId) {
        requireUserId(userId);

        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        Challenge challenge = new DefaultChallenge(raw);
        String challengeId = B64URL.encodeToString(randomBytes(16));

        sessionStore.setAll(
                challengeKey(challengeId),
                Map.of("challenge", B64URL.encodeToString(raw), "userId", userId),
                CHALLENGE_TTL);

        log.info("registration challenge {} issued for {} (rpId {})",
                challengeId, userId, rp.rpId());

        return new RegistrationOptions(
                challengeId,
                B64URL.encodeToString(raw),
                rp.rpId(),
                rp.rpName(),
                B64URL.encodeToString(userId.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                userId,
                CHALLENGE_TTL.toSeconds(),
                // Every device already enrolled, so the authenticator in front of the user
                // declines to register itself twice instead of quietly adding a duplicate.
                credentialStore.credentialIds(userId));
    }

    /**
     * Completes enrolment: verifies the attestation against the stored challenge and saves
     * the public key permanently.
     *
     * @throws BiometricException if the challenge is unknown or expired, or if verification
     *                            fails for any reason
     */
    public StoredCredential finish(
            String challengeId, byte[] clientDataJson, byte[] attestationObject) {

        Map<String, String> stored = sessionStore.getAll(challengeKey(challengeId));
        if (stored.isEmpty()) {
            // Expired, already used, or never existed. Indistinguishable by design.
            throw new BiometricException("registration challenge is unknown or expired");
        }
        // Burned immediately: a challenge answers exactly once, whether or not it succeeds.
        sessionStore.delete(challengeKey(challengeId));

        String userId = stored.get("userId");
        Challenge challenge = new DefaultChallenge(B64URL_DEC.decode(stored.get("challenge")));

        ServerProperty serverProperty = new ServerProperty(
                new Origin(rp.origin()), rp.rpId(), challenge);

        RegistrationData data;
        try {
            data = webAuthnManager.verify(
                    new RegistrationRequest(attestationObject, clientDataJson),
                    // User verification REQUIRED: a mere presence tap is not a biometric.
                    // The whole claim of this module is that a human authorised the payment,
                    // not that a device was present.
                    new RegistrationParameters(serverProperty, null, true, false));
        } catch (RuntimeException e) {
            // WebAuthn4J's VerificationException is itself unchecked, so one catch covers
            // both a failed check and a malformed attestation. Either way the answer is no.
            log.warn("registration verification failed for {}: {}", userId, e.toString());
            throw new BiometricException("registration could not be verified", e);
        }

        if (data.getAttestationObject() == null
                || data.getAttestationObject().getAuthenticatorData()
                        .getAttestedCredentialData() == null) {
            throw new BiometricException("registration carried no credential data");
        }

        var attested = data.getAttestationObject().getAuthenticatorData()
                .getAttestedCredentialData();
        long signCount =
                data.getAttestationObject().getAuthenticatorData().getSignCount();

        StoredCredential credential = new StoredCredential(
                userId,
                B64URL.encodeToString(attested.getCredentialId()),
                Base64.getEncoder().encodeToString(attestedConverter.convert(attested)),
                signCount,
                rp.rpId(),
                System.currentTimeMillis());

        credentialStore.save(credential);
        return credential;
    }

    /** Whether a user already has an authenticator enrolled. */
    public boolean isRegistered(String userId) {
        return credentialStore.isRegistered(userId);
    }

    /** Every registration on this account, oldest first. */
    public java.util.List<StoredCredential> credentialsFor(String userId) {
        return credentialStore.findAll(userId);
    }

    /** How many authenticators this account has enrolled. */
    public int registeredCount(String userId) {
        return credentialStore.count(userId);
    }

    static String challengeKey(String challengeId) {
        return CHALLENGE_PREFIX + challengeId;
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static void requireUserId(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId must not be null or blank");
        }
    }

    /**
     * What the browser needs for {@code navigator.credentials.create()}.
     *
     * @param excludeCredentialIds every already-registered credential, so an authenticator
     *                             refuses to enrol the same device twice rather than
     *                             silently replacing a working registration. A list, because
     *                             an account may hold several - a phone and a computer are
     *                             two devices and both must be excluded when adding a third.
     */
    public record RegistrationOptions(
            String challengeId,
            String challenge,
            String rpId,
            String rpName,
            String userHandle,
            String userName,
            long timeoutSeconds,
            java.util.List<String> excludeCredentialIds) {
    }
}
