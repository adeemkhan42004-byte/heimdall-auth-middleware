package com.srmcem.fam.auth;

import com.srmcem.fam.config.FamProperties;
import com.srmcem.fam.model.TransactionRequest;
import com.srmcem.fam.risk.PaymentCompletion;
import com.srmcem.fam.risk.RiskEvent;
import com.srmcem.fam.risk.RiskEventLog;
import com.srmcem.fam.risk.RiskDecision;
import com.srmcem.fam.risk.RiskDecisionEngine;
import com.srmcem.fam.session.TransactionState;
import com.srmcem.fam.session.TransactionStateStore;
import com.srmcem.fam.shield.AntiCardingShield;
import com.srmcem.fam.shield.ClientIpResolver;
import com.srmcem.fam.shield.ShieldAssessment;
import com.srmcem.fam.shield.DeviceFingerprint;
import com.srmcem.fam.shield.VelocityDimension;
import com.srmcem.fam.shield.VelocityEngine;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The transaction entry points.
 *
 * <p>At P3 these do OTP only. Risk scoring joins {@code /txn/initiate} at P9 and the
 * biometric step-up gate joins the verify path at P11; the contract here is shaped to absorb
 * both without changing.
 *
 * <p>No card data passes through either endpoint. The PAN is tokenised client-side by the
 * processor SDK and never reaches this server, and nothing card-shaped is logged.
 */
@RestController
@RequestMapping("/txn")
public class TransactionController {

    private static final Logger log = LoggerFactory.getLogger(TransactionController.class);

    /**
     * One demo account. A real deployment takes this from the merchant's own customer
     * session; the merchant frontend is an external system and out of scope (ch. 1.2).
     */
    static final String DEMO_USER_ID = "demo-user";

    /** The demo merchant. A real deployment resolves this from the API key. */
    static final String MERCHANT_ID = "merchant-001";

    private final AuthenticationService authenticationService;
    private final OtpDeliveryChannel deliveryChannel;
    private final AutofillMetrics autofillMetrics;
    private final VelocityEngine velocityEngine;
    private final AntiCardingShield shield;
    private final RiskDecisionEngine riskEngine;
    private final TransactionStateStore transactionStates;
    private final PaymentCompletion paymentCompletion;
    private final RiskEventLog riskEvents;
    private final ClientIpResolver clientIpResolver;
    private final String recipient;
    private final String brandName;
    private final DeliveryMode otpDelivery;

    public TransactionController(
            AuthenticationService authenticationService,
            OtpDeliveryChannel deliveryChannel,
            AutofillMetrics autofillMetrics,
            VelocityEngine velocityEngine,
            AntiCardingShield shield,
            RiskDecisionEngine riskEngine,
            TransactionStateStore transactionStates,
            PaymentCompletion paymentCompletion,
            RiskEventLog riskEvents,
            ClientIpResolver clientIpResolver,
            FamProperties properties) {
        this.authenticationService = authenticationService;
        this.deliveryChannel = deliveryChannel;
        this.autofillMetrics = autofillMetrics;
        this.velocityEngine = velocityEngine;
        this.shield = shield;
        this.riskEngine = riskEngine;
        this.transactionStates = transactionStates;
        this.paymentCompletion = paymentCompletion;
        this.riskEvents = riskEvents;
        this.clientIpResolver = clientIpResolver;
        this.recipient = properties.otpToAddress();
        this.brandName = properties.brandName();
        this.otpDelivery = properties.otpDelivery();
    }

    /**
     * What the checkout page needs before it can render: the product name and how many
     * digits to draw. Public and read-only; carries nothing sensitive.
     */
    @GetMapping("/config")
    public CheckoutConfig config() {
        return new CheckoutConfig(brandName, authenticationService.otpLength(), otpDelivery.name());
    }

    /**
     * @param otpLength   digits per code, so the input sizes itself from config
     * @param otpDelivery whether codes are actually being sent. Reported so a load test can
     *                    refuse to run against an instance that would mail every request -
     *                    a run that quietly drains a provider's allowance is how this was
     *                    learned. Not sensitive: it names a mode, never a credential.
     */
    public record CheckoutConfig(String brandName, int otpLength, String otpDelivery) {
    }

