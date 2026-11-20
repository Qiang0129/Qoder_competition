package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** 单条评估结果；同一 annotation 会按基线/候选版本各返回一条。 */
public record AiReviewEvalItemResponse(
    String itemId,
    String annotationId,
    int ruleVersion,
    String status,
    String decision,
    Double totalScore,
    JsonNode scores,
    String comment,
    List<String> riskFlags,
    List<String> evidence,
    List<AiReviewFieldIssueResponse> fieldIssues,
    Integer inputTokens,
    Integer outputTokens,
    Integer totalTokens,
    Integer latencyMs,
    String errorSummary,
    String humanDecision,
    JsonNode executionSnapshot) {}
