package com.contextflow.query.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import com.contextflow.query.config.QueryProperties;
import com.contextflow.query.dto.ChunkSearchResult;

import lombok.RequiredArgsConstructor;

/**
 * Remembers a model call: the same model given the same prompt from the same passages.
 *
 * Search runs on every question and its result is part of the key, so when a tenant's documents
 * change what is retrieved, the old answer is no longer found. It saves the slow and expensive
 * model call, not the search. This is an exact match, not a similarity match.
 */
@Service
@RequiredArgsConstructor
public class AnswerCacheService {

    private static final String CACHE_PREFIX = "query:answer:";

    private final StringRedisTemplate redisTemplate;
    private final QueryProperties properties;

    public Optional<String> get(String key) {
        return Optional.ofNullable(redisTemplate.opsForValue().get(key));
    }

    public void put(String key, String answer) {
        if (answer == null || answer.isBlank()) return;
        redisTemplate.opsForValue().set(key, answer, Duration.ofMinutes(properties.cacheTtlMinutes()));
    }

    public String key(UUID tenantId, String modelSettings, List<ChunkSearchResult> sources,
                      String systemPrompt, String question) {
        List<String> parts = new ArrayList<>(List.of(tenantId.toString(), modelSettings, systemPrompt, question));
        // Ids too: two documents can hold identical text, and the answer cites a specific one
        sources.forEach(s -> parts.add(s.documentId() + "#" + s.chunkIndex()));

        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                // Length first, so ("ab", "c") and ("a", "bc") cannot produce the same key
                digest.update((bytes.length + ":").getBytes(StandardCharsets.UTF_8));
                digest.update(bytes);
            }
            return CACHE_PREFIX + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
