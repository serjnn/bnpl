package com.bnpl.scoring.service;

import com.bnpl.scoring.config.ScoringProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.UUID;

@Service
public class VelocityCheckService {

    private static final Logger log = LoggerFactory.getLogger(VelocityCheckService.class);

    public record VelocityResult(long userAttempts, long cardAttempts, boolean exceeded) {}

    private final StringRedisTemplate redisTemplate;
    private final ScoringProperties properties;

    public VelocityCheckService(StringRedisTemplate redisTemplate, ScoringProperties properties) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
    }

    public VelocityResult checkAndIncrement(UUID userId, String cardBlindHash) {
        Duration window = Duration.ofSeconds(properties.velocityWindowSeconds());
        long userCount = incrementCounter("scoring:velocity:user:" + userId, window);
        long cardCount = incrementCounter("scoring:velocity:card:" + cardBlindHash, window);
        int limit = properties.maxVelocityAttempts();
        boolean exceeded = userCount > limit || cardCount > limit;
        if (exceeded) {
            log.warn("Velocity limit exceeded for userId={} (userAttempts={}, cardAttempts={}, limit={})",
                    userId, userCount, cardCount, limit);
        }
        return new VelocityResult(userCount, cardCount, exceeded);
    }

    private long incrementCounter(String key, Duration window) {
        try {
            Long count = redisTemplate.opsForValue().increment(key);
            if (count != null && count == 1L) {
                redisTemplate.expire(key, window);
            }
            return count != null ? count : 1L;
        } catch (Exception e) {
            log.warn("Velocity counter fallback for key {}: {}", key, e.getMessage());
            return 1L;
        }
    }
}
