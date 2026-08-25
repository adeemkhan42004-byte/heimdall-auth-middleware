package com.srmcem.fam.risk;

import com.srmcem.fam.shield.ShieldAssessment;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/**
 * One decision, recorded for the fraud analyst.
 *
 * <p>Per the 0-level DFD, fraud reports flow outward to the analyst rather than living in
 * this system. This is that outflow, and decision D2 settles its shape: a read-only JSON
 * endpoint over a capped Redis list, not a dashboard.
 *
 * <p>Carries the component scores, not only the verdict. "BLOCKED, 0.93" tells an analyst
 * nothing they can act on; "BLOCKED, 0.93, crossAddress 1.00 and everything else near zero"
 * tells them a single device is working through a list of addresses, and whether the
 * threshold is set where they want it.
 *
 * <p><strong>Nothing card-shaped appears here.</strong> No PAN exists anywhere in this
 * system to record. The card hash, when one is present, is a hash of the processor's token.
 *
 * @param at         when the decision was taken
 * @param event      ROUTED for a routing decision, REFUSED for a step-up that was not given
 * @param txnId      the transaction
 * @param merchantId who was being paid
 * @param level      LOW, ELEVATED or BLOCKED
 * @param route      what was decided
 * @param reason     the deciding factor, in words
 * @param score      combined risk in [0,1]
 * @param amount     transaction value
 * @param ip         source address. Retained because correlating addresses is the analyst's
 *                   job, and is precisely why this endpoint is key-protected
 * @param device     short fingerprint id, or "unknown"
 * @param signals    each normalised component score, by name
 */
public record RiskEvent(
        Instant at,
        Kind event,
        String txnId,
        String merchantId,
        RiskLevel level,
        Route route,
        String reason,
        double score,
        BigDecimal amount,
        String ip,
        String device,
        Map<String, Double> signals) {

    public enum Kind {
        /** The decision engine chose a route at the start of a transaction. */
        ROUTED,
        /** A step-up was demanded and not satisfied, so the payment did not complete. */
        REFUSED
    }

    public static RiskEvent routed(
            String txnId, String merchantId, RiskDecision decision, String ip, String device) {
        ShieldAssessment a = decision.assessment();
        return new RiskEvent(
                Instant.now(), Kind.ROUTED, txnId, merchantId,
                decision.level(), decision.route(), decision.reason(),
                decision.score(), decision.amount(),
                ip == null ? "unknown" : ip,
                device == null ? "unknown" : device,
                a == null ? Map.of() : a.components());
    }

    public static RiskEvent refused(
            String txnId, String merchantId, BigDecimal amount, String reason) {
        return new RiskEvent(
                Instant.now(), Kind.REFUSED, txnId, merchantId,
                RiskLevel.ELEVATED, Route.REJECT, reason,
                0.0, amount, "unknown", "unknown", Map.of());
    }

    /** Whether this event represents traffic that was stopped. */
    public boolean wasStopped() {
        return route == Route.REJECT;
    }
}
