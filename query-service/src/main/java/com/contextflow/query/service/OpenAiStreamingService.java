package com.contextflow.query.service;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.contextflow.query.config.QueryProperties;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.Response;

/**
 * Any server that speaks the OpenAI chat API: OpenAI itself, or a free local model through Ollama.
 *
 * Known limit: LangChain4j 0.35 gives no way to cancel a request, so when the user leaves
 * mid-answer the provider still generates the rest.
 */
@Service
@ConditionalOnProperty(name = "query.llm-mode", havingValue = "openai")
public class OpenAiStreamingService implements LlmStreamingService {

    private static final double TEMPERATURE = 0.3; // Low, to stay close to the retrieved text

    private final OpenAiStreamingChatModel model;
    private final String modelName;
    private final String settingsId;

    public OpenAiStreamingService(QueryProperties props) {
        if (props.openAiApiKey() == null || props.openAiApiKey().isBlank()) {
            throw new IllegalStateException("LLM_MODE=openai needs OPENAI_API_KEY. "
                    + "Local servers such as Ollama accept any value.");
        }
        this.modelName = props.openAiModel();
        this.settingsId = props.openAiBaseUrl() + "|" + modelName + "|" + TEMPERATURE;
        this.model = OpenAiStreamingChatModel.builder()
                .baseUrl(props.openAiBaseUrl())
                .apiKey(props.openAiApiKey())
                .modelName(modelName)
                .temperature(TEMPERATURE)
                .timeout(Duration.ofSeconds(60))
                .build();
    }

    @Override
    public String modelName() {
        return modelName;
    }

    @Override
    public String settingsId() {
        return settingsId;
    }

    @Override
    public void stream(String systemPrompt, String userQuestion, AnswerListener listener) {
        model.generate(
                List.of(SystemMessage.from(systemPrompt), UserMessage.from(userQuestion)),
                new StreamingResponseHandler<AiMessage>() {

                    @Override
                    public void onNext(String token) {
                        listener.onToken(token);
                    }

                    @Override
                    public void onComplete(Response<AiMessage> response) {
                        listener.onComplete(response.finishReason() == FinishReason.STOP);
                    }

                    @Override
                    public void onError(Throwable error) {
                        listener.onError(error);
                    }
                }
        );
    }
}
