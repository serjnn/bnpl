package com.bnpl.payment.repository;

import com.bnpl.payment.domain.PaymentIntentEntity;
import com.bnpl.payment.dto.SettledOrderSummary;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PaymentIntentRepository extends JpaRepository<PaymentIntentEntity, UUID> {
    Optional<PaymentIntentEntity> findByIdempotencyKey(String idempotencyKey);

    Optional<PaymentIntentEntity> findFirstByCardTokenOrderByCreatedAtDesc(String cardToken);

    @Query("SELECT new com.bnpl.payment.dto.SettledOrderSummary(p.orderId, SUM(p.amount), COUNT(p.id)) " +
           "FROM PaymentIntentEntity p " +
           "WHERE p.status = com.bnpl.common.enums.PaymentStatus.SUCCEEDED " +
           "GROUP BY p.orderId " +
           "ORDER BY p.orderId ASC")
    List<SettledOrderSummary> findFirstSettledOrderBatch(Pageable pageable);

    @Query("SELECT new com.bnpl.payment.dto.SettledOrderSummary(p.orderId, SUM(p.amount), COUNT(p.id)) " +
           "FROM PaymentIntentEntity p " +
           "WHERE p.status = com.bnpl.common.enums.PaymentStatus.SUCCEEDED " +
           "AND p.orderId > :lastSeenOrderId " +
           "GROUP BY p.orderId " +
           "ORDER BY p.orderId ASC")
    List<SettledOrderSummary> findNextSettledOrderBatch(@Param("lastSeenOrderId") UUID lastSeenOrderId, Pageable pageable);

    @Query("SELECT new com.bnpl.payment.dto.SettledOrderSummary(p.orderId, SUM(p.amount), COUNT(p.id)) " +
           "FROM PaymentIntentEntity p " +
           "WHERE p.status = com.bnpl.common.enums.PaymentStatus.SUCCEEDED " +
           "AND COALESCE(p.settledAt, p.createdAt) <= :asOf " +
           "GROUP BY p.orderId " +
           "ORDER BY p.orderId ASC")
    List<SettledOrderSummary> findFirstSettledOrderBatchAsOf(@Param("asOf") Instant asOf, Pageable pageable);

    @Query("SELECT new com.bnpl.payment.dto.SettledOrderSummary(p.orderId, SUM(p.amount), COUNT(p.id)) " +
           "FROM PaymentIntentEntity p " +
           "WHERE p.status = com.bnpl.common.enums.PaymentStatus.SUCCEEDED " +
           "AND COALESCE(p.settledAt, p.createdAt) <= :asOf " +
           "AND p.orderId > :lastSeenOrderId " +
           "GROUP BY p.orderId " +
           "ORDER BY p.orderId ASC")
    List<SettledOrderSummary> findNextSettledOrderBatchAsOf(
            @Param("asOf") Instant asOf,
            @Param("lastSeenOrderId") UUID lastSeenOrderId,
            Pageable pageable);

    @Query("SELECT new com.bnpl.payment.dto.SettledOrderSummary(p.orderId, SUM(p.amount), COUNT(p.id)) " +
           "FROM PaymentIntentEntity p " +
           "WHERE p.status = com.bnpl.common.enums.PaymentStatus.SUCCEEDED " +
           "AND COALESCE(p.settledAt, p.createdAt) <= :asOf " +
           "AND p.orderId IN :orderIds " +
           "GROUP BY p.orderId")
    List<SettledOrderSummary> findSettledOrderSummariesByOrderIdsAsOf(
            @Param("orderIds") List<UUID> orderIds,
            @Param("asOf") Instant asOf);
}
