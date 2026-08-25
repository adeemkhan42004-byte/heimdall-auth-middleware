package com.srmcem.fam.config;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import com.srmcem.fam.auth.DeliveryMode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Every tunable in the system, declared up front and bound from the {@code fam.*} block of
 * {@code application.yml}. Later phases read these values; none of them are hard-coded at
 * their point of use.
 *
 * <p>Binding is strict: a missing or out-of-range value fails application startup rather
 * than silently falling back to a default.
 *
 * @param velocityWindow sliding-window width in seconds for the anti-carding velocity
 *                       counters (module 2, phase P7)
 * @param riskThreshold  score in [0,1] at or above which the decision engine classifies a
 *                       request as ELEVATED rather than LOW (module 3, phase P9)
 * @param stepUpAmount   transaction value at or above which biometric confirmation is
 *                       required regardless of score (module 4, phase P11)
 * @param otpTtlSeconds  lifetime of {@code ephemeral:otp:*} keys in Redis (module 1, P3)
 * @param otpLength      number of digits in a generated OTP (module 1, phase P3)
 * @param otpMaxAttempts number of wrong guesses allowed before an OTP challenge is
 *                       destroyed and the transaction locked (module 1, phase P3)
 * @param brandName      product name shown to customers - email sender, subject
 *                       line and, from P5, the checkout page heading. Cosmetic
 *                       only; nothing keys off it
 * @param staticDomain   public origin this middleware is served from; the
 *                       origin-bound OTP suffix and the WebAuthn RP ID both
 *                       derive from it (phases P4, P5, P10)
 * @param otpFromAddress sender address on OTP emails (module 1, phase P4)
 * @param otpToAddress   demo recipient for OTP emails (module 1, phase P4)
 * @param otpDelivery    whether messages actually leave the building. Set to NONE for load
 *                       runs and bot simulation, which would otherwise exhaust a provider
 *                       quota and end up measuring the mail provider rather than this
 *                       service (module 1, phase P4)
 * @param adminApiKey    credential for the read-only fraud feed at
 *                       /admin/risk-events. Blank leaves the endpoint refusing every
 *                       request, which is the correct default: an admin endpoint left
 *                       open because nobody configured it is worse than a broken one,
 *                       because nobody notices (phase P13)
 * @param scoring        anti-carding thresholds (module 2, phase P8)
 * @param processor      payment processor sandbox settings (phase P12)
 * @param sessionTtlSeconds default lifetime SessionStore applies to an
 *                       {@code ephemeral:*} key when no explicit duration is
 *                       supplied; backs {@code ttlSeconds} (module 5)
 */
@Validated
@ConfigurationProperties(prefix = "fam")
public record FamProperties(

        @Min(1) @Max(3600)
        int velocityWindow,

        @NotNull @DecimalMin("0.0") @DecimalMax("1.0")
        Double riskThreshold,

        @NotNull @DecimalMin(value = "0.0", inclusive = false)
        BigDecimal stepUpAmount,

        @Min(30) @Max(600)
        int otpTtlSeconds,

        @Min(4) @Max(10)
        int otpLength,

        @Min(1) @Max(10)
        int otpMaxAttempts,

        @NotBlank
        String brandName,

        @NotBlank
        String staticDomain,

        @NotBlank @Email
        String otpFromAddress,

        @NotBlank @Email
        String otpToAddress,

        @NotNull
        DeliveryMode otpDelivery,
        int otpDailyBudget,

        String adminApiKey,

        @NotNull @Valid
        Scoring scoring,

        @NotNull @Valid
        Processor processor,

        @Min(1) @Max(86400)
        int sessionTtlSeconds) {

    /**
     * The one payment sandbox this middleware talks to.
     *
     * <p>Stripe was the original choice, but it does not onboard Indian accounts without
     * an invitation, so a test account cannot be created at all - the equivalent Indian
     * sandbox is used instead. The processor is an external system either way and the
     * middleware's behaviour does not depend on which one sits behind this client.
     *
     * @param endpoint  processor API endpoint; {@code processorEndpoint} of the design
     * @param keyId     sandbox key identifier, the username half of HTTP Basic auth
     * @param secretKey sandbox secret. Lives in application-local.yml, never in the
     *                  repository, and a blank or placeholder value leaves the client
     *                  reporting itself unconfigured rather than silently failing
     * @param currency  ISO currency the sandbox is charged in
     */
    public record Processor(
            @NotBlank String endpoint,
            String keyId,
            String secretKey,
            @NotBlank String currency) {
    }

    /**
     * Thresholds the anti-carding shield scores against. Every one is read from config, so
     * a demonstration can be tuned without a rebuild and the numbers are visible rather
     * than buried in the scoring code.
     *
     * @param ipVelocityThreshold     attempts from one address within the velocity window at
     *                                which that signal saturates (TC04)
     * @param deviceVelocityThreshold attempts from one device within the velocity window at
     *                                which that signal saturates
     * @param cardVelocityThreshold   attempts against one card hash at which that signal
     *                                saturates; lower than the others because one card being
     *                                retried is a stronger indication than one busy address
     * @param crossIpThreshold        distinct addresses one fingerprint may appear behind
     *                                before that signal saturates - the TC05 signal
     * @param crossIpWindowSeconds    how far back cross-address correlation reaches. Much
     *                                longer than the velocity window on purpose: low-and-slow
     *                                traffic is invisible over sixty seconds, which is the
     *                                entire point of the attack
     * @param botThreshold            score in [0,1] at or above which flagBot() returns true
     */
    public record Scoring(

            @Min(1) @Max(10000)
            int ipVelocityThreshold,

            @Min(1) @Max(10000)
            int deviceVelocityThreshold,

            @Min(1) @Max(10000)
            int cardVelocityThreshold,

            @Min(2) @Max(10000)
            int crossIpThreshold,

            @Min(1) @Max(86400)
            int crossIpWindowSeconds,

            @DecimalMin("0.0") @DecimalMax("1.0")
            double botThreshold) {
    }
}
