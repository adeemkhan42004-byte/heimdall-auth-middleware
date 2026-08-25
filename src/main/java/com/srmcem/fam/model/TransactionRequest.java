package com.srmcem.fam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The inbound transaction as it arrives from a merchant checkout page.
 *
 * <p>Attributes and the {@code validate()} operation match the submitted class diagram
 * exactly. Nothing is added here: the transaction id is minted server-side by the
 * authentication module, so it is not part of the request contract.
 *
 * <p>No card data ever appears on this type. The PAN is tokenised client-side by the
 * processor SDK and never reaches this server, which is what keeps the middleware out of
 * full PCI-DSS scope.
 *
 * @param merchantId    identifier of the calling merchant, matched against
 *                      {@code durable:apikey:*} at the API boundary
 * @param deviceSignals browser and device fingerprint signals collected client-side
 *                      (canvas hash, WebGL vendor/renderer, font enumeration); consumed by
 *                      the anti-carding shield
 * @param amount        transaction value, compared against {@code fam.step-up-amount}
 * @param timestamp     client-asserted instant the request was created
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TransactionRequest(

        @NotBlank
        String merchantId,

        @NotNull
        Map<String, String> deviceSignals,

        @NotNull @DecimalMin(value = "0.00", inclusive = false)
        BigDecimal amount,

        @NotNull
        Instant timestamp) {

    /** Tolerance for client clock skew when checking that {@code timestamp} is not future-dated. */
    private static final Duration MAX_CLOCK_SKEW = Duration.ofMinutes(2);

    /** Nothing older than this is accepted; a stale request is a replay candidate. */
    private static final Duration MAX_AGE = Duration.ofMinutes(15);

    /**
     * Defensive copy so that a request handed to the shield cannot be mutated underneath it,
     * and so {@code deviceSignals} is never null once the record exists.
     */
    public TransactionRequest {
        deviceSignals = deviceSignals == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(deviceSignals));
    }

    /**
     * Structural validity of the request, independent of Spring's bean validation so that it
     * can be called from the shield and from tests without a validator in scope. Risk
     * scoring is a separate concern and lives in {@code com.srmcem.fam.shield}.
     *
     * @return true when every attribute is present, the amount is positive, and the
     *         timestamp is neither future-dated beyond clock skew nor older than
     *         {@link #MAX_AGE}
     */
    public boolean validate() {
        return validate(Instant.now());
    }

    /** Same check against an injected clock reading, so the time window is testable. */
    public boolean validate(Instant now) {
        if (merchantId == null || merchantId.isBlank()) {
            return false;
        }
        if (amount == null || amount.signum() <= 0) {
            return false;
        }
        if (timestamp == null || now == null) {
            return false;
        }
        if (timestamp.isAfter(now.plus(MAX_CLOCK_SKEW))) {
            return false;
        }
        return !timestamp.isBefore(now.minus(MAX_AGE));
    }
}
