package com.bnpl.scoring.service;

import com.bnpl.scoring.config.ScoringProperties;
import com.bnpl.scoring.dto.BkiCreditReportDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class BkiReportCacheService {

    private static final Logger log = LoggerFactory.getLogger(BkiReportCacheService.class);
    private static final String CACHE_KEY_PREFIX = "bki:credit-report:";
    private static final String LOCK_KEY_PREFIX = "bki:lock:";
    private static final Duration LOCK_TTL = Duration.ofSeconds(5);

    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('get', KEYS[1]) == ARGV[1] then
                return redis.call('del', KEYS[1])
            end
            return 0
            """, Long.class);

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

    public static String passportKeyHash(UUID userId, String passportNumber) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String normalized = passportNumber == null ? "" : passportNumber.replaceAll("[\\s-]", "");
            byte[] digest = md.digest((userId + ":" + normalized).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    public Optional<BkiCreditReportDto> getCachedReport(UUID userId, String passportHashPrefix) {
        String key = CACHE_KEY_PREFIX + userId + ":" + passportHashPrefix;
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

    public void cacheReport(UUID userId, String passportHashPrefix, BkiCreditReportDto report) {
        String key = CACHE_KEY_PREFIX + userId + ":" + passportHashPrefix;
        try {
            String json = objectMapper.writeValueAsString(report);
            redisTemplate.opsForValue().set(key, json, Duration.ofHours(properties.bkiCacheTtlHours()));
        } catch (Exception e) {
            log.warn("Failed to cache BKI report for userId {}: {}", userId, e.getMessage());
        }
    }

    public String acquireFetchLock(UUID userId, String passportHashPrefix) {
        String lockKey = LOCK_KEY_PREFIX + userId + ":" + passportHashPrefix;
        String token = UUID.randomUUID().toString();
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(lockKey, token, LOCK_TTL);
            return Boolean.TRUE.equals(acquired) ? token : null;
        } catch (Exception e) {
            log.warn("BKI single-flight lock unavailable for userId {}: {}", userId, e.getMessage());
            return null;
        }
    }

    public void releaseFetchLock(UUID userId, String passportHashPrefix, String token) {
        if (token == null) {
            return;
        }
        String lockKey = LOCK_KEY_PREFIX + userId + ":" + passportHashPrefix;
        try {
            redisTemplate.execute(RELEASE_LOCK_SCRIPT, List.of(lockKey), token);
        } catch (Exception e) {
            log.warn("Failed to release BKI lock for userId {}: {}", userId, e.getMessage());
        }
    }
}
