package com.labelhub.backend.ai;

/** 发布成功后的精简响应；管理端完整字段见 get rule。 */
public record AiReviewReleaseResponse(
    String ruleId,
    Integer publishedVersion,
    int version,
    String status,
    boolean hasUnpublishedChanges) {}
