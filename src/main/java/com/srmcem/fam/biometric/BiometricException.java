package com.srmcem.fam.biometric;

/**
 * Raised when a registration or an assertion cannot be verified.
 *
 * <p>The message is for the log, never for the response body. A caller told exactly why
 * verification failed learns which part of a forged assertion to fix next; the gate fails
 * closed and says only that it failed.
 */
public class BiometricException extends RuntimeException {

    public BiometricException(String message) {
        super(message);
    }

    public BiometricException(String message, Throwable cause) {
        super(message, cause);
    }
}
