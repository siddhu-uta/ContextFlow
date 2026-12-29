package com.contextflow.query.service;

/** A language model that streams its answer. Chosen by query.llm-mode: "openai" or "mock". */
public interface LlmStreamingService {

    /** Name shown to the user, so a mock answer is never mistaken for a real one. */
    String modelName();

    /** Everything besides the prompt that can change the answer. Part of the cache key. */
    String settingsId();

    void stream(String systemPrompt, String userQuestion, AnswerListener listener);
}
