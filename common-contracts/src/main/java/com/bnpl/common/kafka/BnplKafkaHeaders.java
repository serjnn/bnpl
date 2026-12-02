package com.bnpl.common.kafka;

import com.bnpl.common.web.CorrelationConstants;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

public final class BnplKafkaHeaders {

    public static final String CE_ID = "ce_id";
    public static final String CE_TYPE = "ce_type";
    public static final String CE_SPECVERSION = "ce_specversion";
    public static final String CE_SOURCE = "ce_source";
    public static final String CE_TIME = "ce_time";
    public static final String CE_SPECVERSION_VALUE = "1.0";

    private BnplKafkaHeaders() {}

    public static ProducerRecord<String, String> buildProducerRecord(String topic,
                                                                     String key,
                                                                     String payload,
                                                                     UUID eventId,
                                                                     String eventType,
                                                                     String source,
                                                                     Instant occurredAt,
                                                                     String correlationId) {
        ProducerRecord<String, String> record = new ProducerRecord<>(topic, key, payload);
        addHeader(record, CE_ID, eventId != null ? eventId.toString() : UUID.randomUUID().toString());
        addHeader(record, CE_TYPE, eventType);
        addHeader(record, CE_SPECVERSION, CE_SPECVERSION_VALUE);
        addHeader(record, CE_SOURCE, source);
        addHeader(record, CE_TIME, (occurredAt != null ? occurredAt : Instant.now()).toString());
        if (correlationId != null && !correlationId.isBlank()) {
            addHeader(record, CorrelationConstants.CORRELATION_ID_HEADER, correlationId);
        }
        return record;
    }

    private static void addHeader(ProducerRecord<String, String> record, String key, String value) {
        if (value != null) {
            record.headers().add(new RecordHeader(key, value.getBytes(StandardCharsets.UTF_8)));
        }
    }
}
