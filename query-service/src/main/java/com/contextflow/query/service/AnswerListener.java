package com.contextflow.query.service;

/** Receives one answer from a model. Exactly one of onComplete or onError ends it. */
public interface AnswerListener {

    void onToken(String text);

    /** @param finished false when the model stopped early, for example at its length limit */
    void onComplete(boolean finished);

    void onError(Throwable error);
}
