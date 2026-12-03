package com.vivekvarma1.paymentledger;

import com.vivekvarma1.paymentledger.outbox.OutboxPublisher;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@SpringBootTest(properties = {
        "spring.docker.compose.enabled=false",
        "app.outbox.enabled=false"
})
@Import(TestcontainersConfiguration.class)
class OutboxPublisherTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Mock
    private KafkaTemplate<String, String> kafka;

    @Captor
    private ArgumentCaptor<ProducerRecord<String, String>> records;

    @Test
    void retriesFailedSendWithTheSameEventIdAndMarksPublishedAfterAcknowledgment() {
        UUID eventId = UUID.randomUUID();
        UUID depositId = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO outbox_events (id, aggregate_id, event_type, payload)
                VALUES (?, ?, 'DEPOSIT_COMPLETED', CAST(? AS jsonb))
                """, eventId, depositId, "{\"amountPaise\":50000}");

        when(kafka.send(org.mockito.ArgumentMatchers.<ProducerRecord<String, String>>any()))
                .thenReturn(CompletableFuture.<SendResult<String, String>>failedFuture(
                        new IllegalStateException("Simulated Kafka failure")))
                .thenReturn(CompletableFuture.<SendResult<String, String>>completedFuture(null));

        var publisher = new OutboxPublisher(jdbc, kafka, "ledger.events.v1");

        publisher.publishPending();

        assertThat(jdbc.queryForObject("""
                SELECT published_at IS NULL AND claim_token IS NULL
                       AND available_at > statement_timestamp()
                FROM outbox_events WHERE id = ?
                """, Boolean.class, eventId)).isTrue();

        jdbc.update("""
                UPDATE outbox_events SET available_at = statement_timestamp()
                WHERE id = ?
                """, eventId);

        publisher.publishPending();
        publisher.publishPending();

        assertThat(jdbc.queryForObject("""
                SELECT published_at IS NOT NULL AND claim_token IS NULL
                FROM outbox_events WHERE id = ?
                """, Boolean.class, eventId)).isTrue();

        verify(kafka, times(2)).send(records.capture());
        List<ProducerRecord<String, String>> sends = records.getAllValues();

        for (ProducerRecord<String, String> send : sends) {
            assertThat(send.topic()).isEqualTo("ledger.events.v1");
            assertThat(send.key()).isEqualTo(depositId.toString());
            assertThat(new String(
                    send.headers().lastHeader("eventId").value(), StandardCharsets.UTF_8))
                    .isEqualTo(eventId.toString());
        }
    }
}