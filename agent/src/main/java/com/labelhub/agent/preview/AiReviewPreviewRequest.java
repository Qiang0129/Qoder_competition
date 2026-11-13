package com.labelhub.agent.preview;

import com.fasterxml.jackson.databind.JsonNode;

public record AiReviewPreviewRequest(
    String mode,
    String taskTitle,
    JsonNode rawPayload,
    JsonNode answerJson,
    JsonNode schemaSnapshot,
    JsonNode ruleSnapshot) {}
