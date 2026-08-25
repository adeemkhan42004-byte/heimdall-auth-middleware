package com.srmcem.fam.biometric;

import com.srmcem.fam.session.SessionStore;
import com.srmcem.fam.session.TransactionState;
import com.srmcem.fam.session.TransactionStateStore;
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
 * Module 4 - biometric transaction confirmation. The gate TC03 turns on.
 *
 * <p>Additive to OTP, never a replacement. A transaction on this path needs a correct code
 * <strong>and</strong> a verified assertion; neither substitutes for the other.
 *
 * <p><strong>The challenge is bound to a transaction, not to a session.</strong> That
 * distinction is the whole security property. A session-bound challenge would let an
 * assertion captured while confirming a ₹200 purchase be replayed to authorise a ₹90,000
 * one, because both live in the same session. Here the challenge records the txnId it was
 * issued for, and verification refuses any mismatch - so an assertion authorises exactly the
 * payment the customer was actually shown.
 *
 * <p><strong>Fails closed everywhere.</strong> Every path out of {@link #verifyAssertion}
 * either returns false or throws. There is no branch that authorises by falling through, no
 * catch that swallows an error into a pass, and no default that assumes success. The
 * question asked is "can this be proven?" rather than "is there a reason to refuse?".
 */
@Component
public class BiometricConfirmHandler {

    private static final Logger log = LoggerFactory.getLogger(BiometricConfirmHandler.class);

    private static final String CHALLENGE_PREFIX = SessionStore.EPHEMERAL_PREFIX + "challenge:";

    /** Long enough to reach for a sensor, short enough that a captured challenge is stale. */
    private static final Duration CHALLENGE_TTL = Duration.ofSeconds(60);

    /**
     * What a challenge was minted for.
     *
     * <p>Challenges are typed and the type is checked, because two different flows now issue
     * them. Without this, an assertion collected while proving possession in order to enrol a
     * new device could be presented at the payment gate instead - the signature is genuine,
     * the credential is enrolled, and every other check passes. The user consented to adding
     * a device, not to paying. The purpose is the difference.
     */
    static final String FIELD_PURPOSE = "purpose";

    static final String PURPOSE_PAYMENT = "PAYMENT";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64URL_DEC = Base64.getUrlDecoder();

    private final SessionStore sessionStore;
    private final CredentialStore credentialStore;
    private final TransactionStateStore transactionStates;
    private final WebAuthnProperties rp;
    private final WebAuthnAssertionVerifier verifier;

    public BiometricConfirmHandler(
            SessionStore sessionStore,
            CredentialStore credentialStore,
            TransactionStateStore transactionStates,
            WebAuthnProperties rp,
            WebAuthnAssertionVerifier verifier) {
        this.sessionStore = sessionStore;
        this.credentialStore = credentialStore;
        this.transactionStates = transactionStates;
        this.rp = rp;
        this.verifier = verifier;
    }

    /**
     * Issues a challenge for one transaction. The {@code requestConfirmation()} of the design.
     *
     * @throws BiometricException if the transaction is unknown, has not passed its OTP, does
     *                            not require step-up, or belongs to a user with no
     *                            registered authenticator
     */
    public ConfirmationRequest requestConfirmation(String txnId) {
        TransactionState state = transactionStates.find(txnId)
                .orElseThrow(() -> new BiometricException(
                        "transaction is unknown or has expired"));

        // Order matters: the OTP is the primary factor and must already have been satisfied.
        // Offering a biometric prompt before the code was verified would invert the design.
        if (!state.otpVerified()) {
            throw new BiometricException("the one-time code has not been verified yet");
        }
        if (!state.route().requiresStepUp()) {
            throw new BiometricException("this transaction does not require step-up");
        }
        if (state.biometricVerified()) {
            throw new BiometricException("this transaction has already been confirmed");
        }

        /*
          Every authenticator this account has enrolled is offered. The browser picks
          whichever one is actually present - the phone in the customer's hand, or the
          platform authenticator built into the computer they are sitting at - and quotes
          its credential id back at finish time. Offering only one would mean a customer
          with two registered devices could be refused for holding the wrong one.
        */
        List<String> credentialIds = credentialStore.credentialIds(state.userId());
        if (credentialIds.isEmpty()) {
            throw new BiometricException("no authenticator is registered for this account");
        }

        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String challengeId = B64URL.encodeToString(randomBytes(16));

        sessionStore.setAll(
                challengeKey(challengeId),
                Map.of(
                        "challenge", B64URL.encodeToString(raw),
                        "userId", state.userId(),
                        // The binding. Verification compares this against the txnId supplied
                        // at finish time and refuses any mismatch.
                        "txnId", txnId,
                        FIELD_PURPOSE, PURPOSE_PAYMENT),
                CHALLENGE_TTL);

        log.info("step-up challenge {} issued for txn {} (amount {}, {} authenticator(s) offered)",
                challengeId, txnId, state.amount(), credentialIds.size());

        return new ConfirmationRequest(
                challengeId,
                B64URL.encodeToString(raw),
                rp.rpId(),
                credentialIds,
                CHALLENGE_TTL.toSeconds(),
                state.amount());
    }

    /**
     * Verifies an assertion against a specific transaction. The
     * {@code verifyAssertion():boolean} of the design.
     *
     * <p>Checks, in order: the challenge exists and has not been used; it was issued for
     * this exact transaction; the credential is one this user registered; and then WebAuthn4J
     * verifies the signature, the origin, the RP ID hash, the user-verification flag and the
     * signature counter.
     *
     * @return true only when every check passed
     */
    public boolean verifyAssertion(
            String txnId,
            String challengeId,
            byte[] credentialId,
            byte[] clientDataJson,
            byte[] authenticatorData,
            byte[] signature,
            byte[] userHandle) {

        Map<String, String> stored = sessionStore.getAll(challengeKey(challengeId));
        if (stored.isEmpty()) {
            log.warn("step-up refused for txn {}: challenge unknown or already used", txnId);
            return false;
        }
        // Burned before verification, not after. A challenge that is consumed only on
        // success can be retried indefinitely against a captured assertion.
        sessionStore.delete(challengeKey(challengeId));

        String purpose = stored.get(FIELD_PURPOSE);
        if (!PURPOSE_PAYMENT.equals(purpose)) {
            // A challenge minted for some other flow. Genuine signature, genuine credential,
            // wrong consent - the customer never agreed to a payment.
            log.warn("step-up REFUSED for txn {}: challenge was issued for '{}', not a payment",
                    txnId, purpose);
            return false;
        }

        String boundTxnId = stored.get("txnId");
        if (boundTxnId == null || !boundTxnId.equals(txnId)) {
            // An assertion for a different payment. This is the replay this binding exists
            // to stop, so it is logged as an attempt rather than as a mistake.
            log.warn("step-up REFUSED: assertion for txn {} presented against txn {}",
                    boundTxnId, txnId);
            return false;
        }

        Challenge challenge = new DefaultChallenge(B64URL_DEC.decode(stored.get("challenge")));

        boolean verified = verifier.verify(
                stored.get("userId"), challenge, credentialId, clientDataJson,
                authenticatorData, signature, userHandle,
                "step-up for txn " + txnId).isPresent();

        if (!verified) {
            return false;
        }

        log.info("step-up CONFIRMED for txn {}", txnId);
        return true;
    }

    static String challengeKey(String challengeId) {
        return CHALLENGE_PREFIX + challengeId;
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    /**
     * What the browser needs for {@code navigator.credentials.get()}.
     *
     * @param credentialIds every authenticator enrolled on this account, for
     *                      {@code allowCredentials}. The browser selects the one present.
     * @param amount echoed back so the page can show what is being confirmed. A customer
     *               asked for a fingerprint should be able to see what they are approving.
     */
    public record ConfirmationRequest(
            String challengeId,
            String challenge,
            String rpId,
            List<String> credentialIds,
            long timeoutSeconds,
            java.math.BigDecimal amount) {
    }
}
