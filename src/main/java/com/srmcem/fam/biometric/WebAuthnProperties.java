package com.srmcem.fam.biometric;

import com.srmcem.fam.config.FamProperties;
import org.springframework.stereotype.Component;

/**
 * The relying party this service presents itself as.
 *
 * <p>The RP ID is derived from {@code fam.static-domain} rather than configured separately,
 * so it cannot drift from the origin the page is actually served on. WebAuthn refuses any
 * assertion whose RP ID does not match the page's origin, and the failure message says
 * nothing useful about why.
 *
 * <p><strong>The RP ID is pinned for the life of every registration.</strong> Change the
 * domain and every registered public key becomes unusable - not deleted, just permanently
 * un-matchable. That failure surfaces days later as "WebAuthn is broken" rather than as
 * "the domain changed", which is why {@link StoredCredential} records the RP ID it was
 * registered against and why the static ngrok domain was fixed before any of this was
 * written.
 *
 * <p>An RP ID is a bare domain: no scheme, no port, no path. {@code localhost} is the one
 * origin browsers exempt from the HTTPS requirement, which is what makes local development
 * possible at all.
 */
@Component
public class WebAuthnProperties {

    private final String rpId;
    private final String rpName;
    private final String origin;

    public WebAuthnProperties(FamProperties properties) {
        String domain = properties.staticDomain().trim()
                .replaceFirst("^[a-zA-Z][a-zA-Z0-9+.-]*://", "")
                .replaceAll("/+$", "");

        // The RP ID excludes any port; the origin keeps it. Browsers compare the two
        // differently and conflating them is a silent, unexplained verification failure.
        this.rpId = domain.contains(":") ? domain.substring(0, domain.indexOf(':')) : domain;
        this.rpName = properties.brandName();
        this.origin = isLocal(rpId) ? "http://" + domain : "https://" + domain;
    }

    /** Bare domain the credential is bound to. */
    public String rpId() {
        return rpId;
    }

    /** Human-readable name the authenticator shows during the prompt. */
    public String rpName() {
        return rpName;
    }

    /** Full origin the browser must be on, scheme included. */
    public String origin() {
        return origin;
    }

    /** Whether this run is on the one origin browsers exempt from requiring HTTPS. */
    public boolean isLocalDevelopment() {
        return isLocal(rpId);
    }

    private static boolean isLocal(String host) {
        return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host);
    }
}
