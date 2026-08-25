package com.srmcem.fam.biometric;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.srmcem.fam.session.SessionStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Where registered authenticators live.
 *
 * <p>This is the {@code publicKeyStore:Map} of the design. It is not an in-memory map: one would be
 * emptied by every restart, and each instance behind a load balancer would hold a different
 * half of the registrations, so a customer would be asked to re-enrol depending on which
 * instance answered. Registrations are the one thing in this system that must outlive
 * everything else, which is exactly why they use the {@code durable:} namespace.
 *
 * <p><strong>A user may enrol more than one authenticator.</strong> One key per user held a
 * single credential, so enrolling a laptop silently destroyed the phone that was already
 * registered - the write succeeded, nothing was logged as lost, and the failure only
 * surfaced later as a step-up that could not be satisfied on a device that used to work.
 * WebAuthn is built for this: {@code allowCredentials} is a list in the specification, and a
 * person with a phone and a computer has two authenticators whether or not this store admits
 * it. Registrations are held as a JSON array under one key per user.
 *
 * <p>Contains no secret. A WebAuthn public key is public by design; the private key never
 * leaves the authenticator's hardware and cannot be extracted from it. That is the whole
 * point of the scheme, and it is why a leak of this store does not let anyone authenticate.
 */
@Component
public class CredentialStore {

    private static final Logger log = LoggerFactory.getLogger(CredentialStore.class);

    static final String PREFIX = SessionStore.DURABLE_PREFIX + "pubkey:";

    /**
     * How many authenticators one account may enrol.
     *
     * <p>Bounded because this is a durable key with no expiry: without a cap, a scripted
     * caller could grow a single Redis value without limit and nothing would ever reclaim
     * it. Five covers a phone, a laptop and a spare with room over.
     */
    static final int MAX_PER_USER = 5;

    private static final TypeReference<List<StoredCredential>> LIST_TYPE =
            new TypeReference<>() {};

    private final SessionStore sessionStore;
    private final ObjectMapper mapper;

    public CredentialStore(SessionStore sessionStore, ObjectMapper mapper) {
        this.sessionStore = sessionStore;
        this.mapper = mapper;
    }

    /**
     * Adds a registration, or replaces the entry for an authenticator already enrolled.
     *
     * <p>Matching is by credential id, so re-enrolling the same device updates it in place
     * rather than adding a duplicate, and writing back an advanced signature counter cannot
     * accidentally create a second copy.
     *
     * <p>Written through {@code SessionStore.set(key, value)} - the overload that takes no
     * TTL and rejects ephemeral keys. There is deliberately no code path that can attach an
     * expiry to a registered key.
     *
     * @throws IllegalStateException if the account already holds {@link #MAX_PER_USER}
     *                               different authenticators
     */
    public void save(StoredCredential credential) {
        List<StoredCredential> existing = new ArrayList<>(findAll(credential.userId()));

        int at = indexOf(existing, credential.credentialId());
        boolean isNew = at < 0;

        if (isNew) {
            if (existing.size() >= MAX_PER_USER) {
                throw new IllegalStateException(
                        "account already has the maximum of " + MAX_PER_USER
                                + " registered authenticators");
            }
            existing.add(credential);
        } else {
            existing.set(at, credential);
        }

        write(credential.userId(), existing);

        if (isNew) {
            log.info("registered authenticator for {} (credentialId {}, rpId {}) - {} now enrolled",
                    credential.userId(), abbreviate(credential.credentialId()),
                    credential.rpId(), existing.size());
        }
    }

    /** Every authenticator this user has enrolled, oldest first. Never null. */
    public List<StoredCredential> findAll(String userId) {
        if (userId == null || userId.isBlank()) {
            return List.of();
        }
        return sessionStore.get(keyFor(userId)).map(this::parse).orElseGet(List::of);
    }

    /** One specific authenticator, matched by the credential id the browser quoted back. */
    public Optional<StoredCredential> find(String userId, String credentialId) {
        if (credentialId == null || credentialId.isBlank()) {
            return Optional.empty();
        }
        return findAll(userId).stream()
                .filter(c -> credentialId.equals(c.credentialId()))
                .findFirst();
    }

    /** The credential ids this user may authenticate with, for {@code allowCredentials}. */
    public List<String> credentialIds(String userId) {
        return findAll(userId).stream().map(StoredCredential::credentialId).toList();
    }

    /** Whether this user has enrolled at least one authenticator. */
    public boolean isRegistered(String userId) {
        return !findAll(userId).isEmpty();
    }

    /** How many authenticators this user has enrolled. */
    public int count(String userId) {
        return findAll(userId).size();
    }

    /**
     * Removes every registration for a user. Used when a domain change has invalidated them,
     * and by tests - never as part of a transaction.
     */
    public boolean delete(String userId) {
        return sessionStore.delete(keyFor(userId));
    }

    /**
     * Removes one authenticator, leaving the account's others intact.
     *
     * @return true if that credential was enrolled and has been removed
     */
    public boolean delete(String userId, String credentialId) {
        List<StoredCredential> existing = new ArrayList<>(findAll(userId));
        int at = indexOf(existing, credentialId);
        if (at < 0) {
            return false;
        }
        existing.remove(at);

        if (existing.isEmpty()) {
            // An empty array would be indistinguishable from an unregistered account to
            // every caller, so remove the key rather than leave an empty one behind.
            return sessionStore.delete(keyFor(userId));
        }
        write(userId, existing);
        log.info("removed authenticator {} for {} - {} still enrolled",
                abbreviate(credentialId), userId, existing.size());
        return true;
    }

    /** Redis key holding one user's authenticators. */
    public String keyFor(String userId) {
        return PREFIX + userId.trim();
    }

    private void write(String userId, List<StoredCredential> credentials) {
        try {
            sessionStore.set(keyFor(userId), mapper.writeValueAsString(credentials));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("could not serialise credentials for " + userId, e);
        }
    }

    private static int indexOf(List<StoredCredential> credentials, String credentialId) {
        for (int i = 0; i < credentials.size(); i++) {
            if (credentials.get(i).credentialId().equals(credentialId)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Reads the stored value, accepting either shape.
     *
     * <p>This key held a single credential object before an account could enrol more than
     * one. Anything written then is still valid and is read as a one-element list, so an
     * already-enrolled device keeps working rather than appearing to have been forgotten.
     * The next write promotes it to the array form.
     */
    private List<StoredCredential> parse(String json) {
        String trimmed = json.trim();
        try {
            if (trimmed.startsWith("[")) {
                return mapper.readValue(trimmed, LIST_TYPE);
            }
            return List.of(mapper.readValue(trimmed, StoredCredential.class));
        } catch (JsonProcessingException e) {
            // A stored credential that cannot be read is treated as absent rather than as an
            // error: the customer re-enrols, which is recoverable. Throwing here would lock
            // them out of a working authenticator over a serialisation change.
            log.error("stored credentials could not be parsed; treating as unregistered", e);
            return List.of();
        }
    }

    private static String abbreviate(String value) {
        if (value == null) {
            return "null";
        }
        return value.length() <= 12 ? value : value.substring(0, 12) + "...";
    }
}
