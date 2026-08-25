package com.srmcem.fam.risk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.srmcem.fam.session.SessionStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The fraud analyst's feed.
 *
 * <p>Decision D2 in one class: a capped Redis list, read back as JSON, and no dashboard. Fig
 * design drew the analyst as an external system while also putting "Review Fraud and Risk
 * Reports" inside the boundary; serving the data without building a UI satisfies both
 * readings, and keeps the count at exactly five modules - this is an output
 * interface on the risk module, not a sixth one.
 *
 * <p>Capped at 500 by {@code LPUSH} then {@code LTRIM}, newest first. An unbounded fraud log
 * is a memory leak that grows fastest exactly when an attack is underway.
 *
 * <p><strong>Recording never breaks a transaction.</strong> A failure to write to the log is
 * swallowed after being logged conventionally: an analyst losing one row is a far smaller
 * problem than a customer losing a payment because the audit trail had a bad day.
 */
@Component
public class RiskEventLog {

    private static final Logger log = LoggerFactory.getLogger(RiskEventLog.class);

    static final String KEY = SessionStore.EPHEMERAL_PREFIX + "riskevents";

    /** Per the submitted design: LPUSH then LTRIM 0 499. */
    static final int CAPACITY = 500;

    /** Long enough to span a demonstration and the evidence pack, not a permanent record. */
    private static final Duration RETENTION = Duration.ofDays(7);

    private final SessionStore sessionStore;
    private final ObjectMapper mapper;

    public RiskEventLog(SessionStore sessionStore, ObjectMapper mapper) {
        this.sessionStore = sessionStore;
        this.mapper = mapper;
    }

    /** Records one decision. Never throws. */
    public void record(RiskEvent event) {
        if (event == null) {
            return;
        }
        try {
            sessionStore.pushCapped(KEY, mapper.writeValueAsString(event), CAPACITY, RETENTION);
        } catch (JsonProcessingException | RuntimeException e) {
            log.error("could not record risk event for txn {}", event.txnId(), e);
        }
    }

    /**
     * Most recent events first.
     *
     * @param limit how many to return, clamped to the capacity of the log
     */
    public List<RiskEvent> recent(int limit) {
        int capped = Math.max(1, Math.min(limit, CAPACITY));
        List<String> raw = sessionStore.range(KEY, 0, capped - 1L);

        List<RiskEvent> events = new ArrayList<>(raw.size());
        for (String json : raw) {
            try {
                events.add(mapper.readValue(json, RiskEvent.class));
            } catch (JsonProcessingException e) {
                // One unreadable row must not cost the analyst the whole feed.
                log.warn("skipping an unreadable risk event", e);
            }
        }
        return events;
    }

    /** How many events the log currently holds. */
    public long size() {
        return sessionStore.listSize(KEY);
    }

    /** Clears the log, so a demonstration starts from nothing. */
    public void clear() {
        sessionStore.delete(KEY);
    }
}
