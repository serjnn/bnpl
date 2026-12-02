package com.bnpl.common.kafka;

import com.bnpl.common.constants.KafkaTopics;
import org.apache.kafka.common.TopicPartition;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.kafka.support.serializer.DeserializationException;
import org.springframework.messaging.converter.MessageConversionException;

/**
 * Shared Spring Kafka DefaultErrorHandler routing exhausted or malformed records to {@code bnpl.dlq}.
 */
public final class BnplKafkaErrorHandling {

    private BnplKafkaErrorHandling() {}

    public static DefaultErrorHandler createErrorHandler(KafkaOperations<String, String> dlqTemplate,
                                                         long initialIntervalMs,
                                                         double multiplier,
                                                         long maxIntervalMs,
                                                         int maxRetries) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                dlqTemplate,
                (record, ex) -> new TopicPartition(KafkaTopics.DLQ, -1)
        );
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(maxRetries);
        backOff.setInitialInterval(initialIntervalMs);
        backOff.setMultiplier(multiplier);
        backOff.setMaxInterval(maxIntervalMs);

        DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer, backOff);
        errorHandler.addNotRetryableExceptions(
                IllegalArgumentException.class,
                DeserializationException.class,
                MessageConversionException.class
        );
        return errorHandler;
    }
}
