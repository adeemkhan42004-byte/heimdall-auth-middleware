/**
 * Module 4 - Biometric Transaction Confirmation.
 *
 * <p>WebAuthn platform authenticator used only as a per-transaction step-up gate above a
 * risk or value threshold. It is additive to OTP and never a replacement for it, and it is
 * not passwordless login. Public keys live at {@code durable:pubkey:{userId}} with no TTL;
 * challenges live at {@code ephemeral:challenge:{id}} and are bound to a specific txnId.
 * The gate fails closed. Populated in phases P10 and P11.
 */
package com.srmcem.fam.biometric;
