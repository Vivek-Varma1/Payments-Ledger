package com.vivekvarma1.paymentledger.deposit.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.vivekvarma1.paymentledger.deposit.service.DepositService.Deposit;
import com.vivekvarma1.paymentledger.deposit.service.DepositService.DepositStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@ConditionalOnProperty(prefix = "app.razorpay", name = "enabled", havingValue = "true")
@Transactional(propagation = Propagation.NEVER)
public class RazorpayDepositService {

    private final DepositService depositService;
    private final RestClient razorpay;
    private final String keyId;
    private final SecretKeySpec signatureKey;

    public RazorpayDepositService(
            DepositService depositService,
            @Value("${app.razorpay.key-id}") String keyId,
            @Value("${app.razorpay.key-secret}") String keySecret
    ) {
        if (keyId.isBlank() || keySecret.isBlank()) {
            throw new IllegalArgumentException("Razorpay key ID and secret are required");
        }

        this.depositService = depositService;
        this.keyId = keyId;
        this.signatureKey = new SecretKeySpec(
                keySecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        JdkClientHttpRequestFactory requestFactory =
                new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(10));

        this.razorpay = RestClient.builder()
                .baseUrl("https://api.razorpay.com/v1")
                .requestFactory(requestFactory)
                .defaultHeaders(headers -> headers.setBasicAuth(keyId, keySecret))
                .build();
    }

    public CheckoutOrder startDeposit(
            UUID userId, UUID walletId, String idempotencyKey, long amountPaise
    ) {
        Deposit deposit = depositService.reserve(userId, walletId, idempotencyKey, amountPaise);

        if (deposit.status() == DepositStatus.CREATING_ORDER) {
            String receipt = deposit.id().toString();
            ProviderOrder order = createOrRecoverOrder(receipt, deposit.amountPaise());

            if (order == null || order.id() == null || order.id().isBlank()
                    || !receipt.equals(order.receipt())
                    || !"INR".equals(order.currency())
                    || order.amount() != deposit.amountPaise()) {
                throw new IllegalStateException("Razorpay order does not match the deposit");
            }

            depositService.attachOrder(deposit.id(), order.id());
            deposit = depositService.findForUser(userId, deposit.id());
        }

        return new CheckoutOrder(
                deposit.id(), deposit.razorpayOrderId(), deposit.amountPaise(),
                "INR", keyId, deposit.status());
    }

    public UUID confirmCheckout(
            UUID userId, UUID depositId, String paymentId, String signature
    ) {
        if (paymentId == null || paymentId.isBlank() || paymentId.length() > 100) {
            throw new IllegalArgumentException("Razorpay payment ID is required");
        }

        Deposit deposit = depositService.findForUser(userId, depositId);
        String orderId = deposit.razorpayOrderId();

        if (orderId == null) {
            throw new IllegalStateException("Razorpay order is not ready");
        }

        verifySignature(orderId, paymentId, signature);

        if (deposit.status() == DepositStatus.COMPLETED) {
            if (!paymentId.equals(deposit.razorpayPaymentId())) {
                throw new IllegalStateException("Deposit was completed by a different payment");
            }
            return deposit.ledgerTransactionId();
        }

        ProviderPayment payment = razorpay.get()
                .uri("/payments/{paymentId}", paymentId)
                .retrieve()
                .body(ProviderPayment.class);

        if (payment == null || !paymentId.equals(payment.id())
                || !orderId.equals(payment.orderId())
                || !"captured".equals(payment.status())
                || !"INR".equals(payment.currency())
                || payment.amount() != deposit.amountPaise()) {
            throw new IllegalStateException("Razorpay payment does not match a captured deposit");
        }

        if (payment.amountRefunded() != 0) {
            throw new IllegalStateException("Refunded payment requires reconciliation");
        }

        return depositService.completeVerifiedCapture(
                payment.orderId(), payment.id(), payment.currency(), payment.amount());
    }

    private ProviderOrder createOrRecoverOrder(String receipt, long amountPaise) {
        try {
            return razorpay.post()
                    .uri("/orders")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of(
                            "amount", amountPaise,
                            "currency", "INR",
                            "receipt", receipt,
                            "partial_payment", false
                    ))
                    .retrieve()
                    .body(ProviderOrder.class);
        } catch (RestClientException createFailure) {
            try {
                OrdersResponse response = razorpay.get()
                        .uri(builder -> builder.path("/orders")
                                .queryParam("receipt", receipt)
                                .build())
                        .retrieve()
                        .body(OrdersResponse.class);

                if (response != null && response.items() != null) {
                    List<ProviderOrder> matches = response.items().stream()
                            .filter(order -> receipt.equals(order.receipt()))
                            .toList();
                    if (matches.size() == 1) {
                        return matches.getFirst();
                    }
                }
            } catch (RestClientException lookupFailure) {
                createFailure.addSuppressed(lookupFailure);
            }

            throw createFailure;
        }
    }

    private void verifySignature(String orderId, String paymentId, String signature) {
        if (signature == null || signature.length() != 64) {
            throw new IllegalArgumentException("Invalid Razorpay signature");
        }

        byte[] supplied;
        try {
            supplied = HexFormat.of().parseHex(signature);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Invalid Razorpay signature", exception);
        }

        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(signatureKey);
            byte[] expected = mac.doFinal(
                    (orderId + "|" + paymentId).getBytes(StandardCharsets.UTF_8));

            if (!MessageDigest.isEqual(expected, supplied)) {
                throw new IllegalArgumentException("Invalid Razorpay signature");
            }
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Could not verify Razorpay signature", exception);
        }
    }

    public record CheckoutOrder(
            UUID depositId,
            String orderId,
            long amountPaise,
            String currency,
            String keyId,
            DepositStatus status
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ProviderOrder(String id, long amount, String currency, String receipt) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record OrdersResponse(List<ProviderOrder> items) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ProviderPayment(
            String id,
            @JsonProperty("order_id") String orderId,
            long amount,
            String currency,
            String status,
            @JsonProperty("amount_refunded") long amountRefunded
    ) {
    }
}