package com.srmcem.fam.session;

import com.srmcem.fam.config.FamProperties;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Module 5 - the single point of access to Redis.
 *
 * <p>Redis is the only datastore in this system (decision D1), and it carries two kinds of
 * data that must never be confused:
 *
 * <ul>
 *   <li>{@code ephemeral:*} - OTPs, WebAuthn challenge nonces, velocity counters, session
 *       state, the capped risk-event list. These <strong>always</strong> expire.
 *   <li>{@code durable:*} - WebAuthn public keys and merchant API keys. These
 *       <strong>never</strong> expire. Redis runs with AOF persistence so they survive a
 *       restart.
 * </ul>
 *
 * <p>The rule is enforced by the API shape rather than by a runtime flag: writing a value
 * with a TTL and writing one without are different methods, and each rejects keys from the
 * wrong namespace. A registered fingerprint quietly acquiring a TTL is the single most
 * expensive bug available in this project - it looks like a WebAuthn failure days later,
 * so it is made unreachable here.
 *
 * <p>Keys outside both namespaces are rejected outright; there is no third category.
 */
@Component
public class SessionStore {

    /** Prefix for keys that must always carry a TTL. */
    public static final String EPHEMERAL_PREFIX = "ephemeral:";

    /** Prefix for keys that must never carry a TTL. */
    public static final String DURABLE_PREFIX = "durable:";

    private final StringRedisTemplate redis;

    /** Default TTL applied by {@link #expire(String)}; {@code ttlSeconds}. */
    private final int ttlSeconds;

    public SessionStore(StringRedisTemplate redis, FamProperties properties) {
        this.redis = redis;
        this.ttlSeconds = properties.sessionTtlSeconds();
    }

    /**
     * Writes an {@code ephemeral:*} key with an explicit lifetime, in one round trip.
     *
     * @throws IllegalArgumentException if the key is not in the ephemeral namespace, or the
     *                                  TTL is null, zero or negative
     */
    public void set(String key, String value, Duration ttl) {
        requireEphemeral(key, "a TTL");
        requirePositive(key, ttl);
        redis.opsForValue().set(key, value, ttl);
    }

    /**
     * Writes a {@code durable:*} key with no expiry. There is deliberately no overload that
     * accepts a TTL for this namespace.
     *
     * @throws IllegalArgumentException if the key is not in the durable namespace
     */
    public void set(String key, String value) {
        requireKnownNamespace(key);
        if (!key.startsWith(DURABLE_PREFIX)) {
            throw new IllegalArgumentException(
                    "key '" + key + "' is ephemeral and must be written with an explicit TTL; "
                            + "use set(key, value, ttl)");
        }
        redis.opsForValue().set(key, value);
    }

    /** Reads any key from either namespace. Empty when the key is absent or has expired. */
    public Optional<String> get(String key) {
        requireKnownNamespace(key);
        return Optional.ofNullable(redis.opsForValue().get(key));
    }

    /**
     * Refreshes an existing {@code ephemeral:*} key with the configured default lifetime
     * ({@code fam.session-ttl-seconds}).
     *
     * @return true if the key existed and the new TTL was applied
     */
    public boolean expire(String key) {
        return expire(key, Duration.ofSeconds(ttlSeconds));
    }

    /**
     * Refreshes an existing {@code ephemeral:*} key with an explicit lifetime.
     *
     * @return true if the key existed and the new TTL was applied
     * @throws IllegalArgumentException if the key is durable, or the TTL is not positive
     */
    public boolean expire(String key, Duration ttl) {
        requireEphemeral(key, "an expiry");
        requirePositive(key, ttl);
        return Boolean.TRUE.equals(redis.expire(key, ttl));
    }

    /** Removes a key from either namespace. @return true if it existed */
    public boolean delete(String key) {
        requireKnownNamespace(key);
        return Boolean.TRUE.equals(redis.delete(key));
    }

    /**
     * Remaining lifetime of a key. Empty for a key that does not exist or has no expiry set,
     * which is what makes the durable-namespace guarantee assertable in a test.
     */
    public Optional<Duration> timeToLive(String key) {
        requireKnownNamespace(key);
        Long seconds = redis.getExpire(key);
        // Redis answers -2 for "no such key" and -1 for "exists, but never expires".
        if (seconds == null || seconds < 0) {
            return Optional.empty();
        }
        return Optional.of(Duration.ofSeconds(seconds));
    }

