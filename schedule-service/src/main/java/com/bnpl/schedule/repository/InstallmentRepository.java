package com.bnpl.schedule.repository;

import com.bnpl.common.enums.InstallmentStatus;
import com.bnpl.schedule.domain.InstallmentEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface InstallmentRepository extends JpaRepository<InstallmentEntity, UUID> {

    @Query("SELECT i FROM InstallmentEntity i JOIN FETCH i.schedule s WHERE i.id = :id")
    Optional<InstallmentEntity> findByIdWithSchedule(@Param("id") UUID id);

    boolean existsByScheduleIdAndStatusAndIdNot(UUID scheduleId, InstallmentStatus status, UUID excludedInstallmentId);

    @Query("SELECT i FROM InstallmentEntity i JOIN FETCH i.schedule s " +
           "WHERE i.status = com.bnpl.common.enums.InstallmentStatus.PENDING " +
           "AND i.dueDate <= :today " +
           "ORDER BY i.dueDate ASC, i.id ASC")
    List<InstallmentEntity> findFirstDueInstallments(@Param("today") LocalDate today, Pageable pageable);

    @Query("SELECT i FROM InstallmentEntity i JOIN FETCH i.schedule s " +
           "WHERE i.status = com.bnpl.common.enums.InstallmentStatus.PENDING " +
           "AND i.dueDate <= :today " +
           "AND (i.dueDate > :lastDueDate OR (i.dueDate = :lastDueDate AND i.id > :lastId)) " +
           "ORDER BY i.dueDate ASC, i.id ASC")
    List<InstallmentEntity> findNextDueInstallments(
            @Param("today") LocalDate today,
            @Param("lastDueDate") LocalDate lastDueDate,
            @Param("lastId") UUID lastId,
            Pageable pageable);

    @Query("SELECT i FROM InstallmentEntity i JOIN FETCH i.schedule s " +
           "WHERE i.status = com.bnpl.common.enums.InstallmentStatus.GRACE_PERIOD " +
           "AND i.nextRetryAt <= :now " +
           "ORDER BY i.nextRetryAt ASC, i.id ASC")
    List<InstallmentEntity> findFirstGraceRetryInstallments(@Param("now") Instant now, Pageable pageable);

    @Query("SELECT i FROM InstallmentEntity i JOIN FETCH i.schedule s " +
           "WHERE i.status = com.bnpl.common.enums.InstallmentStatus.GRACE_PERIOD " +
           "AND i.nextRetryAt <= :now " +
           "AND (i.nextRetryAt > :lastRetryAt OR (i.nextRetryAt = :lastRetryAt AND i.id > :lastId)) " +
           "ORDER BY i.nextRetryAt ASC, i.id ASC")
    List<InstallmentEntity> findNextGraceRetryInstallments(
            @Param("now") Instant now,
            @Param("lastRetryAt") Instant lastRetryAt,
            @Param("lastId") UUID lastId,
            Pageable pageable);

    @Query("SELECT i FROM InstallmentEntity i " +
           "WHERE i.status = com.bnpl.common.enums.InstallmentStatus.PROCESSING " +
           "AND i.processingStartedAt <= :staleBefore " +
           "ORDER BY i.processingStartedAt ASC, i.id ASC")
    List<InstallmentEntity> findFirstStuckProcessing(@Param("staleBefore") Instant staleBefore, Pageable pageable);

    @Query("SELECT i FROM InstallmentEntity i " +
           "WHERE i.status = com.bnpl.common.enums.InstallmentStatus.PROCESSING " +
           "AND i.processingStartedAt <= :staleBefore " +
           "AND (i.processingStartedAt > :lastStartedAt OR (i.processingStartedAt = :lastStartedAt AND i.id > :lastId)) " +
           "ORDER BY i.processingStartedAt ASC, i.id ASC")
    List<InstallmentEntity> findNextStuckProcessing(
            @Param("staleBefore") Instant staleBefore,
            @Param("lastStartedAt") Instant lastStartedAt,
            @Param("lastId") UUID lastId,
            Pageable pageable);
}
