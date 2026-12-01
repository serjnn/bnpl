package com.bnpl.pii.repository;

import com.bnpl.pii.domain.CustomerProfileEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface CustomerProfileRepository extends JpaRepository<CustomerProfileEntity, UUID> {
    Optional<CustomerProfileEntity> findByPassportBlindHash(String passportBlindHash);

    Optional<CustomerProfileEntity> findBySnilsBlindHash(String snilsBlindHash);
}
