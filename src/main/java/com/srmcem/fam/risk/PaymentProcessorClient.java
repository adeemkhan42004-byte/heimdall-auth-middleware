package com.srmcem.fam.risk;

import com.srmcem.fam.config.FamProperties;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * The outward edge: hands an authorised transaction to the payment processor.
 *
 * <p>The processor is an external system and is not built here (ch. 1.2) - only the client
 * is. Stripe was the original choice; it does not onboard Indian accounts without an
 * invitation, so the equivalent Indian sandbox is used. Nothing above this class knows or
 * cares which, because the middleware's behaviour does not depend on it.
 *
 * <p><strong>No card number reaches this server, ever.</strong> There is no PAN field
 * anywhere in this codebase, so the request built below has nothing card-shaped to carry even
 * if a caller tried to supply one - it sends an amount and a reference. Card details are
 * collected by the processor's own hosted checkout, which is what keeps this middleware
 * outside full PCI-DSS scope.
 *
 * <p>Nothing is sent without an authorisation token. The JWT proves every check the route
 * demanded was satisfied, and it is minted only from an authorised transaction - so a refused
 * step-up cannot reach the processor at all.
 */
@Component
public class PaymentProcessorClient {

    private static final Logger log = LoggerFactory.getLogger(PaymentProcessorClient.class);

    private final URI processorEndpoint;
    private final String keyId;
    private final String secretKey;
    private final String currency;
    private final RestClient restClient;

    public PaymentProcessorClient(FamProperties properties, RestClient.Builder builder) {
        FamProperties.Processor config = properties.processor();
        this.processorEndpoint = URI.create(config.endpoint());
        this.keyId = config.keyId();
        this.secretKey = config.secretKey();
        this.currency = config.currency();
        this.restClient = builder.build();
    }

    /** Whether a usable sandbox credential has been configured for this run. */
    public boolean isConfigured() {
        return present(keyId) && present(secretKey);
    }

    public URI processorEndpoint() {
        return processorEndpoint;
    }

    /**
     * Sends an authorised payment. The {@code send()} of the design.
     *
     * @param authorisationToken the JWT from {@link AuthorisationToken}; a blank value is a
     *                           programming error and is refused rather than sent
     */
    public ProcessorResponse send(String txnId, BigDecimal amount, String authorisationToken) {
        if (authorisationToken == null || authorisationToken.isBlank()) {
            // Belt and braces. The caller should never reach here without a token, and if it
            // does, the answer is no rather than an unauthorised charge.
            log.error("refusing to send txn {} with no authorisation token", txnId);
            return ProcessorResponse.declined(txnId, "not_authorised");
        }
        if (!isConfigured()) {
            log.error("no processor credential configured; txn {} not sent", txnId);
            return ProcessorResponse.unavailable(txnId, "processor_not_configured");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", minorUnits(amount));
        body.put("currency", currency);
        // The processor's own reference for this payment. Capped because the sandbox
        // rejects a long receipt, and a truncated id is still unique enough to reconcile.
        body.put("receipt", shortReceipt(txnId));
        body.put("notes", Map.of("txn_id", txnId));

        try {
            Map<?, ?> response = restClient.post()
                    .uri(processorEndpoint)
                    .header("Authorization", basicAuth())
                    // Carried as its own header so the processor could verify this
                    // middleware approved the payment, independently of its API credential.
                    .header("X-Heimdall-Authorisation", authorisationToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(Map.class);

            return receiveResponse(txnId, response);

        } catch (RuntimeException e) {
            // A processor that cannot be reached is not an approval. Declining on error is
            // the only safe reading: an unreachable processor has charged nobody.
            log.error("processor call failed for txn {}: {}", txnId, e.toString());
            return ProcessorResponse.unavailable(txnId, "processor_unreachable");
        }
    }

    /**
     * Interprets the processor's answer. The {@code receiveResponse()} of the design.
     *
     * <p>Only an explicit success status is treated as an approval. Anything unrecognised is
     * a decline, because a status this code does not understand is not evidence that money
     * moved.
     */
    ProcessorResponse receiveResponse(String txnId, Map<?, ?> body) {
        if (body == null) {
            return ProcessorResponse.declined(txnId, "empty_response");
        }
        if (body.get("error") != null) {
            log.warn("txn {} rejected by processor: {}", txnId, body.get("error"));
            return ProcessorResponse.declined(txnId, "processor_error");
        }

        String status = String.valueOf(body.get("status"));
        String reference = body.get("id") == null ? null : String.valueOf(body.get("id"));

        // "created" means the sandbox accepted the authorised transaction and opened a
        // payment against it; "paid" means it also settled. Both are the processor saying
        // yes to what this middleware authorised.
        if ("created".equals(status) || "paid".equals(status) || "captured".equals(status)) {
            log.info("txn {} ACCEPTED by processor (ref {}, status {})",
                    txnId, reference, status);
            return new ProcessorResponse(txnId, Outcome.APPROVED, status, reference);
        }

        log.warn("txn {} DECLINED by processor: {}", txnId, status);
        return new ProcessorResponse(txnId, Outcome.DECLINED, status, reference);
    }

    private String basicAuth() {
        String raw = keyId + ":" + secretKey;
        return "Basic " + Base64.getEncoder()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** Processor receipts are length-limited; the first segment of a UUID is ample. */
    static String shortReceipt(String txnId) {
        String cleaned = txnId == null ? "unknown" : txnId.replace("-", "");
        return "rcpt_" + (cleaned.length() <= 30 ? cleaned : cleaned.substring(0, 30));
    }

    /**
     * Processors work in the currency's smallest unit - paise for INR - so a rupee amount
     * has to be scaled. Rounding is HALF_UP at two places rather than truncating, because
     * silently charging a customer less than the merchant expected is still a defect.
     */
    static long minorUnits(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_UP).movePointRight(2).longValueExact();
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank() && !value.startsWith("PASTE_");
    }

    public enum Outcome {
        /** The processor accepted the payment. */
        APPROVED,
        /** The processor refused it. */
        DECLINED,
        /** The processor could not be asked. Never an approval. */
        UNAVAILABLE
    }

    /**
     * @param processorStatus the processor's own status string, kept for the decision log
     * @param reference       the processor's identifier for this payment, for reconciliation
     */
    public record ProcessorResponse(
            String txnId, Outcome outcome, String processorStatus, String reference) {

        static ProcessorResponse declined(String txnId, String reason) {
            return new ProcessorResponse(txnId, Outcome.DECLINED, reason, null);
        }

        static ProcessorResponse unavailable(String txnId, String reason) {
            return new ProcessorResponse(txnId, Outcome.UNAVAILABLE, reason, null);
        }

        public boolean isApproved() {
            return outcome == Outcome.APPROVED;
        }
    }
}
