package com.labelhub.backend.ai;

public record AiReviewModelRoutingRequest(
    String fallbackConfigId,
    Boolean fallbackOnFailure,
    Boolean verifyWithFallback,
    Integer expectedRevision) {}
