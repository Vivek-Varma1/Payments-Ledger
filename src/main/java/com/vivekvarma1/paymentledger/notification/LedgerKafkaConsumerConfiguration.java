package com.vivekvarma1.paymentledger.notification;

import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import java.time.Duration;

@Configuration(proxyBeanMethods = false)
@EnableKafka
@ConditionalOnProperty(
        prefix = "app.outbox",
        name = "consumer-enabled",
        havingValue = "true"
)
public class LedgerKafkaConsumerConfiguration {

    @Bean
    ConcurrentKafkaListenerContainerFactory<String, String>
    ledgerKafkaListenerContainerFactory(
            ConsumerFactory<String, String> consumerFactory,
            KafkaTemplate<String, String> kafkaTemplate
    ) {
        var deadLetterPublisher = new DeadLetterPublishingRecoverer(
                kafkaTemplate,
                (record, exception) -> new TopicPartition(record.topic() + ".DLT", -1)
        );
        deadLetterPublisher.setFailIfSendResultIsError(true);
        deadLetterPublisher.setWaitForSendResultTimeout(Duration.ofSeconds(12));

        var errorHandler = new DefaultErrorHandler(
                deadLetterPublisher, new FixedBackOff(1_000L, 2L));
        errorHandler.addNotRetryableExceptions(IllegalArgumentException.class);

        var factory = new ConcurrentKafkaListenerContainerFactory<String, String>();
        factory.setConsumerFactory(consumerFactory);
        factory.setCommonErrorHandler(errorHandler);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.RECORD);
        return factory;
    }
}