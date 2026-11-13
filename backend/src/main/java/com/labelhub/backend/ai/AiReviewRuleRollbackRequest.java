package com.labelhub.backend.ai;

public record AiReviewRuleRollbackRequest(
    Integer version,
    String reason) {}
