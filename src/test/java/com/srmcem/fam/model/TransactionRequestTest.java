package com.srmcem.fam.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TransactionRequestTest {

    private static final Instant NOW = Instant.parse("2026-08-24T12:00:00Z");

    private static TransactionRequest request(BigDecimal amount, Instant timestamp) {
        return new TransactionRequest("merchant-001", Map.of("fp", "abc123"), amount, timestamp);
    }

    @Test
    void acceptsAWellFormedRequest() {
        assertThat(request(new BigDecimal("1999.00"), NOW).validate(NOW)).isTrue();
    }

    @Test
    void rejectsBlankMerchantId() {
        TransactionRequest r =
                new TransactionRequest("  ", Map.of(), new BigDecimal("10.00"), NOW);
        assertThat(r.validate(NOW)).isFalse();
    }

    @Test
    void rejectsNonPositiveAmount() {
        assertThat(request(BigDecimal.ZERO, NOW).validate(NOW)).isFalse();
        assertThat(request(new BigDecimal("-1.00"), NOW).validate(NOW)).isFalse();
    }

    @Test
    void rejectsMissingAmountOrTimestamp() {
        assertThat(request(null, NOW).validate(NOW)).isFalse();
        assertThat(request(new BigDecimal("10.00"), null).validate(NOW)).isFalse();
    }

    @Test
    void toleratesSmallClockSkewButRejectsFarFutureTimestamps() {
        assertThat(request(new BigDecimal("10.00"), NOW.plusSeconds(60)).validate(NOW)).isTrue();
        assertThat(request(new BigDecimal("10.00"), NOW.plusSeconds(600)).validate(NOW)).isFalse();
    }

    @Test
    void rejectsStaleTimestamps() {
        assertThat(request(new BigDecimal("10.00"), NOW.minusSeconds(600)).validate(NOW)).isTrue();
        assertThat(request(new BigDecimal("10.00"), NOW.minusSeconds(3600)).validate(NOW)).isFalse();
    }

    @Test
    void nullDeviceSignalsBecomeAnEmptyMap() {
        TransactionRequest r =
                new TransactionRequest("merchant-001", null, new BigDecimal("10.00"), NOW);
        assertThat(r.deviceSignals()).isEmpty();
        assertThat(r.validate(NOW)).isTrue();
    }

    @Test
    void deviceSignalsAreDefensivelyCopiedAndUnmodifiable() {
        Map<String, String> signals = new HashMap<>();
        signals.put("fp", "abc123");

        TransactionRequest r =
                new TransactionRequest("merchant-001", signals, new BigDecimal("10.00"), NOW);
        signals.put("fp", "tampered");

        assertThat(r.deviceSignals()).containsExactly(Map.entry("fp", "abc123"));
        assertThatThrownBy(() -> r.deviceSignals().put("fp", "tampered"))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
