package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;

public record AiReviewRulePreviewResponse(
    String systemPrompt,
    String userPrompt,
    int promptChars,
    int estimatedTokens,
    String modelName,
    JsonNode rawResponse,
    JsonNode parsed,
    long latencyMs,
    JsonNode usage) {}
