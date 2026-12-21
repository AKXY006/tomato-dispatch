package com.tomato.dispatch.payments;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments", description = "Signed payment provider webhooks")
public class PaymentWebhookController {

    private static final String SIGNATURE_HEADER = "X-Signature";

    private final PaymentWebhookService webhookService;

    public PaymentWebhookController(PaymentWebhookService webhookService) {
        this.webhookService = webhookService;
    }

    @PostMapping("/webhook")
    @Operation(summary = "Receive a signed payment provider webhook", description = """
            Expected payload:
            `{"id": "...", "type": "payment.succeeded", "data": {"order_id": "...", "amount": 598.00}}`

            Required header:
            `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`

            - Rejects forged signatures and timestamps outside the replay window (`401`).
            - Processes valid event IDs idempotently (`200 {"status": "duplicate"}` on retries).
            - Matches `data.amount` against the server-calculated order total (`400 AMOUNT_MISMATCH`).
            - Unlocks `PLACED -> ACCEPTED` on `payment.succeeded`.
            """)
    public PaymentWebhookResponse webhook(
            @RequestHeader(value = SIGNATURE_HEADER, required = false) String signatureHeader,
            @RequestBody byte[] rawBody) {
        return webhookService.handleWebhook(signatureHeader, rawBody);
    }
}
