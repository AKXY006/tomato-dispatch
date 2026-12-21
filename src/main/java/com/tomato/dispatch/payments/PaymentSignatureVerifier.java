package com.tomato.dispatch.payments;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.config.AppProperties;

/**
 * Verifies payment webhook signatures of the form:
 * {@code X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>}
 * using a replay window check and constant-time digest comparison.
 */
@Component
public class PaymentSignatureVerifier {

    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final AppProperties properties;

    public PaymentSignatureVerifier(AppProperties properties) {
        this.properties = properties;
    }

    public void verify(String signatureHeader, byte[] rawBody, Instant now) {
        String secret = properties.payments().webhookSecret();
        if (secret == null || secret.isBlank()) {
            throw ApiException.unauthorized("WEBHOOK_SECRET_NOT_CONFIGURED",
                    "Payment webhook secret is not configured.");
        }
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Missing X-Signature header.");
        }

        ParsedSignature parsed = parseHeader(signatureHeader);
        long replayWindowSeconds = Math.max(1L, properties.payments().replayWindow().toSeconds());
        long ageSeconds = Math.abs(now.getEpochSecond() - parsed.timestamp());
        if (ageSeconds > replayWindowSeconds) {
            throw ApiException.unauthorized("WEBHOOK_TIMESTAMP_EXPIRED",
                    "Webhook signature timestamp is outside the allowed replay window.");
        }

        String expectedHex = computeSignatureHex(secret, parsed.timestamp(), rawBody);
        byte[] expectedBytes = expectedHex.getBytes(StandardCharsets.US_ASCII);
        byte[] providedBytes = parsed.v1Hex().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(expectedBytes, providedBytes)) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Invalid webhook signature.");
        }
    }

    public static String computeSignatureHex(String secret, long timestampSeconds, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            byte[] prefix = (timestampSeconds + ".").getBytes(StandardCharsets.UTF_8);
            mac.update(prefix);
            mac.update(rawBody);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256 signature", ex);
        }
    }

    private ParsedSignature parseHeader(String header) {
        String timestampStr = null;
        String v1 = null;
        for (String part : header.split(",")) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0 || eq == trimmed.length() - 1) {
                continue;
            }
            String key = trimmed.substring(0, eq).trim();
            String value = trimmed.substring(eq + 1).trim();
            if ("t".equals(key)) {
                timestampStr = value;
            } else if ("v1".equals(key)) {
                v1 = value;
            }
        }
        if (timestampStr == null || v1 == null) {
            throw ApiException.unauthorized("INVALID_SIGNATURE",
                    "X-Signature must contain both t=<unix seconds> and v1=<hex hmac>.");
        }
        long timestamp;
        try {
            timestamp = Long.parseLong(timestampStr);
        } catch (NumberFormatException ex) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "X-Signature timestamp t must be unix seconds.");
        }
        return new ParsedSignature(timestamp, v1);
    }

    private record ParsedSignature(long timestamp, String v1Hex) {
    }
}
