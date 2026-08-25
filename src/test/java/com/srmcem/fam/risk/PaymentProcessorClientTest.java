package com.srmcem.fam.risk;

import static org.assertj.core.api.Assertions.assertThat;

import com.srmcem.fam.TestProperties;
import com.srmcem.fam.config.FamProperties;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/**
 * How the client reads a processor's answer, and what it refuses to send.
 *
 * <p>The sandbox call itself is the P12 checkpoint and needs a live credential; what is
 * asserted here is every way the answer can be "no", because treating an unrecognised
 * response as an approval would mean reporting a payment that never happened.
 */
class PaymentProcessorClientTest {

    private PaymentProcessorClient clientWith(String keyId, String secretKey) {
        FamProperties d = TestProperties.defaults();
        FamProperties props = new FamProperties(
                d.velocityWindow(), d.riskThreshold(), d.stepUpAmount(), d.otpTtlSeconds(),
                d.otpLength(), d.otpMaxAttempts(), d.brandName(), d.staticDomain(),
                d.otpFromAddress(), d.otpToAddress(), d.otpDelivery(), d.otpDailyBudget(),
                d.adminApiKey(),
                d.scoring(),
                new FamProperties.Processor(
                        "https://api.razorpay.com/v1/orders", keyId, secretKey, "INR"),
                d.sessionTtlSeconds());
        return new PaymentProcessorClient(props, RestClient.builder());
    }

    private static Map<String, Object> response(String status, String id) {
        Map<String, Object> m = new HashMap<>();
        m.put("status", status);
        m.put("id", id);
        return m;
    }

    /* -------------------------------------------------- reading the answer */

    @Test
    @DisplayName("only an explicit success counts as an approval")
    void succeededIsApproved() {
        var r = clientWith("rzp_test_x", "secret").receiveResponse("txn-1", response("created", "order_1"));

        assertThat(r.isApproved()).isTrue();
        assertThat(r.outcome()).isEqualTo(PaymentProcessorClient.Outcome.APPROVED);
        assertThat(r.reference()).isEqualTo("order_1");
    }

    @Test
    @DisplayName("an unrecognised status is a decline, never an approval")
    void unknownStatusIsDeclined() {
        var client = clientWith("rzp_test_x", "secret");

        assertThat(client.receiveResponse("t", response("attempted", "order_2")).isApproved())
                .isFalse();
        assertThat(client.receiveResponse("t", response("failed", "order_3")).isApproved())
                .isFalse();
        assertThat(client.receiveResponse("t", response("something_new", null)).isApproved())
                .as("a status this code does not understand is not evidence money moved")
                .isFalse();
    }

    @Test
    @DisplayName("an error body is a decline even if a status is also present")
    void errorBodyIsDeclined() {
        Map<String, Object> body = response("created", "order_4");
        body.put("error", Map.of("code", "BAD_REQUEST_ERROR"));

        assertThat(clientWith("rzp_test_x", "secret").receiveResponse("t", body).isApproved())
                .isFalse();
    }

    @Test
    void emptyResponseIsDeclined() {
        assertThat(clientWith("rzp_test_x", "secret").receiveResponse("t", null).isApproved()).isFalse();
    }

    /* ------------------------------------------------- what is never sent */

    @Test
    @DisplayName("nothing is sent without an authorisation token")
    void refusesWithoutToken() {
        var client = clientWith("rzp_test_x", "secret");

        assertThat(client.send("txn-1", new BigDecimal("100"), null)
                .outcome()).isEqualTo(PaymentProcessorClient.Outcome.DECLINED);
        assertThat(client.send("txn-1", new BigDecimal("100"), "  ")
                .outcome()).isEqualTo(PaymentProcessorClient.Outcome.DECLINED);
    }

    @Test
    @DisplayName("an unconfigured processor reports unavailable rather than pretending")
    void unconfiguredIsUnavailable() {
        var r = clientWith("", "").send("txn-1", new BigDecimal("100"), "jwt");

        assertThat(r.outcome()).isEqualTo(PaymentProcessorClient.Outcome.UNAVAILABLE);
        assertThat(r.isApproved()).isFalse();
        assertThat(clientWith("", "").isConfigured()).isFalse();
        assertThat(clientWith("PASTE_ME", "PASTE_ME").isConfigured()).isFalse();
        assertThat(clientWith("rzp_test_abc", "shh").isConfigured()).isTrue();
    }

    @Test
    @DisplayName("a receipt is derived from the txnId and stays within length limits")
    void receiptIsShortAndTraceable() {
        String receipt = PaymentProcessorClient.shortReceipt(
                "b7c2882b-3b68-47fc-82cd-90b243b6be9d");

        assertThat(receipt).startsWith("rcpt_").hasSizeLessThanOrEqualTo(40);
        assertThat(PaymentProcessorClient.shortReceipt(null)).isEqualTo("rcpt_unknown");
    }

    /* ------------------------------------------------------------ amounts */

    @Test
    @DisplayName("rupees are converted to paise without losing money")
    void amountsConvertToMinorUnits() {
        assertThat(PaymentProcessorClient.minorUnits(new BigDecimal("1999.00"))).isEqualTo(199900);
        assertThat(PaymentProcessorClient.minorUnits(new BigDecimal("0.01"))).isEqualTo(1);
        assertThat(PaymentProcessorClient.minorUnits(new BigDecimal("9000"))).isEqualTo(900000);
        // Rounds rather than truncating: charging less than the merchant expected is a defect.
        assertThat(PaymentProcessorClient.minorUnits(new BigDecimal("10.005"))).isEqualTo(1001);
    }
}
