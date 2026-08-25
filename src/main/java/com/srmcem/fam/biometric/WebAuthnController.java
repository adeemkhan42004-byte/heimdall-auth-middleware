package com.srmcem.fam.biometric;

import com.srmcem.fam.risk.PaymentCompletion;
import com.srmcem.fam.session.TransactionStateStore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.Base64;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Enrolment endpoints for the biometric step-up.
 *
 * <p>Registration only. The per-transaction gate that actually blocks a payment is P11.
 */
@RestController
@RequestMapping("/webauthn")
public class WebAuthnController {

    private static final Logger log = LoggerFactory.getLogger(WebAuthnController.class);

    private static final Base64.Decoder B64URL = Base64.getUrlDecoder();

    /** The demo merchant, matching the one the transaction was initiated for. */
    private static final String MERCHANT_ID = "merchant-001";

    private final WebAuthnRegistrationService registration;
    private final BiometricConfirmHandler confirmHandler;
    private final TransactionStateStore transactionStates;
    private final PaymentCompletion paymentCompletion;
    private final WebAuthnProperties rp;
    private final EnrolmentReauth enrolmentReauth;

    public WebAuthnController(
            WebAuthnRegistrationService registration,
            BiometricConfirmHandler confirmHandler,
            TransactionStateStore transactionStates,
            PaymentCompletion paymentCompletion,
            WebAuthnProperties rp,
            EnrolmentReauth enrolmentReauth) {
        this.registration = registration;
        this.confirmHandler = confirmHandler;
        this.transactionStates = transactionStates;
        this.paymentCompletion = paymentCompletion;
        this.rp = rp;
        this.enrolmentReauth = enrolmentReauth;
    }

    /** What the enrolment page needs before it can start. */
    @GetMapping("/status")
    public RegistrationStatus status(@RequestParam String userId) {
        return new RegistrationStatus(
                userId,
                registration.isRegistered(userId),
                // How many devices are enrolled, so the page can say "add another" rather
                // than offering to enrol over a registration that already works.
                registration.registeredCount(userId),
                rp.rpId(),
                rp.origin(),
                rp.isLocalDevelopment());
    }

