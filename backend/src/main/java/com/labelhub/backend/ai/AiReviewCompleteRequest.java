package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;

public record AiReviewCompleteRequest(
    String runToken,
    JsonNode scores,
    Double totalScore,
    String decision,
    String comment,
    JsonNode riskFlags,
    JsonNode evidence,
    JsonNode fieldIssues,
    String promptSnapshot,
    JsonNode responseJson,
    String modelName,
    Integer latencyMs,
    Integer inputTokens,
    Integer outputTokens,
    Integer totalTokens,
    JsonNode executionSnapshot) {

  /** 兼容已有调用方；旧 Agent 未发送新字段时同样解码为 null。 */
  public AiReviewCompleteRequest(String runToken, JsonNode scores, Double totalScore,
      String decision, String comment, JsonNode riskFlags, JsonNode evidence,
      JsonNode fieldIssues, String promptSnapshot, JsonNode responseJson, String modelName,
      Integer latencyMs, Integer inputTokens, Integer outputTokens, Integer totalTokens) {
    this(runToken, scores, totalScore, decision, comment, riskFlags, evidence, fieldIssues,
        promptSnapshot, responseJson, modelName, latencyMs, inputTokens, outputTokens, totalTokens, null);
  }
}
