package com.vivekvarma1.paymentledger;

import com.vivekvarma1.paymentledger.deposit.service.DepositService;
import com.vivekvarma1.paymentledger.deposit.web.RazorpayWebhookController;
import com.vivekvarma1.paymentledger.exception.MyGlobalExceptionHandler;
import com.vivekvarma1.paymentledger.ledger.repository.LedgerEntryRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.docker.compose.enabled=false",
        "app.razorpay.enabled=false",
        "app.razorpay.webhook.enabled=true",
        "app.razorpay.webhook.secret=webhook-test-secret"
})
@Import(TestcontainersConfiguration.class)
class RazorpayWebhookTest {

    @Autowired
    private MyGlobalExceptionHandler globalExceptionHandler;

    @Autowired
    private RazorpayWebhookController controller;

    @Autowired
    private DepositService depositService;

    @Autowired
    private LedgerEntryRepository entryRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void rejectsTamperingAndCreditsSignedCaptureOnceAfterOrderAttachment()
            throws Exception {
        UUID userId = UUID.randomUUID();
        UUID walletId = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO app_users (id, email, created_at)
                VALUES (?, ?, CURRENT_TIMESTAMP)
                """, userId, userId + "@example.test");

        jdbc.update("""
                INSERT INTO accounts (id, account_type, user_id, currency, status, created_at)
                VALUES (?, 'WALLET', ?, 'INR', 'ACTIVE', CURRENT_TIMESTAMP)
                """, walletId, userId);

        var deposit = depositService.reserve(userId, walletId, "webhook-test", 50_000);
        String orderId = "order_" + deposit.id();
        String paymentId = "pay_" + deposit.id();

        String body = """
                {
                  "event": "payment.captured",
                  "payload": {
                    "payment": {
                      "entity": {
                        "id": "%s",
                        "order_id": "%s",
                        "amount": 50000,
                        "currency": "INR",
                        "status": "captured"
                      }
                    }
                  }
                }
                """.formatted(paymentId, orderId);

        String signature = sign(body);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(globalExceptionHandler)
                .build();

        // The extra space preserves valid JSON but changes the signed bytes.
        mvc.perform(post("/webhooks/razorpay")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Signature", signature)
                        .content(body + " "))
                .andExpect(status().isUnauthorized());

        assertThat(entryRepository.getBalancePaise(walletId))
                .isEqualByComparingTo(BigDecimal.ZERO);

        // The signature is valid, but the provider order isn't attached yet.
        mvc.perform(post("/webhooks/razorpay")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Razorpay-Signature", signature)
                        .content(body))
                .andExpect(status().isServiceUnavailable());

        assertThat(entryRepository.getBalancePaise(walletId))
                .isEqualByComparingTo(BigDecimal.ZERO);

        depositService.attachOrder(deposit.id(), orderId);

        // The first delivery posts the deposit. The replay acknowledges it again.
        for (int delivery = 0; delivery < 2; delivery++) {
            mvc.perform(post("/webhooks/razorpay")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Razorpay-Signature", signature)
                            .content(body))
                    .andExpect(status().isNoContent());
        }

        var completed = depositService.findForUser(userId, deposit.id());
        assertThat(completed.status()).isEqualTo(DepositService.DepositStatus.COMPLETED);
        assertThat(entryRepository.getBalancePaise(walletId))
                .isEqualByComparingTo(BigDecimal.valueOf(50_000));

        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM ledger_entries WHERE ledger_transaction_id = ?
                """, Long.class, completed.ledgerTransactionId())).isEqualTo(2L);

        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM outbox_events
                WHERE aggregate_id = ? AND event_type = 'DEPOSIT_COMPLETED'
                """, Long.class, deposit.id())).isEqualTo(1L);
    }

    private String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(
                "webhook-test-secret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }
}