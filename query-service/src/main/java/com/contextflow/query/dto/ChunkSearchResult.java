package com.contextflow.query.dto;

import java.util.UUID;

public record ChunkSearchResult(
        UUID documentId,
        String filename,
        int chunkIndex,
        String content,
        int pageNumber,
        double similarity
) {}
