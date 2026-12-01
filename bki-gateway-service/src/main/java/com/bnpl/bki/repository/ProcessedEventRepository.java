package com.bnpl.bki.repository;

import com.bnpl.bki.domain.ProcessedEventEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.UUID;

@Repository
public interface ProcessedEventRepository extends JpaRepository<ProcessedEventEntity, UUID> {

    // FINTECH-CRITICAL: Atomic Inbox deduplication claim via ON CONFLICT DO NOTHING ensures
    // exactly-once 218-FZ BKI export queuing despite Kafka at-least-once delivery.
    @Modifying
    @Query(value = "INSERT INTO bki_schema.processed_events (event_id, processed_at) " +
                   "VALUES (:eventId, :processedAt) ON CONFLICT (event_id) DO NOTHING",
           nativeQuery = true)
    int claimEvent(@Param("eventId") UUID eventId, @Param("processedAt") Instant processedAt);
}
