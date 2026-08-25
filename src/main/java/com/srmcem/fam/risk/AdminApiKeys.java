package com.srmcem.fam.risk;

import com.srmcem.fam.config.FamProperties;
import com.srmcem.fam.session.SessionStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Who may read the fraud feed.
 *
 * <p>Keys live at {@code durable:apikey:*} - durable because an analyst's credential
 * expiring overnight because a TTL was attached would be the same class of bug as a
 * registered fingerprint expiring, and just as confusing to diagnose.
 *
 * <p><strong>Fails closed.</strong> With no key configured, nothing is seeded and every
 * request is refused. An admin endpoint that is open because it was not configured is worse
 * than one that is broken, because nobody notices.
 *
 * <p>Create and revoke are out of scope by the descope list, which says to seed a single key
 * from config. That is what happens here: one key, seeded at startup, revocable by removing
 * it from Redis.
 */
@Component
public class AdminApiKeys {

    private static final Logger log = LoggerFactory.getLogger(AdminApiKeys.class);

    static final String PREFIX = SessionStore.DURABLE_PREFIX + "apikey:";

    /** Short enough to type, long enough not to be guessed at any useful rate. */
    private static final int MIN_KEY_LENGTH = 16;

    private final SessionStore sessionStore;
    private final String configuredKey;

    public AdminApiKeys(SessionStore sessionStore, FamProperties properties) {
        this.sessionStore = sessionStore;
        this.configuredKey = properties.adminApiKey();
    }

    /**
     * Seeds the configured key once the application is up.
     *
     * <p>Written durably, so a restart does not lock the analyst out and a second instance
     * accepts the same credential without being told about it separately.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void seed() {
        if (!isUsable(configuredKey)) {
            log.warn("no admin API key configured: /admin/risk-events will refuse every "
                    + "request. Set fam.admin-api-key to enable it.");
            return;
        }
        sessionStore.set(keyFor(configuredKey), "fraud-analyst");
        log.info("admin API key seeded; /admin/risk-events is available to holders of it");
    }

    /**
     * Whether a presented key is one this system knows.
     *
     * @return the label the key was issued to, or empty if it is not recognised
     */
    public Optional<String> identify(String presented) {
        if (!isUsable(presented)) {
            return Optional.empty();
        }
        return sessionStore.get(keyFor(presented.trim()));
    }

    /**
     * Constant-time check against the configured key.
     *
     * <p>Used in preference to the Redis lookup where the answer is simply yes or no: a
     * lookup returns as soon as it can, and a caller who can time it learns how much of a
     * guessed key was correct.
     */
    public boolean matchesConfigured(String presented) {
        if (!isUsable(presented) || !isUsable(configuredKey)) {
            return false;
        }
        return MessageDigest.isEqual(
                presented.trim().getBytes(StandardCharsets.UTF_8),
                configuredKey.trim().getBytes(StandardCharsets.UTF_8));
    }

    /** Whether any key is configured at all. */
    public boolean isEnabled() {
        return isUsable(configuredKey);
    }

    static String keyFor(String apiKey) {
        return PREFIX + apiKey;
    }

    private static boolean isUsable(String value) {
        return value != null
                && value.trim().length() >= MIN_KEY_LENGTH
                && !value.startsWith("PASTE_");
    }
}