    /**
     * Writes a whole hash under one {@code ephemeral:*} key with an explicit lifetime.
     *
     * <p>Used where several fields share one lifetime and must be read together - an OTP and
     * its attempt counter, for instance. Keeping them in one key means verification costs one
     * read rather than one per field.
     *
     * @throws IllegalArgumentException if the key is not ephemeral, the TTL is not positive,
     *                                  or the map is empty
     */
    public void setAll(String key, Map<String, String> values, Duration ttl) {
        requireEphemeral(key, "a TTL");
        requirePositive(key, ttl);
        if (values == null || values.isEmpty()) {
            throw new IllegalArgumentException("no fields supplied for key '" + key + "'");
        }
        /*
          One round trip, not two. HSET followed by EXPIRE as separate calls
          costs double on a path that runs on every transaction, and leaves a
          window - however brief - in which the key exists with no expiry at
          all. On the OTP path that window is a code that never dies.
        */
        List<String> args = new ArrayList<>(values.size() * 2 + 1);
        args.add(Long.toString(ttl.toSeconds()));
        values.forEach((field, value) -> {
            args.add(field);
            args.add(value);
        });
        redis.execute(SET_ALL_WITH_TTL, List.of(key), args.toArray());
    }

    /**
     * Write every field then arm the expiry, atomically and in one trip.
     *
     * <p>Typed Long, not Object: an integer reply mapped to Object goes through Lettuce's
     * ValueOutput, which throws "does not support set(long)". The declared result type has
     * to match what the script actually returns.
     */
    private static final RedisScript<Long> SET_ALL_WITH_TTL = new DefaultRedisScript<>("""
            for i = 2, #ARGV, 2 do
              redis.call('HSET', KEYS[1], ARGV[i], ARGV[i + 1])
            end
            redis.call('EXPIRE', KEYS[1], ARGV[1])
            return 1
            """, Long.class);

