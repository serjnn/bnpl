package com.bnpl.payment.repository;

import com.bnpl.payment.domain.PaymentMethodEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.UUID;

@Repository
public interface PaymentMethodRepository extends JpaRepository<PaymentMethodEntity, String> {

    @Modifying
    @Query(value = "INSERT INTO payment_schema.payment_methods (card_token, user_id, card_mask, card_blind_hash, created_at) "
            + "VALUES (:cardToken, :userId, :cardMask, :cardBlindHash, :createdAt) "
            + "ON CONFLICT (card_token) DO NOTHING", nativeQuery = true)
    int insertIfAbsent(@Param("cardToken") String cardToken,
                       @Param("userId") UUID userId,
                       @Param("cardMask") String cardMask,
                       @Param("cardBlindHash") String cardBlindHash,
                       @Param("createdAt") Instant createdAt);
}
