package com.srmcem.fam.auth;

import com.srmcem.fam.session.SessionStore;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Counts how codes are entered, for the auto-fill rate.
 *
 * <p>Kept off the hot path deliberately: recording happens only when the caller states an
 * entry method, which the checkout page does and the JMeter load test does not. TC06's
 * latency budget is therefore unaffected.
 *
 * <p>The counters are {@code ephemeral:*} and so carry a TTL, per decision D1. A week is
 * long enough to span the demo and the evidence pack without becoming a permanent record.
 */
@Component
public class AutofillMetrics {

    static final String KEY = SessionStore.EPHEMERAL_PREFIX + "metrics:autofill";
    private static final Duration RETENTION = Duration.ofDays(7);

    private final SessionStore sessionStore;

    public AutofillMetrics(SessionStore sessionStore) {
        this.sessionStore = sessionStore;
    }

    /** Records one entry. No-op when the caller did not state a method. */
    public void record(EntryMethod method) {
        if (method == null) {
            return;
        }
        sessionStore.increment(KEY, method.name(), 1L);
        // HINCRBY creates the key without a TTL, which would breach the ephemeral rule.
        sessionStore.expire(KEY, RETENTION);
    }

    /** Current counts, plus the auto-fill rate the success criteria are measured against. */
    public AutofillReport report() {
        Map<String, String> raw = sessionStore.getAll(KEY);
        Map<EntryMethod, Long> counts = new EnumMap<>(EntryMethod.class);
        long total = 0;
        for (EntryMethod method : EntryMethod.values()) {
            long n = parse(raw.get(method.name()));
            counts.put(method, n);
            total += n;
        }
        long autofilled = counts.get(EntryMethod.WEBOTP) + counts.get(EntryMethod.AUTOCOMPLETE);
        double rate = total == 0 ? 0.0 : (double) autofilled / total;

        return new AutofillReport(
                counts.get(EntryMethod.WEBOTP),
                counts.get(EntryMethod.AUTOCOMPLETE),
                counts.get(EntryMethod.TYPED),
                total,
                Math.round(rate * 1000.0) / 10.0);
    }

    /** Clears the counters, so a demonstration run starts from a clean slate. */
    public void reset() {
        sessionStore.delete(KEY);
    }

    private static long parse(String raw) {
        if (raw == null) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * @param autofillRatePercent share of entries that cost zero keystrokes; the metric
     *                            targets at least 90
     */
    public record AutofillReport(
            long webotp,
            long autocomplete,
            long typed,
            long total,
            double autofillRatePercent) {
    }
}
