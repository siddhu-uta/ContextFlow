package com.contextflow.query.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "query")
public record QueryProperties(
        String openAiApiKey,
        String openAiBaseUrl,
        String openAiModel,
        String embeddingWorkerUrl,
        int topK,
        int cacheTtlMinutes,
        int answerTimeoutSeconds,
        String llmMode,   // "openai" | "mock"
        String jwtSecret
) {
    public QueryProperties {
        JwtSecretPolicy.check(jwtSecret);
    }
}
