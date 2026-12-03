package com.vivekvarma1.paymentledger.notification;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

@Component
@ConditionalOnProperty(
        prefix = "app.outbox",
        name = "consumer-enabled",
        havingValue = "true"
)
public class DepositNotificationConsumer {

    private static final byte[] DEPOSIT_COMPLETED =
            "DEPOSIT_COMPLETED".getBytes(StandardCharsets.UTF_8);

    private final JdbcTemplate jdbc;

    public DepositNotificationConsumer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @KafkaListener(
            topics = "${app.outbox.topic:ledger.events.v1}",
            groupId = "deposit-notifications-v1",
            containerFactory = "ledgerKafkaListenerContainerFactory"
    )
    public void consume(ConsumerRecord<String, String> record) {
        Header eventType = record.headers().lastHeader("eventType");
        if (eventType == null || eventType.value() == null
                || eventType.value().length == 0) {
            throw new IllegalArgumentException("Missing eventType header");
        }

        if (!Arrays.equals(eventType.value(), DEPOSIT_COMPLETED)) {
            return;
        }

        Header eventIdHeader = record.headers().lastHeader("eventId");
        if (eventIdHeader == null || eventIdHeader.value() == null
                || eventIdHeader.value().length != 36) {
            throw new IllegalArgumentException("Missing or invalid eventId header");
        }

        UUID eventId = parseUuid(
                new String(eventIdHeader.value(), StandardCharsets.UTF_8), "eventId");
        UUID depositId = parseUuid(record.key(), "deposit ID");

        int inserted = jdbc.update("""
                INSERT INTO deposit_notifications (event_id, deposit_id, amount_paise)
                SELECT ?, id, amount_paise
                FROM deposits
                WHERE id = ? AND status = 'COMPLETED'
                ON CONFLICT (event_id) DO NOTHING
                """, eventId, depositId);

        if (inserted == 1) {
            return;
        }

        Boolean replay = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM deposit_notifications
                    WHERE event_id = ? AND deposit_id = ?
                )
                """, Boolean.class, eventId, depositId);

        if (!Boolean.TRUE.equals(replay)) {
            throw new IllegalStateException(
                    "Event has no completed deposit or conflicts with its stored notification");
        }
    }

    private UUID parseUuid(String value, String field) {
        if (value == null || value.length() != 36) {
            throw new IllegalArgumentException("Invalid " + field);
        }

        UUID id = UUID.fromString(value);
        if (!id.toString().equals(value)) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return id;
    }
}