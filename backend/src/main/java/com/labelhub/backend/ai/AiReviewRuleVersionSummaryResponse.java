package com.labelhub.backend.ai;

public record AiReviewRuleVersionSummaryResponse(
    int version,
    String name,
    String status,
    String changedBy,
    String changeReason,
    String createdAt) {}
