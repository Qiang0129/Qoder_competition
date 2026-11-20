package com.labelhub.backend.ai;

/** 发布规则候选：必须指定一次已完成的 gold 评测及其候选版本。 */
public record AiReviewReleaseRequest(
    String evaluationRunId,
    Integer expectedVersion) {}
