package com.srmcem.fam.risk;

import com.srmcem.fam.shield.ShieldAssessment;
import java.math.BigDecimal;

/**
 * One routing decision, with everything needed to explain it afterwards.
 *
 * <p>Every decision is logged with its component scores. A bare route
 * is unarguable in the wrong way: when a real customer is refused, "REJECT" says nothing,
 * while "REJECT, score 0.93, crossAddress 1.00, everything else near zero" says exactly what
 * happened and whether the thresholds need moving.
 *
 * @param level      how the transaction was classified
 * @param route      what happens to it
 * @param reason     short phrase naming the deciding factor, for the log and for P13
 * @param score      the shield's combined score in [0,1]
 * @param amount     transaction value, which can force step-up independently of score
 * @param assessment the full shield breakdown behind {@code score}
 */
public record RiskDecision(
        RiskLevel level,
        Route route,
        String reason,
        double score,
        BigDecimal amount,
        ShieldAssessment assessment) {

    /** Whether biometric confirmation is required before this payment can complete. */
    public boolean requiresStepUp() {
        return route.requiresStepUp();
    }

    /** Whether the transaction was refused outright. */
    public boolean isBlocked() {
        return route == Route.REJECT;
    }

    /** One line for the decision log, carrying the component scores with it. */
    public String logLine() {
        return "%s -> %s (%s) risk %s".formatted(
                level, route, reason, assessment == null ? "n/a" : assessment.summary());
    }
}