    /** Reads every field of a hash. Empty when the key is absent or has expired. */
    public Map<String, String> getAll(String key) {
        requireKnownNamespace(key);
        Map<Object, Object> raw = redis.opsForHash().entries(key);
        if (raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>(raw.size());
        raw.forEach((k, v) -> out.put(String.valueOf(k), String.valueOf(v)));
        return Collections.unmodifiableMap(out);
    }

    /**
     * Atomically increments one numeric field of an {@code ephemeral:*} hash and returns the
     * new value. Atomic because two concurrent wrong guesses must both count.
     *
     * @throws IllegalArgumentException if the key is not ephemeral
     */
    public long increment(String key, String field, long delta) {
        requireEphemeral(key, "a TTL");
        return redis.opsForHash().increment(key, field, delta);
    }

    /**
     * Records one event against each of several sliding windows and returns how many events
     * each window now holds.
     *
     * <p>Every window is a sorted set scored by event time. Maintenance is prune, add,
     * re-arm the TTL, then count - four commands per key, which as separate round trips
     * would be twelve for three dimensions and would put the 1,500 RPS target out of reach.
     * The script below does all of it inside Redis, so the whole operation is
     * <strong>one</strong> round trip regardless of how many windows are passed.
     *
     * <p>The TTL is the window itself plus a second: an untouched window is worthless once
     * every entry in it has aged out, so Redis reclaims it rather than leaving the keyspace
     * to grow with every IP that ever appeared.
     *
     * @param keys   the {@code ephemeral:*} window keys, one per dimension
     * @param member identifier for this event; a repeat re-scores rather than double-counts,
     *               so it must be unique per event - the transaction id serves
     * @param window how far back the window reaches
     * @return the count in each window, in the same order as {@code keys}
     */
    public List<Long> recordInWindows(List<String> keys, String member, Duration window) {
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        keys.forEach(key -> requireEphemeral(key, "a TTL"));
        requirePositive(keys.get(0), window);
        if (member == null || member.isBlank()) {
            throw new IllegalArgumentException("a window event needs a unique member");
        }

        long now = System.currentTimeMillis();
        long cutoff = now - window.toMillis();
        long ttlSeconds = window.toSeconds() + 1;

        List<?> raw = redis.execute(
                SLIDING_WINDOW,
                keys,
                Long.toString(now),
                Long.toString(cutoff),
                member,
                Long.toString(ttlSeconds));

        List<Long> counts = new ArrayList<>(keys.size());
        if (raw == null) {
            keys.forEach(k -> counts.add(0L));
            return counts;
        }
        raw.forEach(v -> counts.add(v instanceof Number n ? n.longValue() : 0L));
        return counts;
    }

    /** Current size of a window, without recording anything. */
    public long windowCount(String key, Duration window) {
        requireEphemeral(key, "a TTL");
        requirePositive(key, window);
        long cutoff = System.currentTimeMillis() - window.toMillis();
        Long count = redis.execute((RedisCallback<Long>) connection -> {
            byte[] raw = key.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            connection.zSetCommands().zRemRangeByScore(raw, Double.NEGATIVE_INFINITY, cutoff);
            return connection.zSetCommands().zCard(raw);
        });
        return count == null ? 0L : count;
    }

    /**
     * Prune expired entries, add this one, re-arm the TTL, report the size. Written as a
     * script so the read-modify-write is atomic as well as single-trip: two concurrent
     * requests on the same window must both be counted.
     */
    private static final RedisScript<List> SLIDING_WINDOW = new DefaultRedisScript<>("""
            local counts = {}
            for i, key in ipairs(KEYS) do
              redis.call('ZREMRANGEBYSCORE', key, '-inf', ARGV[2])
              redis.call('ZADD', key, ARGV[1], ARGV[3])
              redis.call('EXPIRE', key, ARGV[4])
              counts[i] = redis.call('ZCARD', key)
            end
            return counts
            """, List.class);

    /**
     * Pushes onto the head of an {@code ephemeral:*} list and trims it to a fixed length.
     *
     * <p>A capped list rather than an unbounded one because a fraud log with no ceiling is
     * a slow memory leak with a respectable name: the busiest day produces the most events,
     * which is exactly when running out of memory hurts most. The newest entries are the
     * ones an analyst wants, so the oldest are the ones that go.
     *
     * <p>Push, trim and re-arm the TTL happen in one round trip. Three separate calls would
     * leave a window in which the list is over length, and - worse - a window in which a
     * newly created list carries no expiry at all.
     *
     * @param maxLength entries to keep, newest first
     * @return the list length after trimming
     */
    public long pushCapped(String key, String value, int maxLength, Duration ttl) {
        requireEphemeral(key, "a TTL");
        requirePositive(key, ttl);
        if (value == null) {
            throw new IllegalArgumentException("cannot push a null entry to " + key);
        }
        if (maxLength < 1) {
            throw new IllegalArgumentException("maxLength must be at least 1");
        }

        List<?> raw = redis.execute(
                PUSH_CAPPED,
                List.of(key),
                value,
                Integer.toString(maxLength - 1),
                Long.toString(ttl.toSeconds()));

        if (raw == null || raw.isEmpty()) {
            return 0L;
        }
        Object first = raw.get(0);
        return first instanceof Number n ? n.longValue() : 0L;
    }

    /** Reads a slice of a list, newest first. {@code end} is inclusive, -1 meaning the end. */
    public List<String> range(String key, long start, long end) {
        requireKnownNamespace(key);
        List<String> values = redis.opsForList().range(key, start, end);
        return values == null ? List.of() : List.copyOf(values);
    }

    /** Current length of a list. */
    public long listSize(String key) {
        requireKnownNamespace(key);
        Long size = redis.opsForList().size(key);
        return size == null ? 0L : size;
    }

    /**
     * Push, cap, re-arm the expiry, report the length - atomically and in one trip.
     */
    private static final RedisScript<List> PUSH_CAPPED = new DefaultRedisScript<>("""
            redis.call('LPUSH', KEYS[1], ARGV[1])
            redis.call('LTRIM', KEYS[1], 0, tonumber(ARGV[2]))
            redis.call('EXPIRE', KEYS[1], ARGV[3])
            return { redis.call('LLEN', KEYS[1]) }
            """, List.class);

    /** The default lifetime this store applies via {@link #expire(String)}. */
    public int ttlSeconds() {
        return ttlSeconds;
    }

    private void requirePositive(String key, Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException(
                    "ephemeral key '" + key + "' requires a positive TTL, got: " + ttl);
        }
    }

    private void requireEphemeral(String key, String what) {
        requireKnownNamespace(key);
        if (!key.startsWith(EPHEMERAL_PREFIX)) {
            throw new IllegalArgumentException(
                    "durable key '" + key + "' must never be given " + what
                            + "; keys under '" + DURABLE_PREFIX + "' do not expire");
        }
    }

    private void requireKnownNamespace(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("key must not be null or blank");
        }
        if (!key.startsWith(EPHEMERAL_PREFIX) && !key.startsWith(DURABLE_PREFIX)) {
            throw new IllegalArgumentException(
                    "key '" + key + "' must start with '" + EPHEMERAL_PREFIX + "' or '"
                            + DURABLE_PREFIX + "'");
        }
    }
}
