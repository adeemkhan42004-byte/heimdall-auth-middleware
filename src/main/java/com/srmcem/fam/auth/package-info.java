/**
 * Module 1 - Authentication.
 *
 * <p>OTP generation with {@code SecureRandom}, storage at {@code ephemeral:otp:{txnId}}
 * under {@code fam.otp-ttl-seconds}, and constant-time verification with a three-attempt
 * cap. SMS/email OTP stays the primary authentication factor throughout; only the manual
 * read-and-type step is removed. Populated in phases P3 and P4.
 */
package com.srmcem.fam.auth;
