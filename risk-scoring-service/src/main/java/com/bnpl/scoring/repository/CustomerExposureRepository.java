package com.bnpl.scoring.repository;

import com.bnpl.scoring.domain.CustomerExposureEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Repository
public interface CustomerExposureRepository extends JpaRepository<CustomerExposureEntity, UUID> {

    @Modifying
    @Query(value = """
            INSERT INTO scoring_schema.customer_exposure (user_id, active_exposure, updated_at)
            VALUES (:userId, GREATEST(0, :delta), :now)
            ON CONFLICT (user_id) DO UPDATE
            SET active_exposure = GREATEST(0, scoring_schema.customer_exposure.active_exposure + :delta),
                updated_at = :now
            """, nativeQuery = true)
    void adjustExposure(@Param("userId") UUID userId, @Param("delta") BigDecimal delta, @Param("now") Instant now);
}
