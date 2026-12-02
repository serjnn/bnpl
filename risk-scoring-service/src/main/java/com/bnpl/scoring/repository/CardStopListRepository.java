package com.bnpl.scoring.repository;

import com.bnpl.scoring.domain.CardStopListEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface CardStopListRepository extends JpaRepository<CardStopListEntity, String> {

    Optional<CardStopListEntity> findByCardBlindHashAndActiveTrue(String cardBlindHash);

    @Query("SELECT c FROM CardStopListEntity c WHERE c.active = true ORDER BY c.createdAt DESC, c.cardBlindHash DESC")
    List<CardStopListEntity> findFirstActivePage(Pageable pageable);

    @Query("SELECT c FROM CardStopListEntity c " +
           "WHERE c.active = true " +
           "AND (c.createdAt < :lastCreatedAt OR (c.createdAt = :lastCreatedAt AND c.cardBlindHash < :lastHash)) " +
           "ORDER BY c.createdAt DESC, c.cardBlindHash DESC")
    List<CardStopListEntity> findNextActivePage(@Param("lastCreatedAt") Instant lastCreatedAt,
                                                @Param("lastHash") String lastHash,
                                                Pageable pageable);
}
