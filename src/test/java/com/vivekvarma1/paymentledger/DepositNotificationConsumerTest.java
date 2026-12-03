package com.vivekvarma1.paymentledger;

import com.vivekvarma1.paymentledger.deposit.service.DepositService;
import com.vivekvarma1.paymentledger.notification.DepositNotificationConsumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.docker.compose.enabled=false",
        "app.outbox.enabled=false",
        "app.outbox.consumer-enabled=false"
})
@Import(TestcontainersConfiguration.class)
class DepositNotificationConsumerTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DepositService depositService;

    @Test
    void repeatedEventCreatesOneNotificationWithTheRecordedDepositAmount() {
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

        var deposit = depositService.reserve(userId, walletId, "notification-test", 50_000);
        String orderId = "order_" + deposit.id();

        depositService.attachOrder(deposit.id(), orderId);
        depositService.completeVerifiedCapture(
                orderId, "pay_" + deposit.id(), "INR", 50_000);

        UUID eventId = jdbc.queryForObject("""
                SELECT id
                FROM outbox_events
                WHERE aggregate_id = ? AND event_type = 'DEPOSIT_COMPLETED'
                """, UUID.class, deposit.id());

        var message = new ConsumerRecord<>(
                "ledger.events.v1", 0, 0L, deposit.id().toString(), "{}");
        message.headers().add("eventId",
                eventId.toString().getBytes(StandardCharsets.UTF_8));
        message.headers().add("eventType",
                "DEPOSIT_COMPLETED".getBytes(StandardCharsets.UTF_8));

        var consumer = new DepositNotificationConsumer(jdbc);
        consumer.consume(message);
        consumer.consume(message);

        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM deposit_notifications WHERE deposit_id = ?
                """, Long.class, deposit.id())).isEqualTo(1L);

        assertThat(jdbc.queryForObject("""
                SELECT amount_paise
                FROM deposit_notifications
                WHERE event_id = ? AND deposit_id = ?
                """, Long.class, eventId, deposit.id())).isEqualTo(50_000L);
    }
}