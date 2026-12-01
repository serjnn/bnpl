package com.bnpl.scoring.service;

import com.bnpl.scoring.config.ScoringProperties;
import com.bnpl.scoring.dto.BkiCreditReportDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

@Service
public class BkiReportCacheService {

    private static final Logger log = LoggerFactory.getLogger(BkiReportCacheService.class);
    private static final String CACHE_KEY_PREFIX = "bki:credit-report:";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final ScoringProperties properties;

    public BkiReportCacheService(StringRedisTemplate redisTemplate,
                                 ObjectMapper objectMapper,
                                 ScoringProperties properties) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    public Optional<BkiCreditReportDto> getCachedReport(UUID userId) {
        // FINTECH-CRITICAL: Paid API Protection — serve cached BKI credit reports from Redis (24h TTL)
        // so repeated checkout clicks never trigger duplicate paid credit bureau API charges.
        String key = CACHE_KEY_PREFIX + userId;
        try {
            String json = redisTemplate.opsForValue().get(key);
            if (json == null || json.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(json, BkiCreditReportDto.class));
        } catch (Exception e) {
            log.warn("Failed to read BKI cache for userId {}: {}", userId, e.getMessage());
            return Optional.empty();
        }
    }

    public void cacheReport(UUID userId, BkiCreditReportDto report) {
        String key = CACHE_KEY_PREFIX + userId;
        try {
            String json = objectMapper.writeValueAsString(report);
            redisTemplate.opsForValue().set(key, json, Duration.ofHours(properties.bkiCacheTtlHours()));
        } catch (Exception e) {
            log.warn("Failed to cache BKI report for userId {}: {}", userId, e.getMessage());
        }
    }
}