    /**
     * Starts a transaction and issues an OTP.
     *
     * @return 200 with the transaction id and code parameters, or 400 if the request is
     *         structurally invalid
     */
    @PostMapping("/initiate")
    public ResponseEntity<InitiateResponse> initiate(
            @Valid @RequestBody TransactionRequest request, HttpServletRequest http) {
        if (!request.validate()) {
            log.warn("Rejected transaction from merchant {}: failed structural validation",
                    request.merchantId());
            return ResponseEntity.badRequest().build();
        }

        DeviceFingerprint device = DeviceFingerprint.from(request);
        String txnId = UUID.randomUUID().toString();

        // P7 keys velocity counters on this id; P8 scores one fingerprint appearing
        // across many IPs, which is the distributed low-and-slow signal (TC05).
        log.info("txn {} from merchant {} device {} ({} fonts, {}{})",
                txnId, request.merchantId(), device.shortId(), device.fontCount(),
                device.present() ? "client id" : "derived",
                device.webdriverFlag() ? ", WEBDRIVER" : "");

        // Counting happens now, before any code is issued. A bot that never completes a
        // transaction must still register as traffic, so the window cannot be evaded by
        // simply abandoning every attempt. P8 turns these counts into a score; P9 acts on it.
        String clientIp = clientIpResolver.resolve(http);
        Map<VelocityDimension, Long> velocity = velocityEngine.record(
                subjectsFor(request, device, http), txnId);

        ShieldAssessment assessment = shield.assess(velocity, device, clientIp);
        RiskDecision decision = riskEngine.decide(assessment, request.amount());

        // Every decision is logged with its component scores, so that a
        // refused customer can be explained rather than merely apologised to.
        log.info("txn {} {}", txnId, decision.logLine());

        // The analyst's feed. Recorded for every decision, not only refusals: a
        // threshold can only be judged against the traffic it let through as well.
        riskEvents.record(RiskEvent.routed(
                txnId, request.merchantId(), decision, clientIp, device.shortId()));

        if (decision.isBlocked()) {
            // Refused before any code is issued and before anything reaches the processor.
            // The response says nothing about why: an attacker who can see which requests
            // score highly can tune until they stop doing so.
            log.warn("txn {} BLOCKED for merchant {} device {} - {}",
                    txnId, request.merchantId(), device.shortId(), decision.reason());
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        // The route is fixed here, at initiate, and stored with the transaction. Deciding
        // it again at verify time would let a caller who slows down until their velocity
        // window drained be re-scored into an easier route mid-transaction.
        transactionStates.save(new TransactionState(
                txnId, request.amount(), decision.route(), false, false,
                DEMO_USER_ID, System.currentTimeMillis()));

        OtpChallenge challenge = authenticationService.generateOTP(txnId);
        deliveryChannel.deliver(challenge, recipient);

        return ResponseEntity.ok(new InitiateResponse(
                challenge.txnId(),
                challenge.challengeId(),
                authenticationService.otpLength(),
                challenge.ttl().toSeconds(),
                authenticationService.otpMaxAttempts(),
                decision.requiresStepUp()));
    }

    /**
     * Which subject each velocity dimension counts against for this request.
     *
     * <p>The card hash is a hash of the processor's token, supplied by the client - never a
     * PAN, which does not reach this server at all. Until P12 wires Stripe's payment-method
     * fingerprint through, it arrives as an optional signal and is simply absent for a
     * request that does not carry one.
     */
    private Map<VelocityDimension, String> subjectsFor(
            TransactionRequest request, DeviceFingerprint device, HttpServletRequest http) {

        Map<VelocityDimension, String> subjects = new EnumMap<>(VelocityDimension.class);
        subjects.put(VelocityDimension.IP, clientIpResolver.resolve(http));
        if (!device.isAbsent()) {
            subjects.put(VelocityDimension.DEVICE, device.shortId());
        }
        String cardHash = request.deviceSignals().get("cardHash");
        if (cardHash != null && !cardHash.isBlank()) {
            subjects.put(VelocityDimension.CARD, cardHash.trim());
        }
        return subjects;
    }

    /**
     * Verifies a supplied code.
     *
     * @return 200 VERIFIED, 401 INVALID, 423 LOCKED, or 410 EXPIRED
     */
    @PostMapping("/verify-otp")
    public ResponseEntity<VerifyOtpResponse> verifyOtp(@Valid @RequestBody VerifyOtpRequest request) {
        VerificationResult result =
                authenticationService.verifyOTP(request.txnId(), request.code());

        // Only a genuine attempt counts, and only when the caller stated how the code was
        // entered. A locked or expired challenge says nothing about auto-fill.
        if (result.outcome() == VerificationResult.Outcome.VERIFIED
                || result.outcome() == VerificationResult.Outcome.INVALID) {
            autofillMetrics.record(request.entryMethod());
        }

        if (result.outcome() == VerificationResult.Outcome.VERIFIED) {
            return completeOrDemandStepUp(request.txnId());
        }

        HttpStatus status = switch (result.outcome()) {
            case VERIFIED -> HttpStatus.OK;
            case INVALID -> HttpStatus.UNAUTHORIZED;
            case LOCKED -> HttpStatus.LOCKED;
            case EXPIRED -> HttpStatus.GONE;
        };
        return ResponseEntity.status(status).body(VerifyOtpResponse.from(result));
    }

    /**
     * A correct code is no longer the end of the story.
     *
     * <p>This is TC03 in the request path: on a step-up route the transaction records that
     * its OTP passed and then answers 401 STEP_UP_REQUIRED, because it is not yet authorised.
     * A stolen device produces a perfectly valid code - the message arrives on the handset
     * the thief is holding - and that must not be enough.
     *
     * <p>202 rather than 200 for the step-up case would read as "accepted"; 401 says plainly
     * that the caller is not yet authenticated for this payment.
     */
    private ResponseEntity<VerifyOtpResponse> completeOrDemandStepUp(String txnId) {
        var maybeState = transactionStates.find(txnId);
        if (maybeState.isEmpty()) {
            // No state means nothing can be shown to be satisfied, so nothing is.
            log.warn("txn {} verified an OTP with no transaction state; refusing", txnId);
            return ResponseEntity.status(HttpStatus.GONE)
                    .body(VerifyOtpResponse.from(VerificationResult.expired()));
        }

        TransactionState state = maybeState.get().withOtpVerified();
        transactionStates.save(state);

        if (state.awaitingStepUp()) {
            log.info("txn {} OTP verified, awaiting biometric confirmation (amount {})",
                    txnId, state.amount());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(VerifyOtpResponse.stepUpRequired());
        }

        // Authorised on the OTP alone: mint the token and send it onward.
        var completion = paymentCompletion.complete(state, MERCHANT_ID);
        if (!completion.isApproved()) {
            return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED)
                    .body(new VerifyOtpResponse(
                            completion.status().name(), null, completion.message(),
                            completion.reference()));
        }
        log.info("txn {} AUTHORISED on OTP alone -> {}", txnId, completion.status());
        return ResponseEntity.ok(new VerifyOtpResponse(
                "VERIFIED", null, completion.message(), completion.reference()));
    }
}
