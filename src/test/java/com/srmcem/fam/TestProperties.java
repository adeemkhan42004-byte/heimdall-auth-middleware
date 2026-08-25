package com.srmcem.fam;

import com.srmcem.fam.auth.DeliveryMode;
import com.srmcem.fam.config.FamProperties;
import java.math.BigDecimal;

/**
 * Ready-made {@link FamProperties} for unit tests.
 *
 * <p>The record has grown a field per phase, and every test that constructed it positionally
 * had to be edited each time - churn that says nothing about the behaviour under test. Tests
 * take the defaults here and override only what they actually care about.
 */
public final class TestProperties {

    private TestProperties() {}

    /** Mirrors application.yml, so a test that overrides nothing behaves like the real app. */
    public static FamProperties defaults() {
        return new FamProperties(
                60,                              // velocityWindow
                0.65d,                           // riskThreshold
                new BigDecimal("5000.00"),       // stepUpAmount
                120,                             // otpTtlSeconds
                6,                               // otpLength
                3,                               // otpMaxAttempts
                "Heimdall",                      // brandName
                "example.ngrok-free.dev",        // staticDomain
                "no-reply@test.local",           // otpFromAddress
                "to@test.local",                 // otpToAddress
                DeliveryMode.EMAIL,              // otpDelivery
                0,                               // otpDailyBudget - no ceiling in tests
                "test-admin-key-0123456789",     // adminApiKey
                scoring(),
                processor(),
                900);                            // sessionTtlSeconds
    }

    public static FamProperties.Processor processor() {
        return new FamProperties.Processor(
                "https://api.razorpay.com/v1/orders", "", "", "INR");
    }

    public static FamProperties.Scoring scoring() {
        return new FamProperties.Scoring(
                20,      // ipVelocityThreshold
                15,      // deviceVelocityThreshold
                5,       // cardVelocityThreshold
                5,       // crossIpThreshold
                900,     // crossIpWindowSeconds
                0.80d);  // botThreshold
    }

    /** Defaults with a different static domain - the only field two tests need to vary. */
    public static FamProperties withDomain(String staticDomain) {
        FamProperties d = defaults();
        return new FamProperties(
                d.velocityWindow(), d.riskThreshold(), d.stepUpAmount(), d.otpTtlSeconds(),
                d.otpLength(), d.otpMaxAttempts(), d.brandName(), staticDomain,
                d.otpFromAddress(), d.otpToAddress(), d.otpDelivery(), d.otpDailyBudget(),
                d.adminApiKey(),
                d.scoring(), d.processor(), d.sessionTtlSeconds());
    }

    /** Defaults with the daily send ceiling set, for tests that exercise the budget. */
    public static FamProperties withDailyBudget(int budget) {
        FamProperties d = defaults();
        return new FamProperties(
                d.velocityWindow(), d.riskThreshold(), d.stepUpAmount(), d.otpTtlSeconds(),
                d.otpLength(), d.otpMaxAttempts(), d.brandName(), d.staticDomain(),
                d.otpFromAddress(), d.otpToAddress(), d.otpDelivery(), budget,
                d.adminApiKey(), d.scoring(), d.processor(), d.sessionTtlSeconds());
    }

    /** Defaults with different scoring thresholds. */
    public static FamProperties withScoring(FamProperties.Scoring scoring) {
        FamProperties d = defaults();
        return new FamProperties(
                d.velocityWindow(), d.riskThreshold(), d.stepUpAmount(), d.otpTtlSeconds(),
                d.otpLength(), d.otpMaxAttempts(), d.brandName(), d.staticDomain(),
                d.otpFromAddress(), d.otpToAddress(), d.otpDelivery(), d.otpDailyBudget(),
                d.adminApiKey(),
                scoring, d.processor(), d.sessionTtlSeconds());
    }
}
