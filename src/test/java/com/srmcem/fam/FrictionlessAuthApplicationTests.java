package com.srmcem.fam;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * The application starts, and {@code /actuator/health} tells the truth about Redis.
 *
 * <p>From P2 onward Redis is a hard dependency, so health is only UP when Redis is actually
 * reachable. Both directions are asserted, because a health endpoint that reports UP while
 * its datastore is down is worse than no health endpoint at all.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class FrictionlessAuthApplicationTests {

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate restTemplate;

    @Test
    void contextLoads() {
        assertThat(port).isPositive();
    }

    @Test
    @EnabledIf("com.srmcem.fam.RedisAvailable#isReachable")
    @DisplayName("health is UP when Redis is reachable (the P1 checkpoint)")
    void healthEndpointReportsUpWithRedis() {
        String body = restTemplate.getForObject("/actuator/health", String.class);

        assertThat(body).contains("\"status\":\"UP\"");
        assertThat(body).contains("\"redis\"");
    }

    @Test
    @DisabledIf("com.srmcem.fam.RedisAvailable#isReachable")
    @DisplayName("health refuses to claim UP when Redis is missing")
    void healthEndpointReportsDownWithoutRedis() {
        String body = restTemplate.getForObject("/actuator/health", String.class);

        assertThat(body).contains("\"status\":\"DOWN\"");
    }
}
