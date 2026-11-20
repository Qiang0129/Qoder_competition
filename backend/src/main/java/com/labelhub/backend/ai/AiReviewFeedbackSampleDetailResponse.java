package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** Owner 反馈样本详情：不可变完整监督正文与 provenance，不含模型凭据。 */

public record AiReviewFeedbackSampleDetailResponse(
    String sampleId,
    String humanReviewId,
    Integer roundNo,
    String annotationId,
    String assignmentId,
    String itemId,
    String taskId,
    String taskTitle,
    String sourceJobId,
    String ruleId,
    Integer ruleVersion,
    String ruleName,
    String humanDecision,
    String reason,
    List<String> errorTypes,
    JsonNode originalAnswer,
    JsonNode correctedAnswer,
    JsonNode fieldChanges,
    JsonNode inputSnapshot,
    JsonNode aiResultSnapshot,
    String inputSource,
    String datasetRole,
    String reviewerName,
    String labelerName,
    String createdAt) {}
