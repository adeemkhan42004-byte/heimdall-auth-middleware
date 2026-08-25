package com.srmcem.fam.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/** Confirms every tunable named in P1 is declared and binds to the expected value. */
@SpringBootTest
class FamPropertiesTest {

    @Autowired
    FamProperties properties;

    @Test
    void everyTunableIsBound() {
        assertThat(properties.velocityWindow()).isEqualTo(60);
        assertThat(properties.riskThreshold()).isEqualTo(0.65d);
        assertThat(properties.stepUpAmount()).isEqualByComparingTo(new BigDecimal("5000.00"));
        assertThat(properties.otpTtlSeconds()).isEqualTo(120);
        assertThat(properties.otpLength()).isEqualTo(6);
    }
}
