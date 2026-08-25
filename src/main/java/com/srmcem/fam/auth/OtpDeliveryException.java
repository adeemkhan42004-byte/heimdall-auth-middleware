package com.srmcem.fam.auth;

/**
 * Raised when an OTP could not be handed to its delivery provider.
 *
 * <p>Undeliverable means unauthenticated: a transaction whose code never left the building
 * must not proceed, so this is never swallowed.
 */
public class OtpDeliveryException extends RuntimeException {

    public OtpDeliveryException(String message, Throwable cause) {
        super(message, cause);
    }
}
