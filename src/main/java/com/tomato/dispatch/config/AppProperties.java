package com.tomato.dispatch.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(Jwt jwt, Eval eval, Admin admin, Cors cors, Demo demo, Orders orders) {

    public record Jwt(String secret, Duration ttl) {
    }

    public record Eval(boolean enabled) {
    }

    public record Admin(String email, String password) {
    }

    public record Cors(String allowedOrigins) {
    }

    public record Demo(boolean enabled, String password) {
    }

    public record Orders(boolean requirePaymentBeforeAccept) {
    }
}
