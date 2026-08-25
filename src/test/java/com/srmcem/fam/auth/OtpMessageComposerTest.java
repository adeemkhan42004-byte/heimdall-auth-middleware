package com.srmcem.fam.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.srmcem.fam.TestProperties;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The suffix format is the whole reason this class exists. A browser given a malformed
 * suffix does not warn - it silently never offers the code - so the shape is pinned here.
 */
class OtpMessageComposerTest {

    private static final String DOMAIN = "example.ngrok-free.dev";

    private static OtpMessageComposer composerFor(String domain) {
        return new OtpMessageComposer(TestProperties.withDomain(domain));
    }

    private static OtpChallenge challenge() {
        return new OtpChallenge("txn-1", "chal-1", "483920", Duration.ofSeconds(120));
    }

    @Test
    @DisplayName("the body's LAST line is the origin-bound suffix")
    void lastLineIsTheSuffix() {
        String body = composerFor(DOMAIN).body(challenge());
        String[] lines = body.split("\n");

        assertThat(lines[lines.length - 1])
                .isEqualTo("@example.ngrok-free.dev #483920");
    }

    @Test
    @DisplayName("the suffix is exactly @domain<space>#code")
    void suffixShapeIsExact() {
        assertThat(composerFor(DOMAIN).originBoundSuffix("483920"))
                .isEqualTo("@" + DOMAIN + " #483920")
                .matches("@[^\s]+ #[0-9]+");
    }

    @Test
    @DisplayName("the code appears in prose as well, for a human reader")
    void codeAppearsForHumansToo() {
        String body = composerFor(DOMAIN).body(challenge());

        assertThat(body).contains("Your Heimdall verification code is 483920.");
        // Once in prose, once in the suffix.
        assertThat(body.split("483920", -1)).hasSize(3);
    }

    @Test
    @DisplayName("a scheme or trailing slash in config is corrected, not trusted")
    void normalisesConfiguredDomain() {
        assertThat(composerFor("https://" + DOMAIN + "/").staticDomain()).isEqualTo(DOMAIN);
        assertThat(composerFor("http://" + DOMAIN).staticDomain()).isEqualTo(DOMAIN);
        assertThat(composerFor("  " + DOMAIN + "  ").staticDomain()).isEqualTo(DOMAIN);
    }

    @Test
    void refusesToStartWithoutADomain() {
        assertThatThrownBy(() -> composerFor("   "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fam.static-domain");
    }

    @Test
    void subjectCarriesTheCodeForInboxPreview() {
        assertThat(composerFor(DOMAIN).subject(challenge()))
                .isEqualTo("Heimdall verification code: 483920");
    }
}
