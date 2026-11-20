package com.labelhub.agent.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.labelhub.agent.runtime.AgentUsage;

public record AiReviewLlmResult(
    JsonNode scores,
    Double totalScore,
    String decision,
    String comment,
    JsonNode riskFlags,
    JsonNode evidence,
    JsonNode fieldIssues,
    JsonNode rawResponse,
    String modelName,
    int latencyMs,
    AgentUsage usage,
    JsonNode executionSnapshot) {

  public AiReviewLlmResult(JsonNode scores, Double totalScore, String decision, String comment,
      JsonNode riskFlags, JsonNode evidence, JsonNode fieldIssues, JsonNode rawResponse,
      String modelName, int latencyMs, AgentUsage usage) {
    this(scores, totalScore, decision, comment, riskFlags, evidence, fieldIssues, rawResponse,
        modelName, latencyMs, usage, null);
  }
}
