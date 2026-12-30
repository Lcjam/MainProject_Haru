package com.example.demo.security.oauth2;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 단위 테스트용 문자열 저장소. 실제 Redis처럼 null과 0 이하의 만료 시간을 거부한다.
 * 만료와 여러 서버의 동시 교환은 SocialLoginRedisSessionIntegrationTest가 실제 Redis로 확인한다.
 */
public final class InMemoryLoginCodeRedis {
    public final Map<String, String> values = new ConcurrentHashMap<>();
    public final Map<String, Duration> ttls = new ConcurrentHashMap<>();
    public final StringRedisTemplate template = mock(StringRedisTemplate.class);

    @SuppressWarnings("unchecked")
    public InMemoryLoginCodeRedis() {
        ValueOperations<String, String> operations = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(operations);
        doAnswer(call -> {
            Duration ttl = Objects.requireNonNull(call.getArgument(2));
            if (ttl.isZero() || ttl.isNegative()) throw new IllegalArgumentException("invalid expire time: " + ttl);
            values.put(call.getArgument(0), call.getArgument(1));
            ttls.put(call.getArgument(0), ttl);
            return null;
        }).when(operations).set(any(), any(), nullable(Duration.class));
        when(operations.getAndDelete(any())).thenAnswer(call -> {
            String key = Objects.requireNonNull(call.getArgument(0));
            ttls.remove(key);
            return values.remove(key);
        });
    }
}
