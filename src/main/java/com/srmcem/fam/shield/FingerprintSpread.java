package com.srmcem.fam.shield;

import com.srmcem.fam.config.FamProperties;
import com.srmcem.fam.session.SessionStore;
import java.time.Duration;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * How many distinct addresses one device has been seen behind.
 *
 * <p>This is the signal TC05 turns on. Distributed low-and-slow carding spreads a handful of
 * attempts across many source addresses, so every per-IP counter stays comfortably below its
 * threshold and per-IP rate limiting never fires. What the attacker cannot cheaply vary is
 * the browser doing the asking - one fingerprint surfacing behind twenty addresses is not
 * something legitimate traffic does.
 *
 * <p>The horizon is {@code fam.scoring.cross-ip-window-seconds}, deliberately much longer
 * than the velocity window. Low-and-slow means slow: over sixty seconds there is nothing to
 * see, and being invisible at that timescale is the entire attack.
 *
 * <p>The design draws this as {@code fingerprintDB:Map} on the shield. An in-memory map on a
 * singleton would not survive a restart and would give each instance its own private view -
 * two instances behind a load balancer would each see half an attack and neither would fire.
 * It lives in Redis for the same reason all other state does: no session affinity.
 */
@Component
public class FingerprintSpread {

    private static final String PREFIX = SessionStore.EPHEMERAL_PREFIX + "fpspread:";

    private final SessionStore sessionStore;
    private final Duration horizon;

    public FingerprintSpread(SessionStore sessionStore, FamProperties properties) {
        this.sessionStore = sessionStore;
        this.horizon = Duration.ofSeconds(properties.scoring().crossIpWindowSeconds());
    }

    /**
     * Records that this device has now been seen at this address, and reports how many
     * distinct addresses it has used within the horizon.
     *
     * <p>The address is the sorted-set member, so a device hammering one address re-scores a
     * single entry and stays at a spread of one. Only genuinely new addresses raise the
     * count, which is what separates this signal from plain velocity.
     *
     * @return distinct addresses seen for this fingerprint, at least 1 when recorded
     */
    public long recordAndCount(String fingerprintId, String ip) {
        if (isBlank(fingerprintId) || isBlank(ip)) {
            return 0L;
        }
        List<Long> counts = sessionStore.recordInWindows(
                List.of(keyFor(fingerprintId)), ip.trim(), horizon);
        return counts.isEmpty() ? 0L : counts.get(0);
    }

    /** Distinct addresses for this fingerprint, without recording a new sighting. */
    public long count(String fingerprintId) {
        if (isBlank(fingerprintId)) {
            return 0L;
        }
        return sessionStore.windowCount(keyFor(fingerprintId), horizon);
    }

    /** Redis key holding one device's address set. */
    public String keyFor(String fingerprintId) {
        return PREFIX + fingerprintId.trim();
    }

    /** The correlation horizon, for logging and tests. */
    public Duration horizon() {
        return horizon;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
