package com.labelhub.agent.preview;

import com.fasterxml.jackson.databind.JsonNode;
import com.labelhub.agent.model.AiReviewLlmResult;
import com.labelhub.agent.runtime.AgentUsage;

public record AiReviewPreviewResponse(
    String systemPrompt,
    String userPrompt,
    int promptChars,
    int estimatedTokens,
    String modelName,
    JsonNode rawResponse,
    AiReviewLlmResult parsed,
    long latencyMs,
    AgentUsage usage) {}
