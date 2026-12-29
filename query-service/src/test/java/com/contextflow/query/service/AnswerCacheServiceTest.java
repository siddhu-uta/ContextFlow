package com.contextflow.query.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.contextflow.query.dto.ChunkSearchResult;

class AnswerCacheServiceTest {

    private static final UUID TENANT = UUID.randomUUID();
    private static final UUID DOCUMENT = UUID.randomUUID();

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final AnswerCacheService cache = new AnswerCacheService(redis, null);

    @Test
    void sameInputs_giveTheSameKey() {
        assertThat(key(TENANT, "model", DOCUMENT, "prompt", "question"))
                .isEqualTo(key(TENANT, "model", DOCUMENT, "prompt", "question"))
                .startsWith("query:answer:");
    }

    @Test
    void everyInput_changesTheKey() {
        assertThat(List.of(
                key(TENANT, "model", DOCUMENT, "prompt", "question"),
                key(UUID.randomUUID(), "model", DOCUMENT, "prompt", "question"),
                key(TENANT, "other", DOCUMENT, "prompt", "question"),
                key(TENANT, "model", UUID.randomUUID(), "prompt", "question"),
                key(TENANT, "model", DOCUMENT, "other", "question"),
                key(TENANT, "model", DOCUMENT, "prompt", "other"))).doesNotHaveDuplicates();
    }

    @Test
    void textMovedBetweenFields_changesTheKey() {
        assertThat(key(TENANT, "ab", DOCUMENT, "c", "q")).isNotEqualTo(key(TENANT, "a", DOCUMENT, "bc", "q"));
    }

    @Test
    void emptyAnswer_isNotStored() {
        cache.put("key", "  ");
        cache.put("key", null);
        verifyNoInteractions(redis);
    }

    private String key(UUID tenant, String model, UUID document, String prompt, String question) {
        return cache.key(tenant, model, List.of(new ChunkSearchResult(document, "f", 0, "c", 1, 0.9)),
                prompt, question);
    }
}
