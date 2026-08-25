package com.srmcem.fam.risk;

import static org.assertj.core.api.Assertions.assertThat;

import com.srmcem.fam.TestProperties;
import com.srmcem.fam.shield.ShieldAssessment;
import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The P9 checkpoint: a truth table of (score, amount) driven through the engine.
 *
 * <p>Against the configured defaults - risk threshold 0.65, block threshold 0.80, step-up
 * amount 5000.
 */
class RiskDecisionEngineTest {

    private final RiskDecisionEngine engine =
            new RiskDecisionEngine(TestProperties.defaults());

    private static ShieldAssessment scored(double score) {
        return new ShieldAssessment(score, score >= 0.80, 0, 0, 0, 0, Map.of("test", score));
    }

    private RiskDecision decide(double score, String amount) {
        return engine.decide(scored(score), new BigDecimal(amount));
    }

    /* ------------------------------------------------------- the truth table */

    @ParameterizedTest(name = "score {0}, amount {1} -> {2} / {3}")
    @CsvSource({
        // ---- low risk, ordinary value: the frictionless path, and the common case ----
        "0.00,     100.00, LOW,      OTP_ONLY",
        "0.20,    1999.00, LOW,      OTP_ONLY",
        "0.64,    4999.99, LOW,      OTP_ONLY",

        // ---- low risk, high value: step-up on VALUE alone, score irrelevant ----
        "0.00,    5000.00, LOW,      OTP_WITH_STEP_UP",
        "0.10,   50000.00, LOW,      OTP_WITH_STEP_UP",
        "0.64,    9999.00, LOW,      OTP_WITH_STEP_UP",

        // ---- elevated risk: step-up regardless of how small the amount is ----
        "0.65,       1.00, ELEVATED, OTP_WITH_STEP_UP",
        "0.70,     100.00, ELEVATED, OTP_WITH_STEP_UP",
        "0.79,    4999.99, ELEVATED, OTP_WITH_STEP_UP",
        "0.79,   80000.00, ELEVATED, OTP_WITH_STEP_UP",

        // ---- blocked: refused whatever the value ----
        "0.80,       1.00, BLOCKED,  REJECT",
        "0.93,    1999.00, BLOCKED,  REJECT",
        "1.00,  100000.00, BLOCKED,  REJECT"
    })
    @DisplayName("truth table: (score, amount) decides level and route")
    void truthTable(double score, String amount, RiskLevel expectedLevel, Route expectedRoute) {
        RiskDecision d = decide(score, amount);

        assertThat(d.level()).isEqualTo(expectedLevel);
        assertThat(d.route()).isEqualTo(expectedRoute);
    }

    /* ------------------------------------------------------------ boundaries */

    @Test
    @DisplayName("thresholds are inclusive - a score AT the threshold takes the stricter side")
    void boundariesAreInclusive() {
        assertThat(engine.classify(0.6499999)).isEqualTo(RiskLevel.LOW);
        assertThat(engine.classify(0.65)).isEqualTo(RiskLevel.ELEVATED);
        assertThat(engine.classify(0.7999999)).isEqualTo(RiskLevel.ELEVATED);
        assertThat(engine.classify(0.80)).isEqualTo(RiskLevel.BLOCKED);
    }

    @Test
    @DisplayName("the step-up amount is inclusive too")
    void stepUpAmountIsInclusive() {
        assertThat(decide(0.0, "4999.99").route()).isEqualTo(Route.OTP_ONLY);
        assertThat(decide(0.0, "5000.00").route()).isEqualTo(Route.OTP_WITH_STEP_UP);
    }

    /* ------------------------------------------------------- the awkward cases */

    @Test
    @DisplayName("a missing amount is zero, never unlimited - it cannot skip the value gate")
    void missingAmountDoesNotSkipTheGate() {
        RiskDecision d = engine.decide(scored(0.1), null);

        assertThat(d.amount()).isEqualTo(BigDecimal.ZERO);
        assertThat(d.route()).isEqualTo(Route.OTP_ONLY);
    }

