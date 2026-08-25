package com.srmcem.fam.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.srmcem.fam.session.SessionStore;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The auto-fill rate is only worth quoting if the counting is honest, so the
 * arithmetic and the ephemeral-namespace rule are both asserted against real Redis.
 */
@SpringBootTest
@EnabledIf("com.srmcem.fam.RedisAvailable#isReachable")
class AutofillMetricsTest {

    @Autowired
    AutofillMetrics metrics;

    @Autowired
    SessionStore sessionStore;

    @BeforeEach
    void clean() {
        metrics.reset();
    }

    @Test
    @DisplayName("both auto-fill routes count toward the rate, typing counts against it")
    void rateCountsBothAutofillRoutes() {
        metrics.record(EntryMethod.WEBOTP);
        metrics.record(EntryMethod.WEBOTP);
        metrics.record(EntryMethod.AUTOCOMPLETE);
        metrics.record(EntryMethod.TYPED);

        AutofillMetrics.AutofillReport r = metrics.report();

        assertThat(r.webotp()).isEqualTo(2);
        assertThat(r.autocomplete()).isEqualTo(1);
        assertThat(r.typed()).isEqualTo(1);
        assertThat(r.total()).isEqualTo(4);
        assertThat(r.autofillRatePercent()).isEqualTo(75.0);
    }

    @Test
    @DisplayName("an unstated entry method records nothing rather than skewing the figure")
    void nullMethodIsIgnored() {
        metrics.record(null);

        assertThat(metrics.report().total()).isZero();
    }

    @Test
    @DisplayName("no traffic yet reads as zero, not as a divide-by-zero")
    void emptyReportIsZero() {
        AutofillMetrics.AutofillReport r = metrics.report();

        assertThat(r.total()).isZero();
        assertThat(r.autofillRatePercent()).isZero();
    }

    @Test
    @DisplayName("the counter carries a TTL - HINCRBY alone would breach decision D1")
    void counterIsEphemeral() {
        metrics.record(EntryMethod.WEBOTP);

        assertThat(sessionStore.timeToLive(AutofillMetrics.KEY))
                .isPresent()
                .get()
                .satisfies(ttl -> assertThat(ttl).isGreaterThan(Duration.ofDays(6)));
    }
}
