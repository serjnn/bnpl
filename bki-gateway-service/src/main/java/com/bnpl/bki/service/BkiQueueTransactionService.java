package com.bnpl.bki.service;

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
    private final Clock clock;

    public BkiQueueTransactionService(BkiExportQueueRepository queueRepository,
                                      ProcessedEventRepository processedEventRepository,
                                      ObjectMapper objectMapper,
                                      Clock clock) {
        this.queueRepository = queueRepository;
        this.processedEventRepository = processedEventRepository;
        this.objectMapper = objectMapper;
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
        // FINTECH-CRITICAL: Inbox / Idempotent Consumption — claimEvent prevents duplicate BKI
        // credit-history submissions if Kafka redelivers a contract event.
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
    public List<BkiExportQueueEntity> fetchPendingBatch(UUID lastSeenId, int batchSize) {
        PageRequest pageRequest = PageRequest.of(0, batchSize);
        return (lastSeenId == null)
                ? queueRepository.findFirstPendingBatch(ExportStatus.PENDING, pageRequest)
                : queueRepository.findNextPendingBatch(ExportStatus.PENDING, lastSeenId, pageRequest);
    }

    @Transactional
    public void markExported(UUID queueItemId) {
        queueRepository.findById(queueItemId).ifPresent(item -> {
            item.markExported();
            queueRepository.saveAndFlush(item);
        });
    }

    @Transactional
    public void markFailed(UUID queueItemId) {
        queueRepository.findById(queueItemId).ifPresent(item -> {
            item.markFailed();
            queueRepository.saveAndFlush(item);
        });
    }

    @Transactional(readOnly = true)
    public List<BkiQueueItemResponse> listQueue() {
        return queueRepository.findAllByOrderByCreatedAtDesc().stream()
                .map(e -> new BkiQueueItemResponse(
                        e.getId(),
                        e.getContractId(),
                        e.getUserId(),
                        e.getEventType(),
                        e.getStatus(),
                        e.getCreatedAt()
                ))
                .toList();
    }
}
