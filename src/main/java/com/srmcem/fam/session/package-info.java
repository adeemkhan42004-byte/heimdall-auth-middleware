/**
 * Module 5 - Session and State Management.
 *
 * <p>The single Redis access point. Enforces the two-namespace rule: {@code ephemeral:*}
 * writes always carry a TTL, {@code durable:*} writes never do. Redis runs with AOF
 * persistence so durable keys survive a restart. No session affinity: any instance can
 * serve any request. Populated in phase P2.
 */
package com.srmcem.fam.session;
