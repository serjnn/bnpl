package com.bnpl.bki.repository;

import com.bnpl.bki.domain.BkiExportQueueEntity;
import com.bnpl.bki.domain.ExportStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface BkiExportQueueRepository extends JpaRepository<BkiExportQueueEntity, UUID> {

    @Query("SELECT e FROM BkiExportQueueEntity e WHERE e.status = :status ORDER BY e.id ASC")
    List<BkiExportQueueEntity> findFirstPendingBatch(@Param("status") ExportStatus status, Pageable pageable);

    @Query("SELECT e FROM BkiExportQueueEntity e WHERE e.status = :status AND e.id > :lastSeenId ORDER BY e.id ASC")
    List<BkiExportQueueEntity> findNextPendingBatch(@Param("status") ExportStatus status,
                                                    @Param("lastSeenId") UUID lastSeenId,
                                                    Pageable pageable);

    List<BkiExportQueueEntity> findAllByOrderByCreatedAtDesc();
}
