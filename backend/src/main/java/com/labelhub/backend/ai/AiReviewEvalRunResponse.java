package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;

/** 一次离线评估的进度与汇总；逐样本结果由详情接口返回。 */
public record AiReviewEvalRunResponse(
    String runId,
    String ruleId,
    int baselineVersion,
    int candidateVersion,
    String taskId,
    String taskTitle,
    int sampleLimit,
    String status,
    int totalItems,
    int completedItems,
    int failedItems,
    JsonNode summary,
    String errorSummary,
    String createdBy,
    String createdAt,
    String startedAt,
    String finishedAt,
    JsonNode evaluationContext) {}
