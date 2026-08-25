package com.srmcem.fam.biometric;

import com.srmcem.fam.session.SessionStore;
import com.webauthn4j.data.client.challenge.Challenge;
import com.webauthn4j.data.client.challenge.DefaultChallenge;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Proof that whoever is adding an authenticator already holds one.
 *
 * <p><strong>Why this exists.</strong> Enrolment was open: a plain POST carrying a userId and
 * nothing else returned a valid registration challenge, so anyone who could reach the API
 * could put their own fingerprint on any account. Once an account holds more than one
 * credential that becomes silent - the attacker's key simply sits alongside the real one and
 * both open the gate.
 *
 * <p><strong>Why not just require a one-time code.</strong> That is the obvious fix and it
 * would quietly destroy TC03. The threat TC03 models is a thief who <em>has</em> the code -
 * stolen handset, swapped SIM. If a code were enough to enrol, the thief would enrol their
 * own finger and walk through the step-up gate they had just been refused by. The gate would
 * still pass its test while being trivially bypassable, which is the worst kind of green.
 *
 * <p><strong>The rule.</strong> Adding an authenticator to an account that already has one
 * requires an assertion from an authenticator already on file. A thief holding the code
 * cannot add a finger, because adding one needs the finger that is already enrolled. The
 * first enrolment is not gated - there is nothing yet to prove possession of, and in a
 * deployed system the merchant has authenticated the customer before they ever arrive here
 * (ch. 1.2 puts that outside this boundary).
 *
 * <p>Proof is exchanged for a short-lived, single-use ticket rather than being re-checked at
 * registration time, so the assertion cannot be replayed and the registration endpoints stay
 * free of a second copy of the verification logic.
 */
@Component
public class EnrolmentReauth {

    private static final Logger log = LoggerFactory.getLogger(EnrolmentReauth.class);

    private static final String CHALLENGE_PREFIX =
            SessionStore.EPHEMERAL_PREFIX + "challenge:";
    private static final String TICKET_PREFIX =
            SessionStore.EPHEMERAL_PREFIX + "enrol-ticket:";

    static final String PURPOSE_ENROL = "ENROL";

    /** Long enough to reach for a sensor, short enough that a captured challenge is stale. */
    private static final Duration CHALLENGE_TTL = Duration.ofSeconds(60);

    /**
     * How long proof stays good for. Deliberately brief: it covers walking from the sensor to
     * the enrolment prompt on the new device, not leaving an account open to enrolment.
     */
    private static final Duration TICKET_TTL = Duration.ofSeconds(120);

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64URL_DEC = Base64.getUrlDecoder();

    private final SessionStore sessionStore;
    private final CredentialStore credentialStore;
    private final WebAuthnProperties rp;
    private final WebAuthnAssertionVerifier verifier;

    public EnrolmentReauth(
            SessionStore sessionStore,
            CredentialStore credentialStore,
            WebAuthnProperties rp,
            WebAuthnAssertionVerifier verifier) {
        this.sessionStore = sessionStore;
        this.credentialStore = credentialStore;
        this.rp = rp;
        this.verifier = verifier;
    }

    /** Whether adding an authenticator to this account needs proof of an existing one. */
    public boolean isRequiredFor(String userId) {
        return credentialStore.isRegistered(userId);
    }

