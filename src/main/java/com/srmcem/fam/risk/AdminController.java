package com.srmcem.fam.risk;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The fraud analyst's interface. JSON, read-only, key-protected, and <strong>not a
 * dashboard</strong> (decision D2).
 *
 * <p>The original design drew the analyst as an external system while also placing "Review Fraud and
 * Risk Reports" inside the system boundary. Serving the data and letting the analyst bring
 * their own tools honours both, and keeps the count at exactly five modules:
 * this is an output interface on the risk module, not a sixth module (decision D3).
 *
 * <p>Every response is refused without a recognised key. The feed carries source addresses
 * and device identifiers - which is precisely what makes it useful to an analyst and exactly
 * why it is not public.
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private static final Logger log = LoggerFactory.getLogger(AdminController.class);

    private static final String HEADER = "X-API-Key";
    private static final int DEFAULT_LIMIT = 100;

    private final RiskEventLog eventLog;
    private final AdminApiKeys apiKeys;

    public AdminController(RiskEventLog eventLog, AdminApiKeys apiKeys) {
        this.eventLog = eventLog;
        this.apiKeys = apiKeys;
    }

    /**
     * The most recent decisions, newest first.
     *
     * @param blockedOnly narrow to traffic that was stopped - the common question
     * @return 200 with the feed, or 401 with no body
     */
    @GetMapping("/risk-events")
    public ResponseEntity<RiskEventPage> riskEvents(
            @RequestHeader(value = HEADER, required = false) String apiKey,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "false") boolean blockedOnly) {

        if (!authorised(apiKey)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        List<RiskEvent> events = eventLog.recent(limit <= 0 ? DEFAULT_LIMIT : limit);
        if (blockedOnly) {
            events = events.stream().filter(RiskEvent::wasStopped).toList();
        }

        long stopped = events.stream().filter(RiskEvent::wasStopped).count();
        return ResponseEntity.ok(new RiskEventPage(
                events.size(), stopped, eventLog.size(), RiskEventLog.CAPACITY, events));
    }

    /** Clears the feed, so a demonstration starts from an empty log. */
    @DeleteMapping("/risk-events")
    public ResponseEntity<Void> clear(
            @RequestHeader(value = HEADER, required = false) String apiKey) {

        if (!authorised(apiKey)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        eventLog.clear();
        return ResponseEntity.noContent().build();
    }

    /**
     * A presented key must both match the configured one and be present in Redis.
     *
     * <p>Both, not either: the constant-time comparison keeps a guessed key from being
     * narrowed down by timing, and the Redis lookup means a key can be revoked by deleting
     * it without a redeploy.
     */
    private boolean authorised(String apiKey) {
        if (!apiKeys.isEnabled()) {
            log.warn("/admin/risk-events refused: no admin API key is configured");
            return false;
        }
        if (!apiKeys.matchesConfigured(apiKey) || apiKeys.identify(apiKey).isEmpty()) {
            log.warn("/admin/risk-events refused: unrecognised or missing key");
            return false;
        }
        return true;
    }

    /**
     * @param returned how many events this response carries
     * @param stopped  how many of those were refused traffic
     * @param held     how many the log currently holds in total
     * @param capacity the cap, so a reader can tell whether events are being discarded
     */
    public record RiskEventPage(
            int returned, long stopped, long held, int capacity, List<RiskEvent> events) {
    }
}
