package com.srmcem.fam.auth;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-out for the auto-fill rate.
 *
 * <p>Not a dashboard and not a sixth module (decision D3) - an output interface on the
 * authentication module, the same shape as the risk-events endpoint at P13.
 */
@RestController
@RequestMapping("/metrics")
public class AutofillMetricsController {

    private final AutofillMetrics metrics;
    private final AsyncOtpDelivery delivery;

    public AutofillMetricsController(AutofillMetrics metrics, AsyncOtpDelivery delivery) {
        this.metrics = metrics;
        this.delivery = delivery;
    }

    /**
     * Delivery counters, including how many messages this run suppressed.
     *
     * <p>Worth checking before any demonstration: a run with delivery switched off looks
     * identical from the outside, and the only way to tell is to ask.
     */
    @GetMapping("/delivery")
    public AsyncOtpDelivery.DeliveryStats delivery() {
        return delivery.stats();
    }

    @GetMapping("/autofill")
    public AutofillMetrics.AutofillReport autofill() {
        return metrics.report();
    }

    /** Clears the counters so a demonstration starts from zero. */
    @DeleteMapping("/autofill")
    public AutofillMetrics.AutofillReport reset() {
        metrics.reset();
        return metrics.report();
    }
}
