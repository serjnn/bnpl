package com.bnpl.bki.service;

import com.bnpl.bki.config.BkiProperties;
import com.bnpl.bki.domain.BkiEventType;
import com.bnpl.bki.domain.BkiExportQueueEntity;
import com.bnpl.bki.domain.ExportStatus;
import com.bnpl.bki.dto.BkiQueueItemResponse;
import com.bnpl.bki.repository.BkiExportQueueRepository;
import com.bnpl.bki.repository.ProcessedEventRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class BkiQueueTransactionService {

    private static final Logger log = LoggerFactory.getLogger(BkiQueueTransactionService.class);

    private final BkiExportQueueRepository queueRepository;
    private final ProcessedEventRepository processedEventRepository;
    private final ObjectMapper objectMapper;
    private final BkiProperties properties;
    private final Clock clock;

    public BkiQueueTransactionService(BkiExportQueueRepository queueRepository,
                                      ProcessedEventRepository processedEventRepository,
                                      ObjectMapper objectMapper,
                                      BkiProperties properties,
                                      Clock clock) {
        this.queueRepository = queueRepository;
        this.processedEventRepository = processedEventRepository;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Atomically deduplicates eventId and enqueues a 218-FZ BKI export record.
     */
    @Transactional
    public BkiExportQueueEntity enqueueEvent(UUID eventId,
                                             UUID contractId,
                                             UUID userId,
                                             BkiEventType eventType,
                                             Object payloadObject) {
        Instant now = Instant.now(clock);
        if (processedEventRepository.claimEvent(eventId, now) == 0) {
            log.info("Skipping duplicate BKI event {} ({}) for contract {}", eventId, eventType, contractId);
            return null;
        }

        try {
            String payloadJson = objectMapper.writeValueAsString(payloadObject);
            BkiExportQueueEntity entity = new BkiExportQueueEntity(
                    UUID.randomUUID(),
                    contractId,
                    userId,
                    eventType,
                    payloadJson,
                    ExportStatus.PENDING,
                    now
            );
            return queueRepository.save(entity);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize BKI queue payload", e);
        }
    }

    @Transactional(readOnly = true)
    public List<BkiExportQueueEntity> fetchDuePendingBatch(UUID lastSeenId, Instant now, int batchSize) {
        PageRequest pageRequest = PageRequest.of(0, batchSize);
        return (lastSeenId == null)
                ? queueRepository.findFirstDuePendingBatch(ExportStatus.PENDING, now, pageRequest)
                : queueRepository.findNextDuePendingBatch(ExportStatus.PENDING, now, lastSeenId, pageRequest);
    }

    @Transactional
    public void markExported(UUID queueItemId, UUID exportBatchId, String gostDigest, Instant exportedAt) {
        queueRepository.findById(queueItemId).ifPresent(item -> {
            item.markExported(exportBatchId, gostDigest, exportedAt);
            queueRepository.saveAndFlush(item);
        });
    }

    @Transactional
    public void recordExportFailure(UUID queueItemId, String errorMessage) {
        Instant now = Instant.now(clock);
        queueRepository.findById(queueItemId).ifPresent(item -> {
            item.recordExportFailure(errorMessage, now, properties.maxRetries(), properties.retryBaseSeconds());
            queueRepository.saveAndFlush(item);
        });
    }

    @Transactional(readOnly = true)
    public List<BkiQueueItemResponse> listQueue(ExportStatus status,
                                                Instant lastCreatedAt,
                                                UUID lastId,
                                                int limit) {
        int clampedLimit = Math.max(1, Math.min(limit, 200));
        PageRequest page = PageRequest.of(0, clampedLimit);
        List<BkiExportQueueEntity> rows;
        if (status == null) {
            rows = (lastCreatedAt == null || lastId == null)
                    ? queueRepository.findFirstQueuePage(page)
                    : queueRepository.findNextQueuePage(lastCreatedAt, lastId, page);
        } else {
            rows = (lastCreatedAt == null || lastId == null)
                    ? queueRepository.findFirstQueuePageByStatus(status, page)
                    : queueRepository.findNextQueuePageByStatus(status, lastCreatedAt, lastId, page);
        }
        return rows.stream().map(BkiQueueTransactionService::toResponse).toList();
    }

    private static BkiQueueItemResponse toResponse(BkiExportQueueEntity e) {
        return new BkiQueueItemResponse(
                e.getId(),
                e.getContractId(),
                e.getUserId(),
                e.getEventType(),
                e.getStatus(),
                e.getRetryCount(),
                e.getNextAttemptAt(),
                e.getExportBatchId(),
                e.getGostDigest(),
                e.getExportedAt(),
                e.getCreatedAt()
        );
    }
}
