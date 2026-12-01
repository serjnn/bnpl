package com.bnpl.scoring.repository;

import com.bnpl.scoring.domain.CardStopListEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface CardStopListRepository extends JpaRepository<CardStopListEntity, String> {
}
