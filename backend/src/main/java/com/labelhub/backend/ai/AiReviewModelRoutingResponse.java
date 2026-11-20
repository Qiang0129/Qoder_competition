package com.labelhub.backend.ai;

public record AiReviewModelRoutingResponse(
    String fallbackConfigId,
    String fallbackModelName,
    boolean fallbackOnFailure,
    boolean verifyWithFallback,
    int revision,
    String updatedAt) {}
