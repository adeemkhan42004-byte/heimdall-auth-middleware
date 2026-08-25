package com.srmcem.fam;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Entry point for the frictionless authentication middleware.
 *
 * <p>The middleware sits between a merchant checkout page and a payment processor. It is
 * API-driven and stateless at the application layer; all ephemeral state lives in Redis
 * (see {@code com.srmcem.fam.session}).
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class FrictionlessAuthApplication {

    public static void main(String[] args) {
        SpringApplication.run(FrictionlessAuthApplication.class, args);
    }
}
