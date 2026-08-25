package com.srmcem.fam.shield;

import com.srmcem.fam.config.FamProperties;
import com.srmcem.fam.session.SessionStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Module 2, part one - sliding-window velocity counting.
 *
 * <p>Answers one question per dimension: how many attempts has this card, this address or
 * this device made in the last {@code fam.velocity-window} seconds. P8 turns those numbers
 * into a score; this class only counts, and counts honestly.
 *
 * <p>A sliding window rather than a fixed bucket, because fixed buckets are trivially gamed:
 * with a per-minute bucket an attacker fires their whole burst at 59 seconds past the minute
 * and again at 1 second past the next, and never trips the limit. Every event here is scored
 * by its own timestamp and ages out individually.
 *
 * <p>All three dimensions are updated in a single Redis round trip, which is what keeps the
 * the throughput target reachable.
 */
@Component
public class VelocityEngine {

    private final SessionStore sessionStore;
    private final Duration window;

    public VelocityEngine(SessionStore sessionStore, FamProperties properties) {
        this.sessionStore = sessionStore;
        this.window = Duration.ofSeconds(properties.velocityWindow());
    }

    /**
     * Records one attempt against every supplied subject and returns the resulting counts.
     *
     * <p>Dimensions with no subject are skipped rather than counted under a placeholder.
     * Bucketing every anonymous request under one "unknown" key would make that key look
     * like an attack within minutes and would be the first false positive to fire.
     *
     * @param subjects  the subject per dimension; entries with a null or blank value are
     *                  ignored
     * @param eventId   unique per attempt - the transaction id. A repeat re-scores the same
     *                  member rather than counting twice.
     * @return count within the window for each dimension that was recorded
     */
    public Map<VelocityDimension, Long> record(
            Map<VelocityDimension, String> subjects, String eventId) {

        List<VelocityDimension> present = new ArrayList<>();
        List<String> keys = new ArrayList<>();

        for (VelocityDimension dimension : VelocityDimension.values()) {
            String subject = subjects == null ? null : subjects.get(dimension);
            if (subject == null || subject.isBlank()) {
                continue;
            }
            present.add(dimension);
            keys.add(dimension.keyFor(subject.trim()));
        }

        Map<VelocityDimension, Long> counts = new EnumMap<>(VelocityDimension.class);
        if (keys.isEmpty()) {
            return counts;
        }

        List<Long> results = sessionStore.recordInWindows(keys, eventId, window);
        for (int i = 0; i < present.size(); i++) {
            counts.put(present.get(i), i < results.size() ? results.get(i) : 0L);
        }
        return counts;
    }

    /** Current count for one subject, without recording an attempt. */
    public long count(VelocityDimension dimension, String subject) {
        if (subject == null || subject.isBlank()) {
            return 0L;
        }
        return sessionStore.windowCount(dimension.keyFor(subject.trim()), window);
    }

    /** Width of the window every count is taken over. */
    public Duration window() {
        return window;
    }
}
