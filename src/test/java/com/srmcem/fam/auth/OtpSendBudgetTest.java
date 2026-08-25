package com.srmcem.fam.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.srmcem.fam.session.SessionStore;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

/**
 * The ceiling on OTP sends.
 *
 * <p>Worth testing properly because it exists to stop a specific accident that has now
 * happened twice: something drives thousands of transactions against an instance that is
 * really delivering, and a month's allowance is gone before anyone notices. A limit that has
 * never been shown to refuse anything is just a counter.
 */
@SpringBootTest
@TestPropertySource(properties = {
        "fam.otp-delivery=NONE",
        "fam.otp-daily-budget=5"
})
@EnabledIf("com.srmcem.fam.RedisAvailable#isReachable")
class OtpSendBudgetTest {

    @Autowired
    OtpSendBudget budget;

    @Autowired
    SessionStore sessionStore;

    @BeforeEach
    @AfterEach
    void reset() {
        sessionStore.delete(OtpSendBudget.keyForToday());
    }

    @Test
    @DisplayName("sends within the budget are allowed")
    void allowsUpToTheLimit() {
        for (int i = 1; i <= 5; i++) {
            assertThat(budget.tryClaim())
                    .as("send %d of 5 is within budget", i)
                    .isTrue();
        }
        assertThat(budget.usedToday()).isEqualTo(5);
    }

    @Test
    @DisplayName("the send past the budget is REFUSED, and so is everything after it")
    void refusesBeyondTheLimit() {
        for (int i = 0; i < 5; i++) {
            budget.tryClaim();
        }

        assertThat(budget.tryClaim())
                .as("the 6th send must be refused - this is the whole point")
                .isFalse();
        assertThat(budget.tryClaim()).isFalse();
        assertThat(budget.tryClaim())
                .as("a refusal must not reset or decay; the day is spent")
                .isFalse();
    }

    @Test
    @DisplayName("the counter is ephemeral and expires on its own")
    void counterExpires() {
        budget.tryClaim();

        String key = OtpSendBudget.keyForToday();
        assertThat(key).startsWith(SessionStore.EPHEMERAL_PREFIX);
        assertThat(sessionStore.getAll(key)).containsKey(OtpSendBudget.FIELD_SENT);
        assertThat(sessionStore.timeToLive(key))
                .as("without a TTL this would be a durable key in the ephemeral namespace")
                .isPresent().get()
                .satisfies(ttl -> {
                    assertThat(ttl).isGreaterThan(Duration.ZERO);
                    assertThat(ttl).isLessThanOrEqualTo(Duration.ofDays(1));
                });
    }

    @Test
    @DisplayName("counting is atomic, so concurrent deliveries cannot overshoot")
    void concurrentClaimsDoNotOvershoot() throws Exception {
        // The delivery pool has four workers, so this race is not hypothetical.
        int threads = 8;
        var allowed = new java.util.concurrent.atomic.AtomicInteger();
        var start = new java.util.concurrent.CountDownLatch(1);
        var done = new java.util.concurrent.CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            new Thread(() -> {
                try {
                    start.await();
                    if (budget.tryClaim()) {
                        allowed.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        done.await();

        assertThat(allowed.get())
                .as("8 racing senders against a budget of 5 must yield exactly 5")
                .isEqualTo(5);
    }
}
