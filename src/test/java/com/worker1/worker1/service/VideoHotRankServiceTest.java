package com.worker1.worker1.service;

import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;

import java.util.List;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VideoHotRankServiceTest {
    @Mock StringRedisTemplate redis;
    @Mock ZSetOperations<String, String> scores;
    @InjectMocks VideoHotRankService service;

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "unknown", "all", "movie"})
    void oneViewIncrementsEachApplicableRankOnce(String category) {
        when(redis.opsForZSet()).thenReturn(scores);
        service.recordView("v1", category);

        for (String period : List.of("realtime", "daily", "weekly", "monthly")) {
            String prefix = "video:rank:" + period + ":";
            verify(scores).incrementScore(startsWith(prefix + "all:"), eq("v1"), eq(1d));
            if ("movie".equals(category)) {
                verify(scores).incrementScore(startsWith(prefix + "movie:"), eq("v1"), eq(1d));
            }
        }
        verifyNoMoreInteractions(scores);
    }
}
