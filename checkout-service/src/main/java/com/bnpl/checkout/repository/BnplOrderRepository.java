package com.bnpl.checkout.repository;

import com.bnpl.checkout.domain.BnplOrderEntity;
import com.bnpl.common.enums.OrderStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface BnplOrderRepository extends JpaRepository<BnplOrderEntity, UUID> {
    Optional<BnplOrderEntity> findByMerchantOrderId(String merchantOrderId);

    @Modifying
    @Query(value = "INSERT INTO checkout_schema.bnpl_orders "
            + "(id, merchant_order_id, user_id, total_amount, currency, request_hash, status, version, created_at, updated_at) "
            + "VALUES (:id, :merchantOrderId, :userId, :totalAmount, :currency, :requestHash, 'PAYMENT_PROCESSING', 0, :now, :now) "
            + "ON CONFLICT (merchant_order_id) DO NOTHING",
            nativeQuery = true)
    int claimOrderIfAbsent(@Param("id") UUID id,
                           @Param("merchantOrderId") String merchantOrderId,
                           @Param("userId") UUID userId,
                           @Param("totalAmount") BigDecimal totalAmount,
                           @Param("currency") String currency,
                           @Param("requestHash") String requestHash,
                           @Param("now") Instant now);

    @Query("SELECT o FROM BnplOrderEntity o WHERE o.status = :status ORDER BY o.createdAt ASC, o.id ASC")
    List<BnplOrderEntity> findFirstBatchByStatus(@Param("status") OrderStatus status, Pageable pageable);

    @Query("SELECT o FROM BnplOrderEntity o " +
           "WHERE o.status = :status " +
           "AND (o.createdAt > :lastCreatedAt OR (o.createdAt = :lastCreatedAt AND o.id > :lastId)) " +
           "ORDER BY o.createdAt ASC, o.id ASC")
    List<BnplOrderEntity> findNextBatchByStatus(
            @Param("status") OrderStatus status,
            @Param("lastCreatedAt") Instant lastCreatedAt,
            @Param("lastId") UUID lastId,
            Pageable pageable);
}
