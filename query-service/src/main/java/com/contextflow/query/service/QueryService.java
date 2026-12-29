package com.contextflow.query.service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import com.contextflow.query.config.QueryProperties;
import com.contextflow.query.dto.ChunkSearchResult;
import com.contextflow.query.event.QueryExecutedEvent;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class QueryService {

    private static final String TOPIC_QUERY_EXECUTED = "query.executed";
    private static final String NO_CONTEXT_ANSWER =
            "I couldn't find relevant information in your documents to answer this question.";
    private static final String FAILURE_MESSAGE = "Something went wrong while answering. Please try again.";

    private final EmbeddingClient embeddingClient;
    private final VectorSearchService vectorSearchService;
    private final LlmStreamingService llmService;
    private final AnswerCacheService cacheService;
    private final KafkaTemplate<String, QueryExecutedEvent> kafkaTemplate;
    private final QueryProperties properties;
    private final MeterRegistry meterRegistry;

    public QueryService(EmbeddingClient embeddingClient, VectorSearchService vectorSearchService,
                        LlmStreamingService llmService, AnswerCacheService cacheService,
                        KafkaTemplate<String, QueryExecutedEvent> kafkaTemplate,
                        QueryProperties properties, MeterRegistry meterRegistry) {
        this.embeddingClient = embeddingClient;
        this.vectorSearchService = vectorSearchService;
        this.llmService = llmService;
        this.cacheService = cacheService;
        this.kafkaTemplate = kafkaTemplate;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
    }

    public void executeQuery(String question, UUID tenantId, SseAnswerStream stream) {
        if (stream.isClosed()) {
            return; // Timed out, or the user left, while waiting for a free worker
        }
        Instant start = Instant.now();

        try {
            float[] queryVector = embeddingClient.embedQuery(question);
            List<ChunkSearchResult> chunks = vectorSearchService.search(tenantId, queryVector, properties.topK());

            if (chunks.isEmpty()) {
                sendSources(stream, chunks, false);
                stream.sendToken(NO_CONTEXT_ANSWER);
                stream.finish();
                recordQuery(tenantId, question, 0, false, start);
                return;
            }

            String systemPrompt = buildSystemPrompt(chunks);
            String cacheKey = cacheService.key(tenantId, llmService.settingsId(), chunks, systemPrompt, question);
            Optional<String> cached = cacheService.get(cacheKey);
            sendSources(stream, chunks, cached.isPresent());

            if (cached.isPresent()) {
                // Word by word, so a cached answer looks the same to the client
                for (String word : cached.get().split("(?<=\\s)")) {
                    stream.sendToken(word);
                }
                stream.finish();
                recordQuery(tenantId, question, chunks.size(), true, start);
                return;
            }

            if (stream.isClosed()) {
                return; // Nobody is left to read an answer, so don't pay for one
            }
            StringBuilder answer = new StringBuilder();
            llmService.stream(systemPrompt, question, new AnswerListener() {

                @Override
                public void onToken(String text) {
                    answer.append(text);
                    stream.sendToken(text);
                }

                @Override
                public void onComplete(boolean finished) {
                    stream.finish();
                    // A cut-off answer is shown once but never remembered
                    if (finished) {
                        cacheService.put(cacheKey, answer.toString());
                    }
                    recordQuery(tenantId, question, chunks.size(), false, start);
                }

                @Override
                public void onError(Throwable error) {
                    log.error("Model call failed for tenant {}", tenantId, error);
                    stream.fail(FAILURE_MESSAGE);
                }
            });

        } catch (Exception e) {
            // The cause stays in the log: it can contain SQL or internal addresses
            log.error("Query failed for tenant {}", tenantId, e);
            stream.fail(FAILURE_MESSAGE);
        }
    }

    private void sendSources(SseAnswerStream stream, List<ChunkSearchResult> chunks, boolean cached) {
        stream.send("sources", Map.of(
                "chunks", chunks.stream().map(this::toSourceMap).toList(),
                "cached", cached,
                "model", llmService.modelName()));
    }

    private String buildSystemPrompt(List<ChunkSearchResult> chunks) {
        StringBuilder sb = new StringBuilder();
        sb.append("""
                You are a helpful AI assistant. Answer the user's question based ONLY on the \
                context below. If the answer is not in the context, say: "I don't have enough \
                information in the provided documents to answer this question." \
                When citing information, mention the source document and page number.

                Context:
                """);

        for (int i = 0; i < chunks.size(); i++) {
            ChunkSearchResult c = chunks.get(i);
            sb.append("---\n");
            sb.append("[Document: ").append(c.filename())
              .append(", Page ").append(c.pageNumber())
              .append(", Relevance: ").append(String.format("%.0f%%", c.similarity() * 100))
              .append("]\n");
            sb.append(c.content()).append("\n\n");
        }
        sb.append("---");
        return sb.toString();
    }

    private Map<String, Object> toSourceMap(ChunkSearchResult c) {
        return Map.of(
                "filename", c.filename(),
                "page", c.pageNumber(),
                "snippet", c.content().length() > 200 ? c.content().substring(0, 200) + "…" : c.content(),
                "similarity", Math.round(c.similarity() * 100.0) / 100.0
        );
    }

    private void recordQuery(UUID tenantId, String question, int chunksRetrieved,
                             boolean cacheHit, Instant start) {
        Duration latency = Duration.between(start, Instant.now());
        String tenant = tenantId.toString();
        Counter.builder(cacheHit ? "query.cache.hits" : "query.cache.misses")
                .tag("tenant", tenant).register(meterRegistry).increment();
        Counter.builder("query.executions").tag("tenant", tenant).register(meterRegistry).increment();
        Timer.builder("query.execution").tag("tenant", tenant).register(meterRegistry).record(latency);

        kafkaTemplate.send(TOPIC_QUERY_EXECUTED, tenant, new QueryExecutedEvent(
                tenant, question, chunksRetrieved, cacheHit, latency.toMillis(), Instant.now()));
        log.info("Query executed: tenant={} latency={}ms chunks={} cacheHit={}",
                tenantId, latency.toMillis(), chunksRetrieved, cacheHit);
    }
}
