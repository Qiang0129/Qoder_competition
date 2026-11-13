package com.labelhub.backend.ai;

import java.util.List;

public record AiReviewRuleVersionDetailResponse(
    int version,
    String name,
    String scopeTaskId,
    String promptTemplate,
    List<AiReviewDimension> dimensions,
    double passThreshold,
    double needHumanThreshold,
    int maxRetry,
    int retryBackoffSec,
    String status,
    String changedBy,
    String changeReason,
    String createdAt) {}
