package com.labelhub.backend.task;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;

public record CreateTaskRequest(
    @NotBlank(message = "title is required")
    @Size(max = 255, message = "title is too long")
    String title,
    List<String> tags,
    String contributionRule,
    @Min(value = 1, message = "quota must be greater than 0")
    Integer quota,
    String deadline,
    String datasetId,
    String strategy,
    @Min(value = 1, message = "maxClaimPerUser must be greater than 0")
    Integer maxClaimPerUser,
    List<String> assignedLabelerIds,
    String schema,
    String schemaVersionId,
    Boolean aiReviewEnabled,
    String aiReviewRuleId,
    Boolean llmAssistEnabled,
    @jakarta.validation.constraints.Pattern(regexp = "auto|basic|review")
    String assistantMode,
    String itemSelectionMode,
    List<String> selectedItemIds,
    List<UserAllocationRequest> labelerAllocations,
    List<UserAllocationRequest> reviewerAllocations,
    String description,
    String taskType,
    String status) {}
