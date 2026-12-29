package com.contextflow.query.service;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import lombok.extern.slf4j.Slf4j;

/**
 * The only code that writes to the client. Always ends the stream with "done" or "error", once.
 * Synchronized because the model's thread and the timeout thread can both try to end it.
 */
@Slf4j
public class SseAnswerStream {

    private final SseEmitter emitter;
    private boolean closed;

    /**
     * @param limit when to give up and tell the user. The emitter's own timeout must be longer:
     *              by the time Spring reports that one, the stream can no longer be written to.
     *              This is also the only signal for a provider that drops the connection
     *              mid-answer, which the model library does not report.
     */
    public SseAnswerStream(SseEmitter emitter, Duration limit) {
        this.emitter = emitter;
        CompletableFuture.delayedExecutor(limit.toMillis(), TimeUnit.MILLISECONDS)
                .execute(() -> fail("The answer took too long. Please try again."));
        emitter.onError(e -> markClosed());
        emitter.onCompletion(this::markClosed);
    }

    synchronized boolean isClosed() {
        return closed;
    }

    /** @return false if the client is gone or the stream has ended */
    synchronized boolean send(String event, Object data) {
        if (closed) {
            return false;
        }
        try {
            emitter.send(SseEmitter.event().name(event).data(data));
            return true;
        } catch (IOException | IllegalStateException e) {
            log.debug("Client left the stream: {}", e.getMessage());
            closed = true;
            return false;
        }
    }

    boolean sendToken(String text) {
        return send("token", Map.of("text", text));
    }

    /** @return true if the client received the whole answer */
    synchronized boolean finish() {
        return end("done", Map.of());
    }

    /** @param message shown to the user, so it must not contain internal details */
    synchronized void fail(String message) {
        end("error", Map.of("message", message));
    }

    private boolean end(String event, Object data) {
        if (!send(event, data)) {
            return false;
        }
        closed = true;
        emitter.complete();
        return true;
    }

    private synchronized void markClosed() {
        closed = true;
    }
}
