package com.srmcem.fam.risk;

/**
 * How much a transaction is trusted, per the submitted design.
 *
 * <p>Three levels rather than a simple allow/deny, because the middle one is the entire
 * point of the project: a transaction can be doubtful without being fraudulent, and the
 * right answer there is more assurance rather than refusal. Refusing everything doubtful
 * is what drives the cart abandonment the project exists to reduce.
 */
public enum RiskLevel {

    /** Nothing unusual. OTP alone is sufficient. */
    LOW,

    /** Doubtful, not condemned. Proceeds, but with a second factor demanded. */
    ELEVATED,

    /** Past the bot threshold. Refused before it reaches the payment processor. */
    BLOCKED
}
