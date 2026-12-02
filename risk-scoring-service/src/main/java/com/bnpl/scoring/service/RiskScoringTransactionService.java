package com.bnpl.scoring.service;

import com.bnpl.scoring.domain.CardStopListEntity;
import com.bnpl.scoring.domain.CustomerExposureEntity;
import com.bnpl.scoring.domain.ScoringDecisionEntity;
import com.bnpl.scoring.dto.StopListRequest;
import com.bnpl.scoring.dto.StopListResponse;
import com.bnpl.scoring.repository.CardStopListRepository;
import com.bnpl.scoring.repository.CustomerExposureRepository;
import com.bnpl.scoring.repository.ProcessedEventRepository;
import com.bnpl.scoring.repository.ScoringDecisionRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class RiskScoringTransactionService {

    private final ScoringDecisionRepository decisionRepository;
    private final CardStopListRepository stopListRepository;
    private final CustomerExposureRepository exposureRepository;
    private final ProcessedEventRepository processedEventRepository;
    private final Clock clock;

    public RiskScoringTransactionService(ScoringDecisionRepository decisionRepository,
                                         CardStopListRepository stopListRepository,
                                         CustomerExposureRepository exposureRepository,
                                         ProcessedEventRepository processedEventRepository,
                                         Clock clock) {
        this.decisionRepository = decisionRepository;
        this.stopListRepository = stopListRepository;
        this.exposureRepository = exposureRepository;
        this.processedEventRepository = processedEventRepository;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Optional<ScoringDecisionEntity> findExistingDecision(UUID orderId) {
        return decisionRepository.findByOrderId(orderId);
    }

    @Transactional(readOnly = true)
    public Optional<CardStopListEntity> findActiveStopListEntry(String cardBlindHash) {
        return stopListRepository.findByCardBlindHashAndActiveTrue(cardBlindHash);
    }

    @Transactional(readOnly = true)
    public BigDecimal getActiveExposure(UUID userId) {
        return exposureRepository.findById(userId)
                .map(CustomerExposureEntity::getActiveExposure)
                .orElse(BigDecimal.ZERO);
    }

    @Transactional
    public void applyExposureEvent(UUID eventId, UUID userId, BigDecimal delta) {
        Instant now = Instant.now(clock);
        if (processedEventRepository.claimEvent(eventId, now) == 0) {
            return;
        }
        if (delta != null && delta.compareTo(BigDecimal.ZERO) != 0) {
            exposureRepository.adjustExposure(userId, delta, now);
        }
    }

    @Transactional
    public void recordExposureEventHandled(UUID eventId) {
        processedEventRepository.claimEvent(eventId, Instant.now(clock));
    }

    @Transactional
    public CardStopListEntity addToStopList(StopListRequest request) {
        Instant now = Instant.now(clock);
        Optional<CardStopListEntity> existing = stopListRepository.findById(request.cardBlindHash());
        if (existing.isPresent()) {
            CardStopListEntity entity = existing.get();
            entity.reactivate(request.reason(), now);
            return stopListRepository.save(entity);
        }
        return stopListRepository.save(new CardStopListEntity(request.cardBlindHash(), request.reason(), now));
    }

    @Transactional
    public void removeFromStopList(String cardBlindHash) {
        CardStopListEntity entity = stopListRepository.findByCardBlindHashAndActiveTrue(cardBlindHash)
                .orElseThrow(() -> new StopListEntryNotFoundException(
                        "Active stop-list entry not found for cardBlindHash"));
        entity.deactivate(Instant.now(clock));
        stopListRepository.save(entity);
    }

    @Transactional(readOnly = true)
    public List<StopListResponse> listActiveStopList(Instant lastCreatedAt, String lastHash, int limit) {
        int clamped = Math.max(1, Math.min(limit, 200));
        PageRequest page = PageRequest.of(0, clamped);
        List<CardStopListEntity> entries = (lastCreatedAt == null || lastHash == null || lastHash.isBlank())
                ? stopListRepository.findFirstActivePage(page)
                : stopListRepository.findNextActivePage(lastCreatedAt, lastHash, page);
        return entries.stream().map(RiskScoringTransactionService::toStopListResponse).toList();
    }

    @Transactional
    public ScoringDecisionEntity saveDecision(ScoringDecisionEntity entity) {
        return decisionRepository.save(entity);
    }

    public static StopListResponse toStopListResponse(CardStopListEntity entity) {
        return new StopListResponse(
                entity.getCardBlindHash(),
                entity.getReason(),
                entity.isActive(),
                entity.getCreatedAt(),
                entity.getUpdatedAt()
        );
    }
}
