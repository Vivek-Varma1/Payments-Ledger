package com.vivekvarma1.paymentledger;

import com.vivekvarma1.paymentledger.deposit.service.DepositService;
import com.vivekvarma1.paymentledger.outbox.OutboxPublisher;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
@SpringBootTest(properties = {
        "spring.docker.compose.enabled=false",
        "app.razorpay.enabled=false",
        "app.razorpay.webhook.enabled=false",
        "app.outbox.enabled=false",
        "app.outbox.consumer-enabled=true",
        "app.outbox.topic=ledger.events.v1"
})
@Import(KafkaLedgerIntegrationTest.TopicConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class KafkaLedgerIntegrationTest {

    private static final String TOPIC = "ledger.events.v1";
    private static final String DLT = TOPIC + ".DLT";
    private static final String GROUP_ID = "deposit-notifications-v1";

    @Container
    static final PostgreSQLContainer postgres =
            new PostgreSQLContainer("postgres:17");

    @Container
    static final KafkaContainer kafka =
            new KafkaContainer("apache/kafka-native:3.8.0");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);

        registry.add("spring.kafka.bootstrap-servers",
                kafka::getBootstrapServers);
    }

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DepositService depositService;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Test
    void publishesDepositDeduplicatesReplayAndRoutesInvalidEventToDlt()
            throws Exception {

        UUID userId = UUID.randomUUID();
        UUID walletId = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO app_users (id, email, created_at)
                VALUES (?, ?, CURRENT_TIMESTAMP)
                """, userId, userId + "@example.test");

        jdbc.update("""
                INSERT INTO accounts
                    (id, account_type, user_id, currency, status, created_at)
                VALUES (?, 'WALLET', ?, 'INR', 'ACTIVE', CURRENT_TIMESTAMP)
                """, walletId, userId);

        // Create and complete a ₹500 deposit.
        var deposit = depositService.reserve(
                userId, walletId, "kafka-integration-test", 50_000);

        String orderId = "order_" + deposit.id();
        String paymentId = "pay_" + deposit.id();

        depositService.attachOrder(deposit.id(), orderId);

        depositService.completeVerifiedCapture(
                orderId, paymentId, "INR", 50_000);

        UUID eventId = jdbc.queryForObject("""
                SELECT id
                FROM outbox_events
                WHERE aggregate_id = ?
                  AND event_type = 'DEPOSIT_COMPLETED'
                """, UUID.class, deposit.id());

        String payload = jdbc.queryForObject("""
                SELECT payload::text
                FROM outbox_events
                WHERE id = ?
                """, String.class, eventId);

        // Publish the actual transactional outbox event.
        OutboxPublisher publisher =
                new OutboxPublisher(jdbc, kafkaTemplate, TOPIC);

        publisher.publishPending();

        assertThat(jdbc.queryForObject("""
                SELECT published_at IS NOT NULL
                FROM outbox_events
                WHERE id = ?
                """, Boolean.class, eventId)).isTrue();

        // Send the same event again to simulate duplicate delivery.
        ProducerRecord<String, String> duplicate =
                createEvent(deposit.id(), eventId.toString(), payload);

        kafkaTemplate.send(duplicate).get(20, TimeUnit.SECONDS);

        // A malformed event should reach the dead-letter topic.
        ProducerRecord<String, String> invalid =
                createEvent(deposit.id(), "invalid-event-id", payload);

        long invalidOffset = kafkaTemplate.send(invalid)
                .get(20, TimeUnit.SECONDS)
                .getRecordMetadata()
                .offset();

        // Confirm Kafka actually delivered the invalid event to the DLT.
        ConsumerRecord<String, String> deadLetter =
                readDeadLetter();

        assertThat(deadLetter.key())
                .isEqualTo(deposit.id().toString());

        assertThat(new String(
                deadLetter.headers().lastHeader("eventId").value(),
                StandardCharsets.UTF_8
        )).isEqualTo("invalid-event-id");

        // Wait until the main listener commits progress past the invalid event.
        try (Admin admin = Admin.create(Map.of(
                "bootstrap.servers", kafka.getBootstrapServers()
        ))) {
            await()
                    .atMost(Duration.ofSeconds(30))
                    .untilAsserted(() -> {
                        var offsets = admin
                                .listConsumerGroupOffsets(GROUP_ID)
                                .partitionsToOffsetAndMetadata()
                                .get(5, TimeUnit.SECONDS);

                        var committed = offsets.get(
                                new TopicPartition(TOPIC, 0));

                        assertThat(committed).isNotNull();

                        assertThat(committed.offset())
                                .isGreaterThanOrEqualTo(invalidOffset + 1);
                    });
        }

        // The original event and its duplicate must produce one notification.
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM deposit_notifications
                WHERE deposit_id = ?
                """, Long.class, deposit.id())).isEqualTo(1L);

        assertThat(jdbc.queryForObject("""
                SELECT amount_paise
                FROM deposit_notifications
                WHERE event_id = ?
                """, Long.class, eventId)).isEqualTo(50_000L);
    }

    private ProducerRecord<String, String> createEvent(
            UUID depositId,
            String eventId,
            String payload
    ) {
        ProducerRecord<String, String> record =
                new ProducerRecord<>(
                        TOPIC, 0, depositId.toString(), payload);

        record.headers().add(
                "eventId", eventId.getBytes(StandardCharsets.UTF_8));

        record.headers().add(
                "eventType",
                "DEPOSIT_COMPLETED".getBytes(StandardCharsets.UTF_8));

        return record;
    }

    private ConsumerRecord<String, String> readDeadLetter() {
        Map<String, Object> properties = Map.of(
                "bootstrap.servers", kafka.getBootstrapServers(),
                "enable.auto.commit", false,
                "key.deserializer", StringDeserializer.class,
                "value.deserializer", StringDeserializer.class
        );

        try (KafkaConsumer<String, String> consumer =
                     new KafkaConsumer<>(properties)) {

            TopicPartition partition = new TopicPartition(DLT, 0);

            consumer.assign(List.of(partition));
            consumer.seekToBeginning(List.of(partition));

            long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(30);

            while (System.nanoTime() < deadline) {
                var records = consumer.poll(Duration.ofMillis(500));

                for (ConsumerRecord<String, String> record : records) {
                    return record;
                }
            }
        }

        throw new AssertionError(
                "Expected a dead-letter message within 30 seconds");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TopicConfiguration {

        @Bean
        NewTopic ledgerEventsTopic() {
            return new NewTopic(TOPIC, 1, (short) 1);
        }

        @Bean
        NewTopic ledgerDeadLetterTopic() {
            return new NewTopic(DLT, 1, (short) 1);
        }
    }
}