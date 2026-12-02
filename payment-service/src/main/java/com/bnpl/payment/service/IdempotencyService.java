package com.bnpl.payment.service;

import com.bnpl.common.enums.PaymentStatus;
import com.bnpl.payment.dto.ChargeResponse;
import com.bnpl.payment.exception.IdempotencyLockUnavailableException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class IdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);
    private static final String LOCK_PREFIX = "idempotency:lock:";
    private static final String RESPONSE_PREFIX = "idempotency:response:";
    private static final Duration LOCK_TTL = Duration.ofMinutes(5);
    private static final Duration RESPONSE_TTL = Duration.ofHours(24);

    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    public record CachedPaymentEntry(String requestHash, ChargeResponse response) {}

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public IdempotencyService(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    /**
     * Atomically acquires an owned Redis distributed lock. Fails CLOSED (throws 503) if Redis is unavailable.
     */
    public Optional<String> acquireLock(String idempotencyKey) {
        String lockToken = UUID.randomUUID().toString();
        try {
            Boolean acquired = redisTemplate.opsForValue()
                    .setIfAbsent(LOCK_PREFIX + idempotencyKey, lockToken, LOCK_TTL);
            return Boolean.TRUE.equals(acquired) ? Optional.of(lockToken) : Optional.empty();
        } catch (Exception e) {
            log.error("Redis unavailable while acquiring idempotency lock for key {}: {}",
                    idempotencyKey, e.getMessage());
            throw new IdempotencyLockUnavailableException("Idempotency lock service unavailable", e);
        }
    }

    /**
     * Atomically releases the lock ONLY if the caller still owns {@code lockToken} via Redis Lua script.
     */
    public void releaseLock(String idempotencyKey, String lockToken) {
        if (lockToken == null || lockToken.isBlank()) {
            return;
        }
        try {
            redisTemplate.execute(UNLOCK_SCRIPT, List.of(LOCK_PREFIX + idempotencyKey), lockToken);
        } catch (Exception e) {
            log.warn("Failed to release Redis lock for key {}: {}", idempotencyKey, e.getMessage());
        }
    }

    /**
     * Caches ONLY terminal payment responses (SUCCEEDED or FAILED) with the request payload hash.
     * Never caches PROCESSING or UNKNOWN states.
     */
    public void saveTerminalResponse(String idempotencyKey,
                                     String requestHash,
                                     ChargeResponse response,
                                     String lockToken) {
        if (response == null
                || (response.status() != PaymentStatus.SUCCEEDED && response.status() != PaymentStatus.FAILED)) {
            releaseLock(idempotencyKey, lockToken);
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(new CachedPaymentEntry(requestHash, response));
            redisTemplate.opsForValue().set(RESPONSE_PREFIX + idempotencyKey, json, RESPONSE_TTL);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize CachedPaymentEntry for key {}", idempotencyKey, e);
        } catch (Exception e) {
            log.warn("Redis unavailable for saving terminal response on key {}: {}", idempotencyKey, e.getMessage());
        } finally {
            releaseLock(idempotencyKey, lockToken);
        }
    }

    public Optional<CachedPaymentEntry> getCachedEntry(String idempotencyKey) {
        try {
            String json = redisTemplate.opsForValue().get(RESPONSE_PREFIX + idempotencyKey);
            if (json == null || json.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(json, CachedPaymentEntry.class));
        } catch (Exception e) {
            log.warn("Redis unavailable or failed to deserialize cached entry for key {}: {}",
                    idempotencyKey, e.getMessage());
            return Optional.empty();
        }
    }

    public void evictCachedResponse(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return;
        }
        try {
            redisTemplate.delete(RESPONSE_PREFIX + idempotencyKey);
        } catch (Exception e) {
            log.warn("Failed to evict cached response for key {}: {}", idempotencyKey, e.getMessage());
        }
    }
}