    /**
     * Issues a challenge to be signed by an authenticator already enrolled.
     *
     * @throws BiometricException if the account has nothing enrolled, in which case there is
     *                            nothing to prove and the first enrolment may proceed
     */
    public ReauthRequest start(String userId) {
        List<String> credentialIds = credentialStore.credentialIds(userId);
        if (credentialIds.isEmpty()) {
            throw new BiometricException(
                    "this account has no registered authenticator, so the first one may be "
                            + "added without proof");
        }

        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String challengeId = B64URL.encodeToString(randomBytes(16));

        sessionStore.setAll(
                challengeKey(challengeId),
                Map.of(
                        "challenge", B64URL.encodeToString(raw),
                        "userId", userId,
                        // Typed, and checked on the way back. An assertion collected here
                        // must never be presentable at the payment gate: the signature would
                        // be genuine and the credential enrolled, but the customer agreed to
                        // add a device, not to pay.
                        BiometricConfirmHandler.FIELD_PURPOSE, PURPOSE_ENROL),
                CHALLENGE_TTL);

        log.info("enrolment re-auth challenge {} issued for {} ({} authenticator(s) offered)",
                challengeId, userId, credentialIds.size());

        return new ReauthRequest(
                challengeId,
                B64URL.encodeToString(raw),
                rp.rpId(),
                credentialIds,
                CHALLENGE_TTL.toSeconds());
    }

    /**
     * Verifies the assertion and, if it holds, issues a single-use enrolment ticket.
     *
     * @return the ticket, or empty if anything did not check out
     */
    public java.util.Optional<Ticket> finish(
            String userId,
            String challengeId,
            byte[] credentialId,
            byte[] clientDataJson,
            byte[] authenticatorData,
            byte[] signature,
            byte[] userHandle) {

        Map<String, String> stored = sessionStore.getAll(challengeKey(challengeId));
        if (stored.isEmpty()) {
            log.warn("enrolment re-auth refused for {}: challenge unknown or already used",
                    userId);
            return java.util.Optional.empty();
        }
        // Burned before verification, not after. A challenge consumed only on success can be
        // retried indefinitely against a captured assertion.
        sessionStore.delete(challengeKey(challengeId));

        if (!PURPOSE_ENROL.equals(stored.get(BiometricConfirmHandler.FIELD_PURPOSE))) {
            log.warn("enrolment re-auth REFUSED for {}: challenge was not issued for enrolment",
                    userId);
            return java.util.Optional.empty();
        }

        String boundUser = stored.get("userId");
        if (boundUser == null || !boundUser.equals(userId)) {
            // Proof of one account's device being used to add a key to another.
            log.warn("enrolment re-auth REFUSED: challenge for {} presented against {}",
                    boundUser, userId);
            return java.util.Optional.empty();
        }

        Challenge challenge = new DefaultChallenge(B64URL_DEC.decode(stored.get("challenge")));

        if (verifier.verify(userId, challenge, credentialId, clientDataJson,
                authenticatorData, signature, userHandle,
                "enrolment re-auth for " + userId).isEmpty()) {
            return java.util.Optional.empty();
        }

        String ticket = B64URL.encodeToString(randomBytes(32));
        sessionStore.setAll(ticketKey(ticket), Map.of("userId", userId), TICKET_TTL);

        log.info("enrolment re-auth CONFIRMED for {}; ticket valid {}s",
                userId, TICKET_TTL.toSeconds());
        return java.util.Optional.of(new Ticket(ticket, TICKET_TTL.toSeconds()));
    }

    /**
     * Consumes a ticket. Single-use: one proof buys one enrolment, so a ticket captured in
     * transit cannot be spent twice.
     *
     * @return true if the ticket was valid for this user and has now been spent
     */
    public boolean consume(String ticket, String userId) {
        if (ticket == null || ticket.isBlank()) {
            return false;
        }
        Map<String, String> stored = sessionStore.getAll(ticketKey(ticket));
        if (stored.isEmpty()) {
            return false;
        }
        sessionStore.delete(ticketKey(ticket));
        return userId.equals(stored.get("userId"));
    }

    static String challengeKey(String challengeId) {
        return CHALLENGE_PREFIX + challengeId;
    }

    static String ticketKey(String ticket) {
        return TICKET_PREFIX + ticket;
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    /** What the browser needs to sign with an authenticator already enrolled. */
    public record ReauthRequest(
            String challengeId,
            String challenge,
            String rpId,
            List<String> credentialIds,
            long timeoutSeconds) {
    }

    /** Proof, redeemable once, at {@code /webauthn/register/start}. */
    public record Ticket(String ticket, long expiresInSeconds) {
    }
}
