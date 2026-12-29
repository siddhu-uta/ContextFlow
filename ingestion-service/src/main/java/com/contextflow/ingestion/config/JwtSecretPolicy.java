package com.contextflow.ingestion.config;

import java.nio.charset.StandardCharsets;
import java.util.Set;

/** Stops the service from starting with a signing secret that anyone could know or guess. */
final class JwtSecretPolicy {

    // Both were published in this repository, so tokens signed with them prove nothing
    private static final Set<String> PUBLISHED = Set.of(
            "contextflow-dev-secret-key-must-be-at-least-32-chars-long!!",
            "replace-me-with-a-strong-random-secret-at-least-32-chars");

    private JwtSecretPolicy() {}

    static void check(String secret) {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException(
                    "JWT_SECRET must be set to at least 32 bytes. Run ./scripts/dev-env.sh to create one.");
        }
        if (PUBLISHED.contains(secret)) {
            throw new IllegalArgumentException(
                    "JWT_SECRET is a published example value. Run ./scripts/dev-env.sh to create a private one.");
        }
    }
}
