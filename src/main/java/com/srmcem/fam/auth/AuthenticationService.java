package com.srmcem.fam.auth;

import com.srmcem.fam.config.FamProperties;
import com.srmcem.fam.session.SessionStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Module 1 - OTP generation and verification.
 *
 * <p>SMS/email OTP remains the primary authentication factor for every transaction. Nothing
 * in this project replaces it; the later phases only remove the manual read-and-type step and
 * add a second gate above it.
 *
 * <p>State lives entirely in Redis under {@code ephemeral:otp:{txnId}}, so any instance can
 * serve any request and there is no session affinity. The challenge is one hash holding the
 * code, its challenge id and the attempt counter, which keeps verification to two round trips:
 * one read, then one delete or one increment.
 *
 * <p>This class is stateless and therefore safe to share across request threads. The design
 * draws {@code challengeId} as an attribute of the service; held as a field on a singleton it
 * would be a race condition under concurrent transactions, so it lives per-challenge in Redis
 * and is returned to the caller instead.
 */
@Service
public class AuthenticationService {

    private static final Logger log = LoggerFactory.getLogger(AuthenticationService.class);

    /** Key prefix for OTP challenges. Always ephemeral, always with a TTL. */
    static final String OTP_KEY_PREFIX = SessionStore.EPHEMERAL_PREFIX + "otp:";

    static final String FIELD_CODE = "code";
    static final String FIELD_CHALLENGE_ID = "challengeId";
    static final String FIELD_ATTEMPTS = "attempts";

    /**
     * Cryptographically strong, and seeded once. {@link java.util.Random} is predictable from
     * a handful of outputs and must never be used to mint a credential.
     */
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final SessionStore sessionStore;
    private final int otpLength;
    private final Duration otpTtl;
    private final int maxAttempts;

    public AuthenticationService(SessionStore sessionStore, FamProperties properties) {
        this.sessionStore = sessionStore;
        this.otpLength = properties.otpLength();
        this.otpTtl = Duration.ofSeconds(properties.otpTtlSeconds());
        this.maxAttempts = properties.otpMaxAttempts();
    }

    /**
     * Mints a new OTP for a transaction and stores it with a TTL.
     *
     * <p>Any challenge already outstanding for this transaction is overwritten, so requesting
     * a fresh code invalidates the previous one rather than leaving two valid codes alive.
     *
     * @return the challenge, including the plaintext code for the delivery channel
     */
    public OtpChallenge generateOTP(String txnId) {
        if (txnId == null || txnId.isBlank()) {
            throw new IllegalArgumentException("txnId must not be null or blank");
        }
        String code = randomDigits(otpLength);
        String challengeId = UUID.randomUUID().toString();

        sessionStore.setAll(
                otpKey(txnId),
                Map.of(
                        FIELD_CODE, code,
                        FIELD_CHALLENGE_ID, challengeId,
                        FIELD_ATTEMPTS, "0"),
                otpTtl);

        log.info("OTP challenge {} issued for txn {}, valid {}s", challengeId, txnId, otpTtl.toSeconds());
        return new OtpChallenge(txnId, challengeId, code, otpTtl);
    }

    /**
     * Checks a supplied code against the stored challenge.
     *
     * <p>On success the challenge is deleted immediately, so a correct code works exactly
     * once and a captured code cannot be replayed. On failure the attempt counter is
     * incremented; once it reaches the cap the challenge is deleted too, which means a locked
     * transaction stays locked even if the attacker then guesses correctly.
     */
    public VerificationResult verifyOTP(String txnId, String supplied) {
        if (txnId == null || txnId.isBlank() || supplied == null || supplied.isBlank()) {
            return VerificationResult.expired();
        }
        String key = otpKey(txnId);

        Map<String, String> challenge = sessionStore.getAll(key);
        if (challenge.isEmpty()) {
            // No key: the TTL elapsed, the code was already used, or the txnId is unknown.
            // All three are indistinguishable to the caller by design.
            return VerificationResult.expired();
        }

        String expected = challenge.get(FIELD_CODE);
        int attemptsUsed = parseAttempts(challenge.get(FIELD_ATTEMPTS));

        if (attemptsUsed >= maxAttempts) {
            sessionStore.delete(key);
            return VerificationResult.locked();
        }

        if (constantTimeEquals(expected, supplied)) {
            sessionStore.delete(key);
            log.info("OTP verified for txn {}", txnId);
            return VerificationResult.verified();
        }

        long used = sessionStore.increment(key, FIELD_ATTEMPTS, 1L);
        int remaining = (int) Math.max(0, maxAttempts - used);
        if (remaining == 0) {
            sessionStore.delete(key);
            log.warn("OTP attempt cap reached for txn {}; challenge destroyed", txnId);
            return VerificationResult.locked();
        }
        log.warn("Incorrect OTP for txn {}, {} attempt(s) remaining", txnId, remaining);
        return VerificationResult.invalid(remaining);
    }

    /** Digits per code, as configured. Sent to the client so the input can size itself. */
    public int otpLength() {
        return otpLength;
    }

    /** Lifetime of a challenge, as configured. */
    public Duration otpTtl() {
        return otpTtl;
    }

    /** Wrong guesses allowed before the challenge is destroyed, as configured. */
    public int otpMaxAttempts() {
        return maxAttempts;
    }

    static String otpKey(String txnId) {
        return OTP_KEY_PREFIX + txnId;
    }

    /**
     * Uniformly distributed digits. Each digit is drawn independently, so leading zeros occur
     * exactly as often as any other digit and the full 10^n space is reachable - unlike
     * {@code nextInt(900000) + 100000}, which silently discards a tenth of the keyspace.
     */
    private static String randomDigits(int length) {
        StringBuilder digits = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            digits.append(SECURE_RANDOM.nextInt(10));
        }
        return digits.toString();
    }

    /**
     * Length-independent, content-independent comparison. A naive {@code equals} returns early
     * at the first differing character, and that timing difference leaks the code one digit at
     * a time to an attacker who can measure it.
     */
    private static boolean constantTimeEquals(String expected, String supplied) {
        if (expected == null || supplied == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8));
    }

    private static int parseAttempts(String raw) {
        if (raw == null) {
            return 0;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
