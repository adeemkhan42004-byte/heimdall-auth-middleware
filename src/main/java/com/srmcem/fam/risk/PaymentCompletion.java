package com.srmcem.fam.risk;

import com.srmcem.fam.session.TransactionState;
import com.srmcem.fam.session.TransactionStateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The single exit from the system.
 *
 * <p>Two paths reach a completed payment - OTP alone, and OTP followed by a biometric - and
 * both must apply exactly the same final checks. Duplicating that logic across the two
 * controllers is how a gate ends up enforced on one route and not the other, so it lives
 * here and both call it.
 *
 * <p>The order is deliberate: authorise, then mint a token, then send. A transaction that
 * fails the gate never produces a token, and without a token nothing is sent, so a refused
 * payment cannot reach the processor even if a later step were wrong.
 */
@Service
public class PaymentCompletion {

    private static final Logger log = LoggerFactory.getLogger(PaymentCompletion.class);

    private final AuthorisationToken tokens;
    private final PaymentProcessorClient processor;
    private final TransactionStateStore transactionStates;

    public PaymentCompletion(
            AuthorisationToken tokens,
            PaymentProcessorClient processor,
            TransactionStateStore transactionStates) {
        this.tokens = tokens;
        this.processor = processor;
        this.transactionStates = transactionStates;
    }

    /**
     * Completes an authorised transaction, or refuses.
     *
     * @param state      the transaction as it now stands
     * @param merchantId who is being paid
     * @return the outcome to relay to the checkout page
     */
    public Completion complete(TransactionState state, String merchantId) {
        if (state == null || !state.isAuthorised()) {
            log.warn("completion refused: transaction is not authorised");
            return Completion.blocked("This payment was not authorised.");
        }

        String jwt = tokens.issue(state, merchantId).orElse(null);
        if (jwt == null) {
            // Unreachable while isAuthorised() is the only condition on both sides, and
            // checked anyway rather than assumed.
            return Completion.blocked("This payment could not be authorised.");
        }

        if (!processor.isConfigured()) {
            // Honest about it rather than reporting a payment that never happened. The
            // authorisation itself is real and provable; only the sandbox call is missing.
            log.warn("txn {} authorised, but no processor credential is configured",
                    state.txnId());
            transactionStates.delete(state.txnId());
            return new Completion(
                    Status.AUTHORISED_NOT_SENT,
                    "Payment authorised. The payment sandbox is not configured on this run.",
                    null, jwt);
        }

        var response = processor.send(state.txnId(), state.amount(), jwt);

        // Whatever the processor said, this transaction is finished here: it must not be
        // completable a second time.
        transactionStates.delete(state.txnId());

        if (response.isApproved()) {
            return new Completion(
                    Status.APPROVED, "Authorised and sent to the payment processor.",
                    response.reference(), jwt);
        }
        return new Completion(
                Status.DECLINED,
                "Your bank declined this payment.",
                response.reference(), jwt);
    }

    public enum Status {
        /** The processor confirmed it. */
        APPROVED,
        /** Every check passed but the processor refused, or could not be reached. */
        DECLINED,
        /** Authorised here, with no sandbox configured to send it to. */
        AUTHORISED_NOT_SENT,
        /** The gate refused. Nothing was sent. */
        BLOCKED
    }

    /**
     * @param reference the processor's own identifier, for reconciliation
     * @param token     the authorisation JWT. Never returned to the browser - kept so the
     *                  admin endpoint at P13 can show that one was issued.
     */
    public record Completion(Status status, String message, String reference, String token) {

        static Completion blocked(String message) {
            return new Completion(Status.BLOCKED, message, null, null);
        }

        public boolean isApproved() {
            return status == Status.APPROVED || status == Status.AUTHORISED_NOT_SENT;
        }
    }
}
