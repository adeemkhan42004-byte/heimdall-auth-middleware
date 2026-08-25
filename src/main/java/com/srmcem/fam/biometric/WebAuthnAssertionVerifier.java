package com.srmcem.fam.biometric;

import com.webauthn4j.WebAuthnManager;
import com.webauthn4j.converter.AttestedCredentialDataConverter;
import com.webauthn4j.converter.util.ObjectConverter;
import com.webauthn4j.credential.CredentialRecord;
import com.webauthn4j.credential.CredentialRecordImpl;
import com.webauthn4j.data.AuthenticationParameters;
import com.webauthn4j.data.AuthenticationRequest;
import com.webauthn4j.data.attestation.statement.NoneAttestationStatement;
import com.webauthn4j.data.client.Origin;
import com.webauthn4j.data.client.challenge.Challenge;
import com.webauthn4j.server.ServerProperty;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Checks that an assertion was really produced by an authenticator this account registered.
 *
 * <p>Two different things need this answer: the step-up gate on a payment, and proof that
 * someone already holds an enrolled device before they may add another. They differ only in
 * what the challenge was bound to - the signature check itself is identical, and it is the
 * part where a mistake silently authorises an attacker. Duplicating it so the two callers
 * could each keep their own copy is how one of them ends up subtly weaker than the other, so
 * there is exactly one copy and both callers use it.
 *
 * <p>Verifies the signature, the origin, the RP ID hash, that user verification actually
 * happened, and that the signature counter advanced. Fails closed: every path out either
 * returns empty or false, and there is no branch that passes by falling through.
 */
@Component
public class WebAuthnAssertionVerifier {

    private static final Logger log = LoggerFactory.getLogger(WebAuthnAssertionVerifier.class);

    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

    private final CredentialStore credentialStore;
    private final WebAuthnProperties rp;
    private final WebAuthnManager webAuthnManager;
    private final AttestedCredentialDataConverter attestedConverter;

    public WebAuthnAssertionVerifier(CredentialStore credentialStore, WebAuthnProperties rp) {
        this.credentialStore = credentialStore;
        this.rp = rp;
        this.webAuthnManager = WebAuthnManager.createNonStrictWebAuthnManager();
        this.attestedConverter = new AttestedCredentialDataConverter(new ObjectConverter());
    }

    /**
     * Verifies one assertion against a challenge, and advances the signature counter of the
     * authenticator that actually signed.
     *
     * @param context short label naming what this assertion is for, used only in the log so a
     *                refused payment and a refused enrolment can be told apart
     * @return the credential that signed, or empty if anything at all did not check out
     */
    public Optional<StoredCredential> verify(
            String userId,
            Challenge challenge,
            byte[] credentialId,
            byte[] clientDataJson,
            byte[] authenticatorData,
            byte[] signature,
            byte[] userHandle,
            String context) {

        String presentedId = B64URL.encodeToString(credentialId);

        /*
          Look up the credential the browser actually used, rather than assuming which one it
          would be. With several devices enrolled, the counter that must be checked and
          advanced belongs to the authenticator that signed - crediting the wrong one would
          both miss a genuine clone and refuse a genuine device on its next use.
        */
        Optional<StoredCredential> maybeCredential = credentialStore.find(userId, presentedId);
        if (maybeCredential.isEmpty()) {
            log.warn("{} REFUSED: credential {} is not enrolled for {}",
                    context, abbreviate(presentedId), userId);
            return Optional.empty();
        }
        StoredCredential credential = maybeCredential.get();

        ServerProperty serverProperty =
                new ServerProperty(new Origin(rp.origin()), rp.rpId(), challenge);

        try {
            /*
              Rebuilt from what was stored at registration: the COSE public key inside the
              attested credential data, plus the counter last seen. Attestation statement is
              null because attestation was never verified (P10) and is not needed to check a
              signature - the public key alone does that.
            */
            CredentialRecord record = new CredentialRecordImpl(
                    new NoneAttestationStatement(),
                    null, null, null,
                    credential.signCount(),
                    attestedConverter.convert(
                            Base64.getDecoder().decode(credential.attestedCredentialData())),
                    null, null, null, null);

            var authenticationData = webAuthnManager.verify(
                    new AuthenticationRequest(
                            credentialId, userHandle, authenticatorData, clientDataJson,
                            null, signature),
                    new AuthenticationParameters(
                            serverProperty,
                            record,
                            List.of(credentialId),
                            // User verification required: the assertion must prove a human
                            // was verified by the authenticator, not merely that it was
                            // touched. Without this TC03 proves nothing.
                            true,
                            false));

            long presentedCount = authenticationData.getAuthenticatorData().getSignCount();
            if (!signCountAcceptable(credential.signCount(), presentedCount)) {
                // A counter that fails to advance is the documented signal for a cloned
                // authenticator: two copies of the same private key, counting separately.
                log.warn("{} REFUSED for {}: signature counter did not advance ({} -> {}), "
                                + "possible cloned authenticator",
                        context, userId, credential.signCount(), presentedCount);
                return Optional.empty();
            }

            StoredCredential advanced = credential.withSignCount(presentedCount);
            credentialStore.save(advanced);
            return Optional.of(advanced);

        } catch (RuntimeException e) {
            // Signature, origin, RP ID hash or user-verification failed. Refused, and the
            // reason stays in the log.
            log.warn("{} REFUSED for {}: {}", context, userId, e.toString());
            return Optional.empty();
        }
    }

    /**
     * Some authenticators, notably many platform ones, never implement a counter and report
     * zero forever. A zero-on-both-sides reading therefore cannot be treated as a clone, or
     * the gate would refuse every genuine confirmation on those devices. Once a counter is in
     * use, it must strictly advance.
     */
    private static boolean signCountAcceptable(long stored, long presented) {
        if (stored == 0 && presented == 0) {
            return true;
        }
        return presented > stored;
    }

    static String abbreviate(String value) {
        if (value == null) {
            return "null";
        }
        return value.length() <= 12 ? value : value.substring(0, 12) + "...";
    }
}
