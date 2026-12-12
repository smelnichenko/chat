package io.schnappy.chat.service;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class PresenceService {

    private static final String PRESENCE_KEY = "chat:presence";
    private static final Duration HEARTBEAT_TTL = Duration.ofSeconds(60);

    private final StringRedisTemplate redisTemplate;

    public void setOnline(UUID userUuid) {
        // scores are epoch milliseconds as doubles: exact while below 2^53 ms (the year 287396)
        redisTemplate.opsForZSet().add(PRESENCE_KEY, userUuid.toString(),
            (double) System.currentTimeMillis());
    }

    public void setOffline(UUID userUuid) {
        redisTemplate.opsForZSet().remove(PRESENCE_KEY, userUuid.toString());
    }

    public Set<UUID> getOnlineUsers() {
        long cutoff = System.currentTimeMillis() - HEARTBEAT_TTL.toMillis();
        redisTemplate.opsForZSet().removeRangeByScore(PRESENCE_KEY, 0, (double) cutoff);
        var members = redisTemplate.opsForZSet().rangeByScore(PRESENCE_KEY, (double) cutoff, Double.MAX_VALUE);
        if (members == null) return Set.of();
        return members.stream().map(UUID::fromString).collect(Collectors.toSet());
    }

    public boolean isOnline(UUID userUuid) {
        Double score = redisTemplate.opsForZSet().score(PRESENCE_KEY, userUuid.toString());
        if (score == null) return false;
        return score > System.currentTimeMillis() - HEARTBEAT_TTL.toMillis();
    }
}
