/**
 * Module 3 - Risk Decision Engine.
 *
 * <p>Classifies a scored request as LOW, ELEVATED or BLOCKED and routes it to OTP-only,
 * OTP plus biometric step-up, or reject. Thresholds come from {@code fam.risk-threshold}
 * and {@code fam.step-up-amount}; every decision is logged with its component scores.
 * Populated in phase P9.
 */
package com.srmcem.fam.risk;
