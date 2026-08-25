package com.srmcem.fam.risk;

import static org.assertj.core.api.Assertions.assertThat;

import com.srmcem.fam.shield.ShieldAssessment;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import com.srmcem.fam.session.SessionStore;

@SpringBootTest
@EnabledIf("com.srmcem.fam.RedisAvailable#isReachable")
class RiskEventLogTest {

    @Autowired
    RiskEventLog eventLog;

    @Autowired
    SessionStore sessionStore;

    @BeforeEach
    void clean() {
        eventLog.clear();
    }

    private static RiskDecision decision(RiskLevel level, Route route, double score) {
        return new RiskDecision(
                level, route, "test", score, new BigDecimal("1999.00"),
                new ShieldAssessment(score, score >= 0.8, 4, 3, 0, 12,
                        Map.of("crossAddress", 1.0, "ipVelocity", 0.2)));
    }

    private void record(String txnId, RiskLevel level, Route route, double score) {
        eventLog.record(RiskEvent.routed(
                txnId, "merchant-001", decision(level, route, score), "203.0.113.7", "dev-abc"));
    }

    @Test
    @DisplayName("events come back newest first, with their component scores intact")
    void newestFirstWithSignals() {
        record("txn-1", RiskLevel.LOW, Route.OTP_ONLY, 0.10);
        record("txn-2", RiskLevel.BLOCKED, Route.REJECT, 0.93);

        var events = eventLog.recent(10);

        assertThat(events).hasSize(2);
        assertThat(events.get(0).txnId()).isEqualTo("txn-2");
        assertThat(events.get(0).level()).isEqualTo(RiskLevel.BLOCKED);
        assertThat(events.get(0).signals())
                .as("a verdict without its components cannot be acted on")
                .containsEntry("crossAddress", 1.0);
        assertThat(events.get(0).ip()).isEqualTo("203.0.113.7");
        assertThat(events.get(0).device()).isEqualTo("dev-abc");
    }

    @Test
    @DisplayName("the log is capped, and it is the OLDEST entries that are discarded")
    void capsAtCapacityDiscardingOldest() {
        for (int i = 0; i < RiskEventLog.CAPACITY + 40; i++) {
            record("txn-" + i, RiskLevel.LOW, Route.OTP_ONLY, 0.1);
        }

        assertThat(eventLog.size()).isEqualTo(RiskEventLog.CAPACITY);

        var events = eventLog.recent(RiskEventLog.CAPACITY);
        assertThat(events.get(0).txnId())
                .as("the newest entry must survive - it is the one an analyst wants")
                .isEqualTo("txn-" + (RiskEventLog.CAPACITY + 39));
        assertThat(events).extracting(RiskEvent::txnId).doesNotContain("txn-0");
    }

    @Test
    @DisplayName("a request for more than the cap returns the cap, not an error")
    void limitIsClamped() {
        record("txn-1", RiskLevel.LOW, Route.OTP_ONLY, 0.1);

        assertThat(eventLog.recent(100000)).hasSize(1);
        assertThat(eventLog.recent(0)).hasSize(1);
        assertThat(eventLog.recent(-5)).hasSize(1);
    }

    @Test
    @DisplayName("the feed key is ephemeral and carries a TTL, per decision D1")
    void feedIsEphemeral() {
        record("txn-1", RiskLevel.LOW, Route.OTP_ONLY, 0.1);

        assertThat(RiskEventLog.KEY).startsWith(SessionStore.EPHEMERAL_PREFIX);
        assertThat(sessionStore.timeToLive(RiskEventLog.KEY))
                .isPresent().get()
                .satisfies(ttl -> assertThat(ttl).isGreaterThan(Duration.ofDays(6)));
    }

    @Test
    @DisplayName("blocked traffic is identifiable, which is the analyst's first question")
    void blockedIsIdentifiable() {
        record("txn-ok", RiskLevel.LOW, Route.OTP_ONLY, 0.10);
        record("txn-bad", RiskLevel.BLOCKED, Route.REJECT, 0.95);

        var stopped = eventLog.recent(10).stream().filter(RiskEvent::wasStopped).toList();

        assertThat(stopped).hasSize(1);
        assertThat(stopped.get(0).txnId()).isEqualTo("txn-bad");
    }

    @Test
    @DisplayName("recording never throws - an audit trail must not cost a payment")
    void recordingIsSafe() {
        eventLog.record(null);
        assertThat(eventLog.size()).isZero();
    }

    @Test
    @DisplayName("a step-up that was refused is recorded as refused traffic")
    void refusalIsRecorded() {
        eventLog.record(RiskEvent.refused(
                "txn-9", "merchant-001", new BigDecimal("9000.00"), "biometric withheld"));

        var e = eventLog.recent(1).get(0);
        assertThat(e.event()).isEqualTo(RiskEvent.Kind.REFUSED);
        assertThat(e.wasStopped()).isTrue();
        assertThat(e.reason()).contains("biometric");
    }
}
