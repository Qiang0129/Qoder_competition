package com.labelhub.backend.ai;

/** 创建一次离线 A/B 评估；版本号来自规则版本历史。 */
public record AiReviewEvalCreateRequest(
    Integer baselineVersion,
    Integer candidateVersion,
    String taskId,
    Integer sampleLimit,
    String reason) {}