    @Test
    @DisplayName("an unscored transaction is not incriminated by the absence of a score")
    void missingAssessmentIsNotSuspicious() {
        RiskDecision d = engine.decide(null, new BigDecimal("100.00"));

        assertThat(d.level()).isEqualTo(RiskLevel.LOW);
        assertThat(d.route()).isEqualTo(Route.OTP_ONLY);
        assertThat(d.score()).isZero();
    }

    @Test
    @DisplayName("an unscored HIGH-VALUE transaction still takes step-up")
    void missingAssessmentStillHonoursValue() {
        RiskDecision d = engine.decide(null, new BigDecimal("9000.00"));

        assertThat(d.route()).isEqualTo(Route.OTP_WITH_STEP_UP);
    }

    @ParameterizedTest
    @ValueSource(doubles = {-1.0, -0.001})
    @DisplayName("a nonsensical negative score is treated as harmless, not as an error")
    void negativeScoresAreLow(double score) {
        assertThat(engine.classify(score)).isEqualTo(RiskLevel.LOW);
    }

    /* -------------------------------------------------------- explainability */

    @Test
    @DisplayName("every decision names the factor that decided it")
    void decisionsCarryAReason() {
        assertThat(decide(0.90, "100.00").reason()).contains("block threshold");
        assertThat(decide(0.70, "100.00").reason()).contains("elevated risk");
        assertThat(decide(0.10, "9000.00").reason()).contains("value");
        assertThat(decide(0.10, "100.00").reason()).contains("low risk");
    }

    @Test
    @DisplayName("elevated AND high value is reported as both, not as one of them")
    void bothReasonsAreReported() {
        assertThat(decide(0.70, "9000.00").reason())
                .contains("elevated risk")
                .contains("high value");
    }

    @Test
    @DisplayName("the log line carries the component scores")
    void logLineCarriesComponents() {
        RiskDecision d = decide(0.93, "1999.00");

        assertThat(d.logLine())
                .contains("BLOCKED")
                .contains("REJECT")
                .contains("0.93");
    }

    /* ------------------------------------------------------------- shorthand */

    @Test
    @DisplayName("helper predicates agree with the route")
    void helpersAgreeWithRoute() {
        assertThat(decide(0.93, "100.00").isBlocked()).isTrue();
        assertThat(decide(0.93, "100.00").requiresStepUp()).isFalse();

        assertThat(decide(0.70, "100.00").requiresStepUp()).isTrue();
        assertThat(decide(0.70, "100.00").isBlocked()).isFalse();

        assertThat(decide(0.10, "100.00").requiresStepUp()).isFalse();
        assertThat(decide(0.10, "100.00").isBlocked()).isFalse();
    }

    @Test
    @DisplayName("routeDecision(score, amount) matches the full decide() path")
    void routeDecisionShorthandAgrees() {
        assertThat(engine.routeDecision(0.10, new BigDecimal("100.00")))
                .isEqualTo(Route.OTP_ONLY);
        assertThat(engine.routeDecision(0.10, new BigDecimal("9000.00")))
                .isEqualTo(Route.OTP_WITH_STEP_UP);
        assertThat(engine.routeDecision(0.70, new BigDecimal("100.00")))
                .isEqualTo(Route.OTP_WITH_STEP_UP);
        assertThat(engine.routeDecision(0.93, new BigDecimal("100.00")))
                .isEqualTo(Route.REJECT);
    }

    @Test
    @DisplayName("thresholds come from config, not from the code")
    void thresholdsAreConfigured() {
        assertThat(engine.riskThreshold()).isEqualTo(0.65);
        assertThat(engine.blockThreshold()).isEqualTo(0.80);
        assertThat(engine.stepUpAmount()).isEqualByComparingTo("5000.00");
    }
}