    /**
     * Step one: mint a challenge.
     *
     * <p>Gated. Adding an authenticator to an account that already has one requires a ticket
     * proving possession of an authenticator already on file - see {@link EnrolmentReauth}.
     * Without this the endpoint let anyone who could reach it put their own fingerprint on
     * any account. The first enrolment is ungated: there is nothing yet to prove.
     */
    @PostMapping("/register/start")
    public ResponseEntity<?> start(@Valid @RequestBody StartRequest request) {
        if (enrolmentReauth.isRequiredFor(request.userId())
                && !enrolmentReauth.consume(request.ticket(), request.userId())) {
            log.warn("enrolment REFUSED for {}: no valid proof of an existing authenticator",
                    request.userId());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new FailureResponse(
                            "This account already has a device registered. Confirm with a "
                                    + "device already enrolled before adding another."));
        }
        return ResponseEntity.ok(registration.start(request.userId()));
    }

    /** Proof step one: a challenge to be signed by an authenticator already enrolled. */
    @PostMapping("/reauth/start")
    public EnrolmentReauth.ReauthRequest reauthStart(@Valid @RequestBody StartRequest request) {
        return enrolmentReauth.start(request.userId());
    }

    /** Proof step two: verify the assertion and hand back a single-use enrolment ticket. */
    @PostMapping("/reauth/finish")
    public ResponseEntity<?> reauthFinish(@Valid @RequestBody ReauthFinishRequest request) {
        return enrolmentReauth.finish(
                        request.userId(),
                        request.challengeId(),
                        B64URL.decode(request.credentialId()),
                        B64URL.decode(request.clientDataJSON()),
                        B64URL.decode(request.authenticatorData()),
                        B64URL.decode(request.signature()),
                        request.userHandle() == null
                                ? null : B64URL.decode(request.userHandle()))
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(new FailureResponse(
                                "That device could not be confirmed, so nothing was added.")));
    }

    /** Step two: verify the attestation and store the public key permanently. */
    @PostMapping("/register/finish")
    public ResponseEntity<FinishResponse> finish(@Valid @RequestBody FinishRequest request) {
        StoredCredential credential = registration.finish(
                request.challengeId(),
                B64URL.decode(request.clientDataJSON()),
                B64URL.decode(request.attestationObject()));

        return ResponseEntity.ok(new FinishResponse(
                credential.userId(), credential.credentialId(), credential.rpId()));
    }

    /** Step one of the step-up: a challenge bound to this specific transaction. */
    @PostMapping("/assert/start")
    public BiometricConfirmHandler.ConfirmationRequest assertStart(
            @Valid @RequestBody AssertStartRequest request) {
        return confirmHandler.requestConfirmation(request.txnId());
    }

    /**
     * Step two: verify the assertion and, only then, authorise the payment.
     *
     * <p>This is the TC03 decision point. The transaction completes only when
     * {@code verifyAssertion} returns true - a refused, cancelled, replayed or forged
     * assertion all leave it unauthorised, and a correct OTP does not rescue any of them.
     */
    @PostMapping("/assert/finish")
    public ResponseEntity<AssertFinishResponse> assertFinish(
            @Valid @RequestBody AssertFinishRequest request) {

        boolean verified = confirmHandler.verifyAssertion(
                request.txnId(),
                request.challengeId(),
                B64URL.decode(request.credentialId()),
                B64URL.decode(request.clientDataJSON()),
                B64URL.decode(request.authenticatorData()),
                B64URL.decode(request.signature()),
                request.userHandle() == null || request.userHandle().isBlank()
                        ? null : B64URL.decode(request.userHandle()));

        if (!verified) {
            // Fail closed: the transaction state is left untouched, so it stays
            // unauthorised and simply expires.
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new AssertFinishResponse("BLOCKED",
                            "Biometric confirmation failed. This payment was not authorised.",
                            null));
        }

        var state = transactionStates.find(request.txnId());
        if (state.isEmpty()) {
            return ResponseEntity.status(HttpStatus.GONE)
                    .body(new AssertFinishResponse("EXPIRED",
                            "This transaction is no longer available.", null));
        }

        var confirmed = state.get().withBiometricVerified();
        if (!confirmed.isAuthorised()) {
            // Belt and braces: isAuthorised() is the single arbiter, and it is asked even
            // here rather than inferring authorisation from having got this far.
            log.warn("txn {} passed assertion but is still not authorised", request.txnId());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new AssertFinishResponse("BLOCKED",
                            "This payment was not authorised.", null));
        }

        log.info("txn {} AUTHORISED with biometric confirmation", request.txnId());

        // Same completion path as the OTP-only route: one place decides, so a gate cannot
        // end up enforced on one route and not the other.
        var completion = paymentCompletion.complete(confirmed, MERCHANT_ID);
        if (!completion.isApproved()) {
            return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED)
                    .body(new AssertFinishResponse(
                            completion.status().name(), completion.message(),
                            completion.reference()));
        }
        return ResponseEntity.ok(new AssertFinishResponse(
                "AUTHORISED", completion.message(), completion.reference()));
    }

    /**
     * Verification failures return 400 and nothing else. Explaining which check failed tells
     * an attacker exactly which part of a forged attestation to correct next.
     */
    @ExceptionHandler(BiometricException.class)
    public ResponseEntity<FailureResponse> onFailure(BiometricException e) {
        log.warn("webauthn failure: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new FailureResponse("Registration could not be completed."));
    }

    /**
     * @param ticket proof of an authenticator already enrolled, from {@code /reauth/finish}.
     *               Required only when the account already has one; null for a first
     *               enrolment and for the re-auth endpoints themselves.
     */
    public record StartRequest(@NotBlank String userId, String ticket) {
    }

    /** Both fields are base64url, exactly as the browser hands them over. */
    public record FinishRequest(
            @NotBlank String challengeId,
            @NotBlank String clientDataJSON,
            @NotBlank String attestationObject) {
    }

    public record FinishResponse(String userId, String credentialId, String rpId) {
    }

    public record FailureResponse(String message) {
    }

    public record AssertStartRequest(@NotBlank String txnId) {
    }

    /** All binary fields are base64url, exactly as the browser hands them over. */
    public record AssertFinishRequest(
            @NotBlank String txnId,
            @NotBlank String challengeId,
            @NotBlank String credentialId,
            @NotBlank String clientDataJSON,
            @NotBlank String authenticatorData,
            @NotBlank String signature,
            String userHandle) {
    }

    public record AssertFinishResponse(String status, String message, String reference) {
    }

    public record ReauthFinishRequest(
            @NotBlank String userId,
            @NotBlank String challengeId,
            @NotBlank String credentialId,
            @NotBlank String clientDataJSON,
            @NotBlank String authenticatorData,
            @NotBlank String signature,
            String userHandle) {
    }

    /**
     * @param secureContextExempt true only on localhost, the one origin browsers allow
     *                            WebAuthn on without HTTPS
     */
    public record RegistrationStatus(
            String userId,
            boolean registered,
            int registeredCount,
            String rpId,
            String origin,
            boolean secureContextExempt) {
    }
}
