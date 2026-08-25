package com.srmcem.fam.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The P2 checkpoint, against a real Redis on localhost:6379.
 *
 * <p>Skipped rather than failed when Redis is unreachable, so that {@code mvn test} stays
 * green on a machine without it. The checkpoint is only satisfied when these tests actually
 * run - a skipped test proves nothing.
 *
 * <p>The second half of the checkpoint, that a {@code durable:*} key survives a restart of
 * the Redis container, is asserted here as "carries no expiry"; the restart itself is the
 * manual step run against the container.
 */
@SpringBootTest
@EnabledIf("com.srmcem.fam.RedisAvailable#isReachable")
class SessionStoreIntegrationTest {

    private static final String EPHEMERAL_KEY = "ephemeral:test:p2-expiry";
    private static final String DURABLE_KEY = "durable:test:p2-survival";

    @Autowired
    SessionStore store;

    @AfterEach
    void cleanUp() {
        store.delete(EPHEMERAL_KEY);
        store.delete(DURABLE_KEY);
    }

    @Test
    @DisplayName("an ephemeral key is readable, then gone once its TTL elapses")
    void ephemeralKeyExpires() throws InterruptedException {
        store.set(EPHEMERAL_KEY, "483920", Duration.ofSeconds(2));

        assertThat(store.get(EPHEMERAL_KEY)).contains("483920");
        assertThat(store.timeToLive(EPHEMERAL_KEY))
                .isPresent()
                .get()
                .satisfies(ttl -> assertThat(ttl).isLessThanOrEqualTo(Duration.ofSeconds(2)));

        Thread.sleep(2_500);

        assertThat(store.get(EPHEMERAL_KEY)).isEmpty();
    }

    @Test
    @DisplayName("a durable key carries no expiry, so AOF can carry it across a restart")
    void durableKeyNeverExpires() {
        store.set(DURABLE_KEY, "BASE64-PUBLIC-KEY");

        assertThat(store.get(DURABLE_KEY)).contains("BASE64-PUBLIC-KEY");
        assertThat(store.timeToLive(DURABLE_KEY)).isEmpty();
    }

    @Test
    @DisplayName("expire() refreshes an ephemeral key with the configured default")
    void expireAppliesTheConfiguredDefault() {
        store.set(EPHEMERAL_KEY, "v", Duration.ofSeconds(2));

        assertThat(store.expire(EPHEMERAL_KEY)).isTrue();
        assertThat(store.timeToLive(EPHEMERAL_KEY))
                .isPresent()
                .get()
                .satisfies(ttl -> assertThat(ttl).isGreaterThan(Duration.ofSeconds(60)));
    }
}
