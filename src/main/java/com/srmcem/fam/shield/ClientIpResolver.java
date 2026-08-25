package com.srmcem.fam.shield;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

/**
 * Works out which address a request actually came from.
 *
 * <p>Necessary because the middleware runs behind a tunnel in development and behind a proxy
 * in any real deployment. Left to itself {@code getRemoteAddr()} returns the proxy, so every
 * request in the world would share one velocity window and the IP dimension would be worse
 * than useless - it would fire constantly on legitimate traffic.
 *
 * <p><strong>X-Forwarded-For is client-supplied and therefore forgeable.</strong> An attacker
 * can put anything in it, including a different value per request, which defeats the IP
 * dimension entirely. That is not a flaw to be fixed here - it is the reason the shield does
 * not rely on IP alone. The device fingerprint (P6) is the dimension that survives address
 * rotation, and it is what catches TC05.
 *
 * <p>Only the first entry is taken. The header accumulates left to right as a request passes
 * through proxies, so the leftmost is the original client and everything after it was added
 * downstream.
 */
@Component
public class ClientIpResolver {

    private static final String FORWARDED_FOR = "X-Forwarded-For";
    private static final String REAL_IP = "X-Real-IP";

    /** @return the best available client address, or null if none can be determined */
    public String resolve(HttpServletRequest request) {
        if (request == null) {
            return null;
        }

        String forwarded = firstEntry(request.getHeader(FORWARDED_FOR));
        if (forwarded != null) {
            return forwarded;
        }

        String realIp = trimmedOrNull(request.getHeader(REAL_IP));
        if (realIp != null) {
            return realIp;
        }

        return trimmedOrNull(request.getRemoteAddr());
    }

    private static String firstEntry(String header) {
        String value = trimmedOrNull(header);
        if (value == null) {
            return null;
        }
        int comma = value.indexOf(',');
        return trimmedOrNull(comma < 0 ? value : value.substring(0, comma));
    }

    private static String trimmedOrNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
