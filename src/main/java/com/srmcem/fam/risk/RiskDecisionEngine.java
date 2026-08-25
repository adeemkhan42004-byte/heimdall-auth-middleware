package com.srmcem.fam.risk;

import com.srmcem.fam.config.FamProperties;
import com.srmcem.fam.shield.ShieldAssessment;
import java.math.BigDecimal;
import org.springframework.stereotype.Component;

/**
 * Module 3 - the risk decision engine.
 *
 * <p>Takes the shield's score and the transaction value and answers two questions: how much
 * this transaction is trusted, and what should happen to it. Everything upstream observes;
 * this is the first component that decides.
 *
 * <p>The three-level classification is what makes the project's central claim work. A binary
 * allow/deny forces a choice between waving through anything not provably fraudulent and
 * refusing anything doubtful - and refusing the doubtful is exactly what drives the cart
 * abandonment the project exists to reduce. ELEVATED is the answer to that: proceed, but ask
 * for more assurance.
 *
 * <p><strong>Value forces step-up independently of score.</strong> A perfectly ordinary
 * high-value transaction is LOW risk and still takes the step-up route. Risk and value are
 * separate reasons to want a second factor, and either is sufficient.
 *
 * <p>Thresholds are {@code fam.risk-threshold}, {@code fam.step-up-amount} and
 * {@code fam.scoring.bot-threshold} - all config, none compiled in.
 */
@Component
public class RiskDecisionEngine {

    /** {@code riskThreshold}: at or above this, a transaction is ELEVATED. */
    private final double riskThreshold;

    /** At or above this score the transaction is refused outright. */
    private final double blockThreshold;

    /** At or above this value, biometric confirmation is required whatever the score. */
    private final BigDecimal stepUpAmount;

    public RiskDecisionEngine(FamProperties properties) {
        this.riskThreshold = properties.riskThreshold();
        this.blockThreshold = properties.scoring().botThreshold();
        this.stepUpAmount = properties.stepUpAmount();
    }

    /**
     * Classifies a scored transaction. The {@code classify():RiskLevel} of the design.
     *
     * <p>Boundaries are inclusive: a score exactly at a threshold takes the stricter side.
     * A threshold that is not reached at its own value is a threshold nobody can reason
     * about.
     */
    public RiskLevel classify(double score) {
        if (score >= blockThreshold) {
            return RiskLevel.BLOCKED;
        }
        if (score >= riskThreshold) {
            return RiskLevel.ELEVATED;
        }
        return RiskLevel.LOW;
    }

    /**
     * Decides what happens to a transaction. The {@code routeDecision():Route} of the design.
     *
     * @param assessment the shield's verdict; a null assessment is treated as unscored and
     *                   therefore not incriminating
     * @param amount     transaction value; null is treated as zero rather than as unlimited,
     *                   so a missing amount can never quietly skip the value gate
     */
    public RiskDecision decide(ShieldAssessment assessment, BigDecimal amount) {
        double score = assessment == null ? 0.0 : assessment.score();
        BigDecimal value = amount == null ? BigDecimal.ZERO : amount;

        RiskLevel level = classify(score);

        if (level == RiskLevel.BLOCKED) {
            return new RiskDecision(
                    level, Route.REJECT, "score at or above block threshold",
                    score, value, assessment);
        }

        boolean highValue = value.compareTo(stepUpAmount) >= 0;

        if (level == RiskLevel.ELEVATED && highValue) {
            return new RiskDecision(
                    level, Route.OTP_WITH_STEP_UP, "elevated risk and high value",
                    score, value, assessment);
        }
        if (level == RiskLevel.ELEVATED) {
            return new RiskDecision(
                    level, Route.OTP_WITH_STEP_UP, "elevated risk",
                    score, value, assessment);
        }
        if (highValue) {
            // Low risk, but the value alone justifies asking for more assurance.
            return new RiskDecision(
                    level, Route.OTP_WITH_STEP_UP, "value at or above step-up threshold",
                    score, value, assessment);
        }

        return new RiskDecision(
                level, Route.OTP_ONLY, "low risk and ordinary value", score, value, assessment);
    }

    /** Convenience for callers holding a bare score. */
    public Route routeDecision(double score, BigDecimal amount) {
        return decide(new ShieldAssessment(score, false, 0, 0, 0, 0, null), amount).route();
    }

    public double riskThreshold() {
        return riskThreshold;
    }

    public double blockThreshold() {
        return blockThreshold;
    }

    public BigDecimal stepUpAmount() {
        return stepUpAmount;
    }
}
