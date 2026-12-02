package com.bnpl.notification.config;

import com.bnpl.common.kafka.BnplKafkaErrorHandling;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;

@Configuration
public class NotificationKafkaConfig {

    @Bean
    public DefaultErrorHandler kafkaErrorHandler(
            KafkaTemplate<String, String> kafkaTemplate,
            @Value("${bnpl.kafka.retry.initial-interval-ms:1000}") long initialIntervalMs,
            @Value("${bnpl.kafka.retry.multiplier:4.0}") double multiplier,
            @Value("${bnpl.kafka.retry.max-interval-ms:16000}") long maxIntervalMs,
            @Value("${bnpl.kafka.retry.max-retries:3}") int maxRetries) {
        return BnplKafkaErrorHandling.createErrorHandler(
                kafkaTemplate, initialIntervalMs, multiplier, maxIntervalMs, maxRetries);
    }
}
