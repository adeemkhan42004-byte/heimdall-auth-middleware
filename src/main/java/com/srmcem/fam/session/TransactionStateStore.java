package com.srmcem.fam.session;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.srmcem.fam.config.FamProperties;
import java.time.Duration;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Where a transaction's authorisation state lives.
 *
 * <p>Ephemeral by definition: a transaction that nobody finishes must not sit half-authorised
 * forever. The TTL is {@code fam.session-ttl-seconds}, long enough for a customer to receive
 * a code, read it, and answer a biometric prompt without hurrying.
 *
 * <p>In Redis rather than in memory for the reason all state here is: no session affinity.
 * The instance that issues a challenge need not be the one that verifies the assertion.
 */
@Component
public class TransactionStateStore {

    private static final Logger log = LoggerFactory.getLogger(TransactionStateStore.class);

    static final String PREFIX = SessionStore.EPHEMERAL_PREFIX + "txn:";

    private final SessionStore sessionStore;
    private final ObjectMapper mapper;
    private final Duration ttl;

    public TransactionStateStore(
            SessionStore sessionStore, ObjectMapper mapper, FamProperties properties) {
        this.sessionStore = sessionStore;
        this.mapper = mapper;
        this.ttl = Duration.ofSeconds(properties.sessionTtlSeconds());
    }

    /** Writes the state, re-arming its TTL. */
    public void save(TransactionState state) {
        try {
            sessionStore.set(keyFor(state.txnId()), mapper.writeValueAsString(state), ttl);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                    "could not serialise transaction state for " + state.txnId(), e);
        }
    }

    /** Reads the state, if the transaction is still live. */
    public Optional<TransactionState> find(String txnId) {
        if (txnId == null || txnId.isBlank()) {
            return Optional.empty();
        }
        return sessionStore.get(keyFor(txnId)).flatMap(this::parse);
    }

    /** Removes it. Called once a transaction has completed, so it cannot be replayed. */
    public boolean delete(String txnId) {
        return sessionStore.delete(keyFor(txnId));
    }

    public String keyFor(String txnId) {
        return PREFIX + txnId.trim();
    }

    public Duration ttl() {
        return ttl;
    }

    private Optional<TransactionState> parse(String json) {
        try {
            return Optional.of(mapper.readValue(json, TransactionState.class));
        } catch (JsonProcessingException e) {
            // Unreadable state is treated as no state, which fails closed: the transaction
            // cannot be shown to be authorised, so it is not.
            log.error("transaction state could not be parsed; treating as absent", e);
            return Optional.empty();
        }
    }
}
