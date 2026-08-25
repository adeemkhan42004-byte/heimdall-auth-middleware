package com.srmcem.fam.risk;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.srmcem.fam.shield.ShieldAssessment;
import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The fraud feed's front door.
 *
 * <p>An endpoint carrying source addresses and device identifiers is worth testing for what
 * it refuses rather than for what it returns, so most of this is about the ways in should
 * not work.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "fam.otp-delivery=NONE",
        "fam.admin-api-key=test-analyst-key-abcdef123456"
})
@EnabledIf("com.srmcem.fam.RedisAvailable#isReachable")
class AdminControllerTest {

    private static final String KEY = "test-analyst-key-abcdef123456";

    @Autowired
    MockMvc mvc;

    @Autowired
    RiskEventLog eventLog;

    @Autowired
    AdminApiKeys apiKeys;

    @BeforeEach
    void seedAndClear() {
        // The seeder runs on ApplicationReadyEvent, which a sliced context may not fire.
        apiKeys.seed();
        eventLog.clear();
        eventLog.record(RiskEvent.routed("txn-blocked", "merchant-001",
                new RiskDecision(RiskLevel.BLOCKED, Route.REJECT, "test", 0.95,
                        new BigDecimal("500.00"),
                        new ShieldAssessment(0.95, true, 2, 40, 0, 20,
                                Map.of("crossAddress", 1.0, "ipVelocity", 0.05))),
                "203.0.113.9", "dev-bad"));
        eventLog.record(RiskEvent.routed("txn-fine", "merchant-001",
                new RiskDecision(RiskLevel.LOW, Route.OTP_ONLY, "test", 0.10,
                        new BigDecimal("1999.00"),
                        new ShieldAssessment(0.10, false, 1, 1, 0, 1, Map.of())),
                "192.0.2.4", "dev-ok"));
    }

    /* ------------------------------------------------------- refusals */

    @Test
    @DisplayName("no key is refused")
    void noKeyIsRefused() throws Exception {
        mvc.perform(get("/admin/risk-events")).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("a wrong key is refused")
    void wrongKeyIsRefused() throws Exception {
        mvc.perform(get("/admin/risk-events").header("X-API-Key", "not-the-key-at-all-really"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("a prefix of the real key is refused - no partial credit")
    void prefixOfTheKeyIsRefused() throws Exception {
        mvc.perform(get("/admin/risk-events").header("X-API-Key", KEY.substring(0, KEY.length() - 1)))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/admin/risk-events").header("X-API-Key", KEY + "x"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("clearing the feed needs the key too")
    void clearingIsProtected() throws Exception {
        mvc.perform(delete("/admin/risk-events")).andExpect(status().isUnauthorized());
    }

    /* --------------------------------------------------------- the feed */

    @Test
    @DisplayName("the real key returns the feed, newest first, with its signals")
    void realKeyReturnsTheFeed() throws Exception {
        mvc.perform(get("/admin/risk-events").header("X-API-Key", KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.returned").value(2))
                .andExpect(jsonPath("$.stopped").value(1))
                .andExpect(jsonPath("$.capacity").value(RiskEventLog.CAPACITY))
                .andExpect(jsonPath("$.events[0].txnId").value("txn-fine"))
                .andExpect(jsonPath("$.events[1].txnId").value("txn-blocked"))
                .andExpect(jsonPath("$.events[1].signals.crossAddress").value(1.0));
    }

    @Test
    @DisplayName("blockedOnly narrows to traffic that was stopped")
    void blockedOnlyFilters() throws Exception {
        mvc.perform(get("/admin/risk-events").param("blockedOnly", "true").header("X-API-Key", KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.returned").value(1))
                .andExpect(jsonPath("$.events[0].txnId").value("txn-blocked"))
                .andExpect(jsonPath("$.events[0].route").value("REJECT"));
    }

    @Test
    @DisplayName("clearing empties the feed")
    void clearEmptiesTheFeed() throws Exception {
        mvc.perform(delete("/admin/risk-events").header("X-API-Key", KEY))
                .andExpect(status().isNoContent());

        mvc.perform(get("/admin/risk-events").header("X-API-Key", KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.returned").value(0));
    }
}
