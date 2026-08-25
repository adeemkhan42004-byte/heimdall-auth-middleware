package com.srmcem.fam.auth;

/**
 * How an OTP reaches the customer.
 *
 * <p>Deliberately an interface. No SMS gateway was budgeted, so email is the channel
 * that ships (decision D4) - but the WebOTP demonstration needs an SMS carrying the same
 * body, and a later SMS provider must drop in without touching the OTP logic in
 * {@link AuthenticationService}. Nothing above this interface knows which channel is in use.
 */
public interface OtpDeliveryChannel {

    /**
     * Sends the code. Implementations must call
     * {@link OtpMessageComposer} rather than formatting the body themselves, because the
     * origin-bound suffix is what makes browser auto-fill work at all.
     *
     * @throws OtpDeliveryException if the message could not be handed to the provider
     */
    void deliver(OtpChallenge challenge, String recipient);

    /** Short name for logging, e.g. {@code email}. */
    String channelName();
}
