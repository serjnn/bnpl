package com.bnpl.scoring.service;

import com.bnpl.scoring.config.ScoringProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class VelocityCheckService {

    private static final Logger log = LoggerFactory.getLogger(VelocityCheckService.class);

    private static final DefaultRedisScript<Long> SLIDING_WINDOW_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local now = tonumber(ARGV[1])
            local windowStart = tonumber(ARGV[2])
            local ttlMs = tonumber(ARGV[3])
            local member = ARGV[4]
            redis.call('ZREMRANGEBYSCORE', key, '-inf', windowStart)
            redis.call('ZADD', key, now, member)
            redis.call('PEXPIRE', key, ttlMs)
            return redis.call('ZCARD', key)
            """, Long.class);

    public record VelocityResult(long userAttempts, long cardAttempts, boolean exceeded) {}

    private final StringRedisTemplate redisTemplate;
    private final ScoringProperties properties;
    private final Clock clock;

    public VelocityCheckService(StringRedisTemplate redisTemplate,
                                ScoringProperties properties,
                                Clock clock) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.clock = clock;
    }

    public VelocityResult checkAndIncrement(UUID userId, String cardBlindHash) {
        long windowMs = properties.velocityWindowSeconds() * 1000L;
        long userCount = incrementSlidingWindow("scoring:velocity:user:" + userId, windowMs);
        long cardCount = incrementSlidingWindow("scoring:velocity:card:" + cardBlindHash, windowMs);
        int limit = properties.maxVelocityAttempts();
        boolean exceeded = userCount > limit || cardCount > limit;
        if (exceeded) {
            log.warn("Velocity limit exceeded for userId={} (userAttempts={}, cardAttempts={}, limit={})",
                    userId, userCount, cardCount, limit);
        }
        return new VelocityResult(userCount, cardCount, exceeded);
    }

    private long incrementSlidingWindow(String key, long windowMs) {
        long nowMs = Instant.now(clock).toEpochMilli();
        long windowStartMs = nowMs - windowMs;
        String member = nowMs + ":" + UUID.randomUUID();
        try {
            Long count = redisTemplate.execute(
                    SLIDING_WINDOW_SCRIPT,
                    List.of(key),
                    String.valueOf(nowMs),
                    String.valueOf(windowStartMs),
                    String.valueOf(windowMs),
                    member
            );
            if (count == null) {
                throw new IllegalStateException("Redis sliding-window script returned null");
            }
            return count;
        } catch (Exception e) {
            log.error("Fail-closed: Redis velocity sliding window failed for key {}: {}", key, e.getMessage());
            throw new VelocityUnavailableException("Velocity anti-fraud store unavailable", e);
        }
    }
}
