package com.srmcem.fam.auth;

import com.srmcem.fam.session.SessionStore;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * A hard ceiling on how many OTP messages may be sent in a day.
 *
 * <p>The mail provider on this project is a free sandbox with a small monthly allowance, and
 * that allowance has now been spent twice by accident: once by checkpoint scripts, once by a
 * stray load run that reached an instance still configured to deliver. Both times the
 * protection in place was an intention - a flag somebody was supposed to pass, a comment
 * saying the flag was passed. An intention is not a limit.
 *
 * <p>This is the limit. Delivery increments a counter before sending and refuses once the
 * budget is gone, so the worst a runaway caller can cost is one day's budget rather than the
 * whole month. It sits below every switch: no configuration of {@code fam.otp-delivery}, no
 * argument to a script and no forgotten profile can send past it.
 *
 * <p>The counter is ephemeral and keyed by date, so it resets on its own and no cleanup is
 * needed. Its TTL runs to the end of the day rather than a fixed 24 hours - a rolling window
 * would let a burst at 23:00 and another at 01:00 both pass while the calendar day, which is
 * what the provider actually meters, saw them together.
 */
@Component
public class OtpSendBudget {

    private static final Logger log = LoggerFactory.getLogger(OtpSendBudget.class);

    private static final String PREFIX = SessionStore.EPHEMERAL_PREFIX + "otp:budget:";

    /** Single field of the day's hash. HINCRBY is atomic, which is what makes this safe. */
    static final String FIELD_SENT = "sent";

    /** Counted in the provider's own timezone, which is the one being metered. */
    private static final ZoneId ZONE = ZoneId.systemDefault();

    private final SessionStore sessionStore;
    private final int dailyLimit;

    public OtpSendBudget(SessionStore sessionStore, com.srmcem.fam.config.FamProperties properties) {
        this.sessionStore = sessionStore;
        this.dailyLimit = properties.otpDailyBudget();
    }

    /**
     * Claims one send against today's budget.
     *
     * <p>Increments first and checks afterwards. Checking first would let several concurrent
     * deliveries all read the same value below the limit and all proceed - the delivery pool
     * has four workers, so that race is not hypothetical.
     *
     * @return true if this send is within budget and may proceed
     */
    public boolean tryClaim() {
        if (dailyLimit <= 0) {
            return true;                       // 0 or less disables the ceiling entirely
        }

        String key = keyForToday();
        long used = sessionStore.increment(key, FIELD_SENT, 1L);

        if (used == 1L) {
            // First send of the day: give the counter an expiry, or it would be a durable
            // key living in the ephemeral namespace and never reset.
            sessionStore.expire(key, untilEndOfDay());
        }

        if (used > dailyLimit) {
            log.error("OTP SEND REFUSED: today's budget of {} messages is spent ({} attempted). "
                    + "Nothing further will be sent today. Raise fam.otp-daily-budget only if "
                    + "the allowance can afford it.", dailyLimit, used);
            return false;
        }

        if (used == dailyLimit) {
            log.warn("OTP budget reached: {} of {} used today. This was the last one.",
                    used, dailyLimit);
        } else if (used >= dailyLimit * 0.8) {
            log.warn("OTP budget running low: {} of {} used today.", used, dailyLimit);
        }
        return true;
    }

    /** How many sends have been claimed today. For the checkpoint scripts and the log. */
    public long usedToday() {
        String value = sessionStore.getAll(keyForToday()).get(FIELD_SENT);
        return value == null ? 0L : Long.parseLong(value);
    }

    public int dailyLimit() {
        return dailyLimit;
    }

    static String keyForToday() {
        return PREFIX + LocalDate.now(ZONE);
    }

    private static Duration untilEndOfDay() {
        ZonedDateTime now = ZonedDateTime.now(ZONE);
        ZonedDateTime midnight = now.toLocalDate().plusDays(1).atStartOfDay(ZONE);
        Duration left = Duration.between(now, midnight);
        // Never zero or negative, which Redis would reject.
        return left.isNegative() || left.isZero() ? Duration.ofMinutes(1) : left;
    }
}
