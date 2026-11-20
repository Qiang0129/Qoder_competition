package com.labelhub.agent.model;

import com.fasterxml.jackson.databind.JsonNode;

public record AiReviewJobClaimResponse(
    AiReviewJobResponse job,
    String taskId,
    String taskTitle,
    String annotationId,
    String runToken,
    JsonNode rawPayload,
    JsonNode answerJson,
    JsonNode schemaSnapshot,
    JsonNode ruleSnapshot,
    JsonNode contextSnapshot) {

  public AiReviewJobClaimResponse(
      AiReviewJobResponse job,
      String taskId,
      String taskTitle,
      String annotationId,
      String runToken,
      JsonNode rawPayload,
      JsonNode answerJson,
      JsonNode schemaSnapshot,
      JsonNode ruleSnapshot) {
    this(job, taskId, taskTitle, annotationId, runToken, rawPayload, answerJson,
        schemaSnapshot, ruleSnapshot, null);
  }
}
