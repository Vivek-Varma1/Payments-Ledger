package com.vivekvarma1.paymentledger.deposit.web;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.vivekvarma1.paymentledger.deposit.service.DepositService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

@RestController
@ConditionalOnProperty(
        prefix = "app.razorpay.webhook",
        name = "enabled",
        havingValue = "true"
)
public class RazorpayWebhookController {

    private static final int MAX_BODY_BYTES = 64 * 1024;

    private final DepositService depositService;
    private final JsonMapper jsonMapper;
    private final SecretKeySpec signatureKey;

    public RazorpayWebhookController(
            DepositService depositService,
            JsonMapper jsonMapper,
            @Value("${app.razorpay.webhook.secret}") String secret
    ) {
        if (secret.isBlank()) {
            throw new IllegalArgumentException("Razorpay webhook secret is required");
        }

        this.depositService = depositService;
        this.jsonMapper = jsonMapper;
        this.signatureKey = new SecretKeySpec(
                secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    @PostMapping(path = "/webhooks/razorpay", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> receive(
            @RequestHeader(value = "X-Razorpay-Signature", required = false) String signature,
            HttpServletRequest request
    ) throws IOException {
        if (signature == null || signature.length() != 64) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            return ResponseEntity.status(413).build();
        }

        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            return ResponseEntity.status(413).build();
        }

        if (!hasValidSignature(signature, body)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        WebhookEvent event;
        try {
            event = jsonMapper.readValue(body, WebhookEvent.class);
        } catch (JacksonException exception) {
            return ResponseEntity.badRequest().build();
        }

        if (event == null || event.event() == null || event.event().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        if (!"payment.captured".equals(event.event())) {
            return ResponseEntity.noContent().build();
        }
        if (event.payload() == null || event.payload().payment() == null) {
            return ResponseEntity.badRequest().build();
        }

        CapturedPayment payment = event.payload().payment().entity();
        if (payment == null || !validId(payment.id()) || !validId(payment.orderId())
                || !"captured".equals(payment.status()) || !"INR".equals(payment.currency())
                || payment.amount() == null || payment.amount() <= 0) {
            return ResponseEntity.badRequest().build();
        }

        depositService.completeVerifiedCapture(
                payment.orderId(), payment.id(), payment.currency(), payment.amount());

        return ResponseEntity.noContent().build();
    }

    private boolean hasValidSignature(String signature, byte[] body) {
        byte[] supplied;
        try {
            supplied = HexFormat.of().parseHex(signature);
        } catch (IllegalArgumentException exception) {
            return false;
        }

        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(signatureKey);
            return MessageDigest.isEqual(mac.doFinal(body), supplied);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Could not verify Razorpay webhook", exception);
        }
    }

    private boolean validId(String value) {
        return value != null && !value.isBlank() && value.length() <= 100;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record WebhookEvent(String event, Payload payload) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Payload(PaymentEnvelope payment) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record PaymentEnvelope(CapturedPayment entity) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record CapturedPayment(
            String id,
            @JsonProperty("order_id") String orderId,
            Long amount,
            String currency,
            String status
    ) {
    }
}