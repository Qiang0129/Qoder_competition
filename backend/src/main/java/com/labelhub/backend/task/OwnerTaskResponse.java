package com.labelhub.backend.task;

import java.util.List;

public record OwnerTaskResponse(
    String taskId,
    String title,
    String taskType,
    String schemaVersion,
    String schemaVersionId,
    String owner,
    String state,
    String assignStrategy,
    String datasetId,
    int quotaUsed,
    int quotaTotal,
    int annotatedItemCount,
    int publishedItemTotal,
    String reviewStatus,
    Integer reviewRound,
    Integer maxClaimPerUser,
    List<String> assignedLabelerIds,
    String createdAt,
    String deadline,
    String contributionRule,
    List<String> tags,
    String description,
    boolean aiReviewEnabled,
    String aiReviewRuleId,
    String aiReviewRuleName,
    boolean llmAssistEnabled,
    String assistantMode) {}
