package com.labelhub.agent.preview;

import com.fasterxml.jackson.databind.JsonNode;

public record AiReviewPreviewRequest(
    String mode,
    String taskTitle,
    JsonNode rawPayload,
    JsonNode answerJson,
    JsonNode schemaSnapshot,
    JsonNode ruleSnapshot,
    JsonNode contextSnapshot) {

  public AiReviewPreviewRequest(
      String mode,
      String taskTitle,
      JsonNode rawPayload,
      JsonNode answerJson,
      JsonNode schemaSnapshot,
      JsonNode ruleSnapshot) {
    this(mode, taskTitle, rawPayload, answerJson, schemaSnapshot, ruleSnapshot, null);
  }
}
