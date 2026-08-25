package com.srmcem.fam.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/**
 * Body of {@code POST /txn/verify-otp}.
 *
 * @param txnId       the transaction being authenticated
 * @param code        the digits the user supplied, or that WebOTP auto-filled
 * @param entryMethod how the code reached the input box, for the auto-fill rate.
 *                    Optional: API callers and the load test omit it, and omitting it
 *                    records nothing rather than skewing the figure
 */
public record VerifyOtpRequest(
        @NotBlank String txnId,
        @NotBlank @Pattern(regexp = "[0-9]{4,10}", message = "code must be 4 to 10 digits")
                String code,
        EntryMethod entryMethod) {
}
