package com.contextflow.query.service;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import jakarta.annotation.PreDestroy;

/** Streams a fixed answer without calling a model. The default, so the app runs without a key. */
@Service
@ConditionalOnProperty(name = "query.llm-mode", havingValue = "mock", matchIfMissing = true)
public class MockStreamingService implements LlmStreamingService {

    private static final String MOCK_ANSWER =
            "This is a mock response. No language model was called. "
            + "The passages listed as sources were really retrieved from your documents. "
            + "Set LLM_MODE=openai to have a model answer from them.";

    private final ExecutorService executor = Executors.newCachedThreadPool();

    @Override
    public String modelName() {
        return "mock";
    }

    @Override
    public String settingsId() {
        return "mock";
    }

    @Override
    public void stream(String systemPrompt, String userQuestion, AnswerListener listener) {
        executor.submit(() -> {
            try {
                for (String word : MOCK_ANSWER.split("(?<=\\s)")) {
                    listener.onToken(word);
                    Thread.sleep(40);
                }
                listener.onComplete(true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                listener.onError(e);
            }
        });
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
