package com.labelhub.backend.ai;

import java.util.List;

/** Owner 反馈样本列表行：仅摘要，不含监督正文全文。 */
public record AiReviewFeedbackSampleListResponse(
    String sampleId,
    String humanReviewId,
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
    String reasonSummary,
    List<String> errorTypes,
    String inputSource,
    String datasetRole,
    String aiDecision,
    Double aiTotalScore,
    String createdAt) {}
