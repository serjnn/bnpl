package com.bnpl.scoring.service;

import com.bnpl.scoring.domain.CardStopListEntity;
import com.bnpl.scoring.domain.ScoringDecisionEntity;
import com.bnpl.scoring.dto.StopListRequest;
import com.bnpl.scoring.repository.CardStopListRepository;
import com.bnpl.scoring.repository.ScoringDecisionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
public class RiskScoringTransactionService {

    private final ScoringDecisionRepository decisionRepository;
    private final CardStopListRepository stopListRepository;

    public RiskScoringTransactionService(ScoringDecisionRepository decisionRepository,
                                         CardStopListRepository stopListRepository) {
        this.decisionRepository = decisionRepository;
        this.stopListRepository = stopListRepository;
    }

    @Transactional(readOnly = true)
    public Optional<ScoringDecisionEntity> findExistingDecision(UUID orderId) {
        return decisionRepository.findByOrderId(orderId);
    }

    @Transactional(readOnly = true)
    public Optional<CardStopListEntity> findStopListEntry(String cardBlindHash) {
        return stopListRepository.findById(cardBlindHash);
    }

    @Transactional
    public CardStopListEntity addToStopList(StopListRequest request) {
        return stopListRepository.findById(request.cardBlindHash())
                .orElseGet(() -> stopListRepository.save(
                        new CardStopListEntity(request.cardBlindHash(), request.reason(), Instant.now())));
    }

    @Transactional
    public ScoringDecisionEntity saveDecision(ScoringDecisionEntity entity) {
        return decisionRepository.save(entity);
    }
}
