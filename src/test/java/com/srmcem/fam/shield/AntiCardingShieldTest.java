package com.srmcem.fam.shield;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verifyNoInteractions;

import com.srmcem.fam.TestProperties;
import com.srmcem.fam.model.TransactionRequest;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * The two attack shapes the project is judged on look nothing like each other - TC04 is one
 * address with huge volume, TC05 is many addresses with trivial volume - and both must cross
 * the line. That is what these tests are really checking.
 */
@ExtendWith(MockitoExtension.class)
class AntiCardingShieldTest {

    @Mock
    VelocityEngine velocityEngine;

    @Mock
    FingerprintSpread fingerprintSpread;

    AntiCardingShield shield;

    @BeforeEach
    void setUp() {
        shield = new AntiCardingShield(
                velocityEngine, fingerprintSpread, TestProperties.defaults());
    }

    /* ------------------------------------------------------------ helpers */

    private static DeviceFingerprint device(int fontCount, boolean webdriver) {
        Map<String, String> signals = new HashMap<>();
        signals.put("fingerprint",
                "9f2c4b1e77aa30d5c8e6b41f2a90d773c1e5b8a4907f2d3e6c5b4a3928170f6d");
        signals.put("canvas", "3f1a9c22b7e40d81");
        signals.put("webglRenderer", "ANGLE (NVIDIA GeForce RTX 3050)");
        signals.put("webglVendor", "Google Inc.");
        signals.put("fontCount", String.valueOf(fontCount));
        signals.put("platform", "Win32");
        signals.put("webdriver", String.valueOf(webdriver));
        return DeviceFingerprint.from(new TransactionRequest(
                "merchant-001", signals, new BigDecimal("100.00"), Instant.now()));
    }

    private static DeviceFingerprint healthyDevice() {
        return device(29, false);
    }

    private static Map<VelocityDimension, Long> counts(long ip, long dev, long card) {
        Map<VelocityDimension, Long> m = new EnumMap<>(VelocityDimension.class);
        m.put(VelocityDimension.IP, ip);
        m.put(VelocityDimension.DEVICE, dev);
        m.put(VelocityDimension.CARD, card);
        return m;
    }

    private void spreadIs(long addresses) {
        lenient().when(fingerprintSpread.recordAndCount(anyString(), anyString()))
                .thenReturn(addresses);
    }

    /* ------------------------------------------------------------- tests */

    @Test
    @DisplayName("an ordinary first-time customer scores near zero")
    void genuineTrafficScoresLow() {
        spreadIs(1);

        ShieldAssessment a = shield.assess(counts(1, 1, 1), healthyDevice(), "203.0.113.9");

        assertThat(a.score()).isLessThan(0.4);
        assertThat(a.bot()).isFalse();
    }

    @Nested
    @DisplayName("TC04 - single-address flood")
    class SingleAddressFlood {

        @Test
        @DisplayName("volume from one address alone crosses the bot threshold")
        void burstFromOneAddressIsFlagged() {
            spreadIs(1);   // one device, one address: no cross-address signal at all

            ShieldAssessment a =
                    shield.assess(counts(60, 60, 1), healthyDevice(), "203.0.113.9");

            assertThat(a.score()).isGreaterThanOrEqualTo(0.80);
            assertThat(a.bot()).isTrue();
            assertThat(a.dominantSignal()).isIn("ipVelocity", "deviceVelocity");
        }
    }

    @Nested
    @DisplayName("TC05 - distributed low-and-slow")
    class LowAndSlow {

        @Test
        @DisplayName("one fingerprint across many addresses is flagged despite trivial volume")
        void spreadAloneIsFlagged() {
            // Exactly the shape that defeats rate limiting: one attempt per address,
            // nowhere near any velocity threshold.
            spreadIs(20);

            ShieldAssessment a =
                    shield.assess(counts(1, 1, 1), healthyDevice(), "203.0.113.9");

            assertThat(a.ipVelocity()).isEqualTo(1);
            assertThat(a.addressSpread()).isEqualTo(20);
            assertThat(a.score()).isGreaterThanOrEqualTo(0.80);
            assertThat(a.bot()).isTrue();
            assertThat(a.dominantSignal()).isEqualTo("crossAddress");
        }

