package com.vivekvarma1.paymentledger.outbox;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final int MAX_EVENTS_PER_POLL = 20;

    private final JdbcTemplate jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final String topic;

    public OutboxPublisher(JdbcTemplate jdbc, KafkaTemplate<String, String> kafka, String topic) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.topic = topic;
    }

    @Scheduled(fixedDelayString = "${app.outbox.poll-delay-ms:1000}")
    public void publishPending() {
        for (int i = 0; i < MAX_EVENTS_PER_POLL; i++) {
            UUID claimToken = UUID.randomUUID();
            Event event = claimNext(claimToken);
            if (event == null) {
                return;
            }

            ProducerRecord<String, String> record = new ProducerRecord<>(
                    topic, event.aggregateId().toString(), event.payload());

            record.headers().add(
                    "eventId", event.id().toString().getBytes(StandardCharsets.UTF_8));
            record.headers().add(
                    "eventType", event.type().getBytes(StandardCharsets.UTF_8));

            try {
                kafka.send(record).get(12, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return;
            } catch (ExecutionException | TimeoutException | RuntimeException exception) {
                retryLater(event.id(), claimToken);
                log.warn("Outbox event {} will be retried after {}",
                        event.id(), exception.getClass().getSimpleName());
                return;
            }

            int updated = jdbc.update("""
                    UPDATE outbox_events
                    SET published_at = statement_timestamp(), claim_token = NULL
                    WHERE id = ? AND claim_token = ? AND published_at IS NULL
                    """, event.id(), claimToken);

            if (updated == 0) {
                log.warn("Outbox event {} was acknowledged after its claim was lost", event.id());
            }
        }
    }

    private Event claimNext(UUID claimToken) {
        return jdbc.query("""
                WITH candidate AS (
                    SELECT id
                    FROM outbox_events
                    WHERE published_at IS NULL
                      AND available_at <= statement_timestamp()
                    ORDER BY available_at, id
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE outbox_events AS event
                SET claim_token = ?,
                    available_at = statement_timestamp() + INTERVAL '60 seconds'
                FROM candidate
                WHERE event.id = candidate.id
                RETURNING event.id, event.aggregate_id, event.event_type,
                          event.payload::text AS payload
                """, (rs, rowNum) -> new Event(
                rs.getObject("id", UUID.class),
                rs.getObject("aggregate_id", UUID.class),
                rs.getString("event_type"),
                rs.getString("payload")
        ), claimToken).stream().findFirst().orElse(null);
    }

    private void retryLater(UUID eventId, UUID claimToken) {
        jdbc.update("""
                UPDATE outbox_events
                SET available_at = statement_timestamp() + INTERVAL '15 seconds',
                    claim_token = NULL
                WHERE id = ? AND claim_token = ? AND published_at IS NULL
                """, eventId, claimToken);
    }

    private record Event(UUID id, UUID aggregateId, String type, String payload) {
    }
}