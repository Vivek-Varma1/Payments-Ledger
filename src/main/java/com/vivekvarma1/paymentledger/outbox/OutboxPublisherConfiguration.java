package com.vivekvarma1.paymentledger.outbox;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "app.outbox", name = "enabled", havingValue = "true")
public class OutboxPublisherConfiguration {

    @Bean
    OutboxPublisher outboxPublisher(
            JdbcTemplate jdbc,
            KafkaTemplate<String, String> kafka,
            @Value("${app.outbox.topic:ledger.events.v1}") String topic
    ) {
        return new OutboxPublisher(jdbc, kafka, topic);
    }
}