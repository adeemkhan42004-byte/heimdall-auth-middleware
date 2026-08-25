/**
 * Module 2 - Anti-Carding Shield.
 *
 * <p>Sliding-window velocity scoring per card-hash, per IP and per device fingerprint over
 * Redis sorted sets, combined with browser/device fingerprint-anomaly signals. Cross-IP
 * correlation of a single fingerprint is the signal that catches distributed low-and-slow
 * card testing that per-IP rate limiting misses. Populated in phases P6, P7 and P8.
 */
package com.srmcem.fam.shield;
