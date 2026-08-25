package com.srmcem.fam.shield;

import static org.assertj.core.api.Assertions.assertThat;

import com.srmcem.fam.session.SessionStore;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

/**
 * The P7 checkpoint against real Redis: a burst is counted, and older entries age out of the
 * window on their own.
 *
 * <p>The window is shortened to 3 seconds so ageing-out is observable without a minute-long
 * test. Everything else runs as configured.
 */
@SpringBootTest
@TestPropertySource(properties = "fam.velocity-window=3")
@EnabledIf("com.srmcem.fam.RedisAvailable#isReachable")
class VelocityEngineTest {

    @Autowired
    VelocityEngine engine;

    @Autowired
    SessionStore sessionStore;

    private final String ip = "203.0.113." + (int) (Math.random() * 250);
    private final String device = "dev-" + UUID.randomUUID().toString().substring(0, 8);
    private final String card = "card-" + UUID.randomUUID().toString().substring(0, 8);

    @AfterEach
    void clean() {
        sessionStore.delete(VelocityDimension.IP.keyFor(ip));
        sessionStore.delete(VelocityDimension.DEVICE.keyFor(device));
        sessionStore.delete(VelocityDimension.CARD.keyFor(card));
    }

    private Map<VelocityDimension, String> allThree() {
        Map<VelocityDimension, String> m = new EnumMap<>(VelocityDimension.class);
        m.put(VelocityDimension.IP, ip);
        m.put(VelocityDimension.DEVICE, device);
        m.put(VelocityDimension.CARD, card);
        return m;
    }

    @Test
    @DisplayName("a burst of 30 is counted across all three dimensions")
    void countsABurst() {
        for (int i = 0; i < 30; i++) {
            engine.record(allThree(), "txn-" + i);
        }

        assertThat(engine.count(VelocityDimension.IP, ip)).isEqualTo(30);
        assertThat(engine.count(VelocityDimension.DEVICE, device)).isEqualTo(30);
        assertThat(engine.count(VelocityDimension.CARD, card)).isEqualTo(30);
    }

    @Test
    @DisplayName("the count returned matches the count read back")
    void returnedCountsAreLive() {
        Map<VelocityDimension, Long> first = engine.record(allThree(), "txn-a");
        assertThat(first.get(VelocityDimension.IP)).isEqualTo(1);

        Map<VelocityDimension, Long> second = engine.record(allThree(), "txn-b");
        assertThat(second.get(VelocityDimension.IP)).isEqualTo(2);
        assertThat(engine.count(VelocityDimension.IP, ip)).isEqualTo(2);
    }

    @Test
    @DisplayName("entries age out once they fall behind the window")
    void oldEntriesAgeOut() throws InterruptedException {
        for (int i = 0; i < 5; i++) {
            engine.record(allThree(), "old-" + i);
        }
        assertThat(engine.count(VelocityDimension.IP, ip)).isEqualTo(5);

        // Past the 3s window: every entry above is now history.
        Thread.sleep(3_400);

        Map<VelocityDimension, Long> now = engine.record(allThree(), "fresh");
        assertThat(now.get(VelocityDimension.IP))
                .as("the five old entries must have aged out, leaving only this one")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a sliding window is not a fixed bucket - it never resets wholesale")
    void windowSlidesRatherThanResets() throws InterruptedException {
        engine.record(allThree(), "early-1");
        engine.record(allThree(), "early-2");
        Thread.sleep(2_000);
        engine.record(allThree(), "late-1");

        // Two seconds in: everything is still inside a 3s window.
        assertThat(engine.count(VelocityDimension.IP, ip)).isEqualTo(3);

        Thread.sleep(1_600);

        // The early pair has aged out; the late one has not.
        assertThat(engine.count(VelocityDimension.IP, ip)).isEqualTo(1);
    }

    @Test
    @DisplayName("a repeated event id re-scores rather than double-counting")
    void repeatedEventIdDoesNotDoubleCount() {
        engine.record(allThree(), "same-txn");
        engine.record(allThree(), "same-txn");
        engine.record(allThree(), "same-txn");

        assertThat(engine.count(VelocityDimension.IP, ip)).isEqualTo(1);
    }

    @Test
    @DisplayName("a dimension with no subject is skipped, not bucketed under a placeholder")
    void absentSubjectsAreSkipped() {
        Map<VelocityDimension, String> onlyIp = new EnumMap<>(VelocityDimension.class);
        onlyIp.put(VelocityDimension.IP, ip);
        onlyIp.put(VelocityDimension.DEVICE, "   ");

        Map<VelocityDimension, Long> counts = engine.record(onlyIp, "txn-1");

        assertThat(counts).containsOnlyKeys(VelocityDimension.IP);
        assertThat(engine.count(VelocityDimension.DEVICE, device)).isZero();
    }

    @Test
    @DisplayName("dimensions are counted separately - one device, many addresses")
    void dimensionsAreIndependent() {
        // The TC05 shape: one device seen behind five different addresses.
        for (int i = 0; i < 5; i++) {
            Map<VelocityDimension, String> m = new EnumMap<>(VelocityDimension.class);
            m.put(VelocityDimension.IP, "198.51.100." + i);
            m.put(VelocityDimension.DEVICE, device);
            engine.record(m, "txn-" + i);
        }

        // No single address looks remarkable...
        for (int i = 0; i < 5; i++) {
            assertThat(engine.count(VelocityDimension.IP, "198.51.100." + i)).isEqualTo(1);
        }
        // ...but the device does.
        assertThat(engine.count(VelocityDimension.DEVICE, device)).isEqualTo(5);

        for (int i = 0; i < 5; i++) {
            sessionStore.delete(VelocityDimension.IP.keyFor("198.51.100." + i));
        }
    }

    @Test
    @DisplayName("window keys carry a TTL, so the keyspace does not grow without bound")
    void windowKeysExpire() {
        engine.record(allThree(), "txn-1");

        assertThat(sessionStore.timeToLive(VelocityDimension.IP.keyFor(ip)))
                .isPresent()
                .get()
                .satisfies(ttl -> assertThat(ttl).isBetween(
                        Duration.ofSeconds(1), Duration.ofSeconds(5)));
    }
}
