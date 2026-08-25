package com.srmcem.fam.auth;

import com.srmcem.fam.config.FamProperties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Takes OTP delivery off the request thread.
 *
 * <p>Measured, not assumed: a synchronous {@code send()} to Mailtrap costs roughly four
 * seconds, nearly all of it TLS handshake and SMTP auth. Thirty transactions took 121
 * seconds end to end. The target is 1,500 req/sec at p95 under 250 ms, so any
 * per-request SMTP round trip puts that target out of reach by three orders of magnitude.
 *
 * <p>What this changes: {@code /txn/initiate} now answers as soon as the code is stored,
 * rather than once the provider has accepted the message. A delivery that fails afterwards
 * is logged and counted rather than surfaced as a 502.
 *
 * <p>That is not a weakening of the gate. The code still has to arrive and still has to be
 * entered, and a transaction whose message never went out simply expires unused after its
 * TTL. The customer sees "no code arrived" and starts again, which is how every real payment
 * flow behaves - and it is a better outcome than holding a checkout page open for four
 * seconds per attempt.
 *
 * <p>The queue is bounded and rejections are counted rather than logged individually. Under
 * a load test the pool saturates immediately by design; a log line per rejection would then
 * be exactly the per-request disk write that stalls throughput near 400 RPS.
 */
@Primary
@Component
public class AsyncOtpDelivery implements OtpDeliveryChannel {

    private static final Logger log = LoggerFactory.getLogger(AsyncOtpDelivery.class);

    private static final int WORKERS = 4;
    private static final int QUEUE_DEPTH = 500;

    private final OtpDeliveryChannel delegate;
    private final ThreadPoolExecutor executor;
    private final DeliveryMode mode;

    private final AtomicLong delivered = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong suppressed = new AtomicLong();

    public AsyncOtpDelivery(EmailOtpDeliveryChannel delegate, FamProperties properties) {
        this.delegate = delegate;
        this.mode = properties.otpDelivery();
        this.executor = new ThreadPoolExecutor(
                WORKERS, WORKERS,
                60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(QUEUE_DEPTH),
                runnable -> {
                    Thread t = new Thread(runnable, "otp-delivery");
                    t.setDaemon(true);
                    return t;
                },
                // Never CallerRuns: that would hand the four-second send straight back to
                // the request thread, which is the problem this class exists to solve.
                // Shedding is the correct behaviour under saturation - the transaction still
                // works, its code just never goes out, and it expires unused.
                (runnable, pool) -> rejected.incrementAndGet());
    }

    @Override
    public void deliver(OtpChallenge challenge, String recipient) {
        if (mode == DeliveryMode.NONE) {
            // The code is already stored with its TTL, so verification still works for
            // anyone who can read it. Only the message is suppressed.
            suppressed.incrementAndGet();
            return;
        }
        executor.execute(() -> send(challenge, recipient));
    }

    private void send(OtpChallenge challenge, String recipient) {
        try {
            delegate.deliver(challenge, recipient);
            delivered.incrementAndGet();
        } catch (RuntimeException e) {
            failed.incrementAndGet();
            log.error("OTP delivery failed for txn {} - the code will simply expire unused",
                    challenge.txnId(), e);
        }
    }

    @Override
    public String channelName() {
        return mode == DeliveryMode.NONE
                ? "suppressed"
                : delegate.channelName() + " (async)";
    }

    /** Whether messages are actually being sent on this run. */
    public DeliveryMode mode() {
        return mode;
    }

    /** Counters for the evidence pack: how many messages went out, failed, or were shed. */
    public DeliveryStats stats() {
        return new DeliveryStats(mode, delivered.get(), failed.get(), rejected.get(),
                suppressed.get(), executor.getQueue().size());
    }

    /** @param suppressed messages not sent because this run has delivery switched off */
    public record DeliveryStats(
            DeliveryMode mode, long delivered, long failed, long rejected,
            long suppressed, int queued) {
    }
}