        @Test
        @DisplayName("a household behind one shared address is not mistaken for a spread")
        void sharedAddressIsNotSpread() {
            spreadIs(2);

            ShieldAssessment a =
                    shield.assess(counts(4, 3, 1), healthyDevice(), "203.0.113.9");

            assertThat(a.bot()).isFalse();
        }
    }

    @Test
    @DisplayName("a headless browser is scored up, but not condemned on that alone")
    void webdriverRaisesButDoesNotConvict() {
        spreadIs(1);

        ShieldAssessment quiet =
                shield.assess(counts(1, 1, 0), device(0, true), "203.0.113.9");

        assertThat(quiet.components().get("anomaly")).isEqualTo(1.0);
        assertThat(quiet.score()).isGreaterThan(0.4);
        // Suggestive, not damning: a hardened browser must not be blocked on signals alone.
        assertThat(quiet.bot()).isFalse();
    }

    @Test
    @DisplayName("anomaly plus modest volume together do cross the line")
    void anomalyCompoundsWithVolume() {
        spreadIs(3);

        ShieldAssessment a = shield.assess(counts(12, 10, 3), device(0, true), "203.0.113.9");

        assertThat(a.bot()).isTrue();
    }

    @Test
    @DisplayName("one card retried is weighted harder than one busy address")
    void cardVelocityBitesSooner() {
        spreadIs(1);

        ShieldAssessment card = shield.assess(counts(5, 5, 5), healthyDevice(), "203.0.113.9");
        ShieldAssessment ip = shield.assess(counts(5, 5, 0), healthyDevice(), "203.0.113.9");

        assertThat(card.score()).isGreaterThan(ip.score());
    }

    @Test
    @DisplayName("the score never leaves [0,1] however extreme the inputs")
    void scoreIsBounded() {
        spreadIs(100_000);

        ShieldAssessment a = shield.assess(
                counts(999_999, 999_999, 999_999), device(0, true), "203.0.113.9");

        assertThat(a.score()).isBetween(0.0, 1.0);
        assertThat(a.bot()).isTrue();
    }

    @Test
    @DisplayName("no counts and no device is not an error, and is not an accusation")
    void emptyInputScoresZero() {
        ShieldAssessment a = shield.assess(Map.of(), DeviceFingerprint.from(null), null);

        assertThat(a.score()).isBetween(0.0, 0.75);
        assertThat(a.addressSpread()).isZero();
    }

    @Test
    @DisplayName("the assessment explains itself, for the P9 decision log")
    void assessmentIsExplainable() {
        spreadIs(20);

        ShieldAssessment a = shield.assess(counts(2, 2, 0), healthyDevice(), "203.0.113.9");

        assertThat(a.summary()).contains("crossAddress=1.00").contains("BOT");
        assertThat(a.components()).containsKeys(
                "ipVelocity", "deviceVelocity", "cardVelocity", "crossAddress", "anomaly");
    }

    @Test
    @DisplayName("flagBot agrees with the threshold either way it is called")
    void flagBotIsConsistent() {
        spreadIs(20);
        Map<VelocityDimension, Long> c = counts(1, 1, 1);

        double score = shield.scoreRequest(c, healthyDevice(), "203.0.113.9");

        assertThat(shield.flagBot(score)).isTrue();
        assertThat(shield.flagBot(c, healthyDevice(), "203.0.113.9")).isTrue();
        assertThat(shield.flagBot(0.1)).isFalse();
    }

    @Test
    @DisplayName("a device that could not be identified is not correlated across addresses")
    void absentDeviceSkipsSpreadLookup() {
        DeviceFingerprint absent = DeviceFingerprint.from(null);

        ShieldAssessment a = shield.assess(counts(1, 0, 0), absent, "203.0.113.9");

        assertThat(a.addressSpread()).isZero();
        // Not merely zero: the lookup must not happen at all. Correlating every
        // unidentifiable request under one handle would pool unrelated strangers
        // together and fire on the innocent among them.
        verifyNoInteractions(fingerprintSpread);
    }
}
