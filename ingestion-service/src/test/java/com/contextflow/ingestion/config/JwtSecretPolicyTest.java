package com.contextflow.ingestion.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class JwtSecretPolicyTest {

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "too-short",
            "contextflow-dev-secret-key-must-be-at-least-32-chars-long!!",
            "replace-me-with-a-strong-random-secret-at-least-32-chars"})
    void unsafeSecret_stopsStartup(String secret) {
        assertThatThrownBy(() -> new IngestionProperties.JwtProperties(secret, "contextflow"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("JWT_SECRET");
    }

    @Test
    void privateSecret_isAccepted() {
        String secret = "a-private-secret-only-this-test-knows";
        assertThatCode(() -> new IngestionProperties.JwtProperties(secret, "contextflow")).doesNotThrowAnyException();
    }
}
