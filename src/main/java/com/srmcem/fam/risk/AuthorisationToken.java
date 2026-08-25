package com.srmcem.fam.risk;

import com.srmcem.fam.config.FamProperties;
import com.srmcem.fam.session.TransactionState;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The proof that a transaction was authorised, in a form the processor can check.
 *
 * <p>Issued <strong>only</strong> when {@link TransactionState#isAuthorised()} is true. That
 * single condition covers every requirement the route imposed - the OTP, and the biometric
 * where one was demanded - so there is no path that mints a token for a transaction the gate
 * refused. TC03 fails to produce a token at all rather than producing one the processor is
 * expected to ignore.
 *
 * <p><strong>Short-lived on purpose.</strong> Sixty seconds is ample to reach a processor and
 * far too little for a captured token to be worth anything. A long-lived bearer token would
 * undo the step-up entirely: an attacker who lifted one would hold a reusable authorisation
 * for a payment a human approved once.
 *
 * <p>The token carries the transaction id, the amount and the route that was satisfied, so
 * the processor can confirm it is being shown a token for the payment it is actually
 * processing rather than any authorised payment.
 */
@Component
public class AuthorisationToken {

    private static final Logger log = LoggerFactory.getLogger(AuthorisationToken.class);

    private static final Duration LIFETIME = Duration.ofSeconds(60);
    private static final String ISSUER = "heimdall-fam";

    static final String CLAIM_AMOUNT = "amt";
    static final String CLAIM_ROUTE = "route";
    static final String CLAIM_MERCHANT = "mid";

    private final SecretKey key;

    public AuthorisationToken(FamProperties properties) {
        this.key = deriveKey(properties);
    }

    /**
     * Mints a token for an authorised transaction.
     *
     * @return the compact JWT, or empty when the transaction is not authorised. Callers must
     *         treat empty as a refusal; there is no fallback token.
     */
    public Optional<String> issue(TransactionState state, String merchantId) {
        if (state == null || !state.isAuthorised()) {
            // The one gate. Everything the route demanded is checked inside isAuthorised(),
            // so this cannot drift out of step with the routing rules.
            log.warn("refusing to issue an authorisation token for an unauthorised transaction");
            return Optional.empty();
        }

        Instant now = Instant.now();
        String jwt = Jwts.builder()
                .issuer(ISSUER)
                .subject(state.txnId())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(LIFETIME)))
                .claim(CLAIM_AMOUNT, state.amount().toPlainString())
                .claim(CLAIM_ROUTE, state.route().name())
                .claim(CLAIM_MERCHANT, merchantId)
                .signWith(key, Jwts.SIG.HS256)
                .compact();

        log.info("authorisation token issued for txn {} (valid {}s)",
                state.txnId(), LIFETIME.toSeconds());
        return Optional.of(jwt);
    }

    /**
     * Verifies a token, as the processor would.
     *
     * <p>Present so the checkpoint can prove the token is genuinely verifiable rather than
     * merely well-formed. jjwt rejects an unsigned token and refuses to honour an
     * attacker-chosen algorithm, which is the classic way homemade JWT verification is
     * bypassed.
     */
    public Optional<Verified> verify(String jwt) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(key)
                    .requireIssuer(ISSUER)
                    .build()
                    .parseSignedClaims(jwt)
                    .getPayload();

            return Optional.of(new Verified(
                    claims.getSubject(),
                    new BigDecimal(claims.get(CLAIM_AMOUNT, String.class)),
                    Route.valueOf(claims.get(CLAIM_ROUTE, String.class)),
                    claims.get(CLAIM_MERCHANT, String.class),
                    claims.getExpiration().toInstant()));
        } catch (JwtException | IllegalArgumentException e) {
            // Expired, tampered, unsigned, or signed with the wrong key. All the same answer.
            log.warn("authorisation token rejected: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** How long an issued token remains valid. */
    public Duration lifetime() {
        return LIFETIME;
    }

    /**
     * The signing key.
     *
     * <p>Derived from configuration rather than generated per start, so that two instances
     * behind a load balancer issue tokens the other can verify, and a restart does not
     * invalidate a token already in flight. Hashed to a full 256 bits because HS256 requires
     * a key at least as long as its output, and a short configured string would otherwise be
     * rejected outright.
     *
     * <p>A production deployment would take this from a secret manager. Deriving it from
     * config keeps it out of the source tree, which is the property that matters here.
     */
    private static SecretKey deriveKey(FamProperties properties) {
        String material = properties.brandName() + "|" + properties.staticDomain()
                + "|" + properties.otpFromAddress();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            return new SecretKeySpec(digest, "HmacSHA256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** A token that verified, unpacked. */
    public record Verified(
            String txnId,
            BigDecimal amount,
            Route route,
            String merchantId,
            Instant expiresAt) {
    }
}
