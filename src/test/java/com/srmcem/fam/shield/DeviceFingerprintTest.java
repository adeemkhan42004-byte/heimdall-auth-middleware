package com.srmcem.fam.shield;

import static org.assertj.core.api.Assertions.assertThat;

import com.srmcem.fam.model.TransactionRequest;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DeviceFingerprintTest {

    private static final String CLIENT_ID =
            "9f2c4b1e77aa30d5c8e6b41f2a90d773c1e5b8a4907f2d3e6c5b4a3928170f6d";

    private static TransactionRequest requestWith(Map<String, String> signals) {
        return new TransactionRequest(
                "merchant-001", signals, new BigDecimal("1999.00"), Instant.now());
    }

    private static Map<String, String> fullSignals() {
        Map<String, String> m = new HashMap<>();
        m.put("fingerprint", CLIENT_ID);
        m.put("canvas", "3f1a9c22b7e40d81");
        m.put("webglVendor", "Google Inc. (NVIDIA)");
        m.put("webglRenderer", "ANGLE (NVIDIA GeForce RTX 3050)");
        m.put("fontCount", "27");
        m.put("platform", "Win32");
        m.put("tz", "Asia/Kolkata");
        m.put("webdriver", "false");
        return m;
    }

    @Test
    @DisplayName("a client-supplied id is used as the correlation handle")
    void usesClientId() {
        DeviceFingerprint f = DeviceFingerprint.from(requestWith(fullSignals()));

        assertThat(f.id()).isEqualTo(CLIENT_ID);
        assertThat(f.present()).isTrue();
        assertThat(f.isAbsent()).isFalse();
        assertThat(f.fontCount()).isEqualTo(27);
        assertThat(f.webglRenderer()).contains("RTX 3050");
        assertThat(f.shortId()).hasSize(16);
    }

    @Test
    @DisplayName("stripping the id does not escape correlation - one is derived")
    void derivesAnIdWhenTheClientOmitsIt() {
        Map<String, String> signals = fullSignals();
        signals.remove("fingerprint");

        DeviceFingerprint f = DeviceFingerprint.from(requestWith(signals));

        assertThat(f.isAbsent()).isFalse();
        assertThat(f.present()).isFalse();          // derived, not claimed
        assertThat(f.id()).hasSize(64);             // SHA-256 hex
    }

    @Test
    @DisplayName("the derived id is stable for the same signals and differs for others")
    void derivedIdIsStableAndDiscriminating() {
        Map<String, String> a = fullSignals();
        a.remove("fingerprint");
        Map<String, String> b = new HashMap<>(a);
        b.put("webglRenderer", "ANGLE (Intel UHD Graphics 620)");

        String first = DeviceFingerprint.from(requestWith(a)).id();
        String again = DeviceFingerprint.from(requestWith(a)).id();
        String other = DeviceFingerprint.from(requestWith(b)).id();

        assertThat(first).isEqualTo(again);
        assertThat(first).isNotEqualTo(other);
    }

    @Test
    @DisplayName("a too-short id is not trusted as a handle")
    void rejectsAShortId() {
        Map<String, String> signals = fullSignals();
        signals.put("fingerprint", "abc123");

        DeviceFingerprint f = DeviceFingerprint.from(requestWith(signals));

        assertThat(f.present()).isFalse();
        assertThat(f.id()).isNotEqualTo("abc123");
    }

    @Test
    @DisplayName("no signals at all is absent, not a crash")
    void handlesEmptySignals() {
        DeviceFingerprint f = DeviceFingerprint.from(requestWith(Map.of()));

        assertThat(f.isAbsent()).isTrue();
        assertThat(f.id()).isEqualTo(DeviceFingerprint.ABSENT);
        assertThat(f.fontCount()).isZero();
        assertThat(f.webdriverFlag()).isFalse();
    }

    @Test
    void handlesANullRequest() {
        assertThat(DeviceFingerprint.from(null).isAbsent()).isTrue();
    }

    @Test
    @DisplayName("a headless browser announcing itself is carried through to scoring")
    void capturesTheWebdriverFlag() {
        Map<String, String> signals = fullSignals();
        signals.put("webdriver", "true");

        assertThat(DeviceFingerprint.from(requestWith(signals)).webdriverFlag()).isTrue();
    }

    @Test
    @DisplayName("a malformed font count degrades to zero rather than throwing")
    void toleratesRubbishFontCount() {
        Map<String, String> signals = fullSignals();
        signals.put("fontCount", "not-a-number");

        assertThat(DeviceFingerprint.from(requestWith(signals)).fontCount()).isZero();
    }

    @Test
    @DisplayName("two devices with the same id compare equal, for counter keying")
    void equalityIsByIdAlone() {
        Map<String, String> a = fullSignals();
        Map<String, String> b = fullSignals();
        b.put("tz", "Europe/London");   // different signal, same claimed id

        assertThat(DeviceFingerprint.from(requestWith(a)))
                .isEqualTo(DeviceFingerprint.from(requestWith(b)));
    }
}
