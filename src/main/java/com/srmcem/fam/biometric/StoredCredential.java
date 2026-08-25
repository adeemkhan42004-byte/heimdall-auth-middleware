package com.srmcem.fam.biometric;

/**
 * One registered authenticator, as it is held in Redis.
 *
 * <p>Lives at {@code durable:pubkey:{userId}} with <strong>no TTL</strong>, and Redis runs
 * with AOF persistence. Both halves matter: a TTL here would silently delete a registered
 * fingerprint overnight, and the failure would present days later as a WebAuthn bug rather
 * than as an expiry. {@code SessionStore} makes that mistake unreachable - the method that
 * writes durable keys cannot be given a TTL.
 *
 * <p>Contains no secret. A WebAuthn public key is public by design; the private key never
 * leaves the authenticator's hardware and cannot be extracted from it. That is the whole
 * point of the scheme, and it is why a leak of this store does not let anyone authenticate.
 *
 * @param userId               who this authenticator belongs to
 * @param credentialId         base64url identifier the browser quotes back at assertion time
 * @param attestedCredentialData base64 of the CBOR attested credential data, holding the
 *                             COSE public key and the authenticator's AAGUID
 * @param signCount            the authenticator's signature counter as last seen. A counter
 *                             that fails to advance is the signal for a cloned authenticator,
 *                             checked at P11
 * @param rpId                 the relying party this credential was registered against.
 *                             Stored so a domain change is detected explicitly rather than
 *                             presenting as an unexplained verification failure
 * @param registeredAtEpochMs  when enrolment happened, for the evidence pack
 */
public record StoredCredential(
        String userId,
        String credentialId,
        String attestedCredentialData,
        long signCount,
        String rpId,
        long registeredAtEpochMs) {

    /** A copy with the signature counter advanced, written back after each assertion. */
    public StoredCredential withSignCount(long newCount) {
        return new StoredCredential(
                userId, credentialId, attestedCredentialData, newCount, rpId,
                registeredAtEpochMs);
    }
}
