package com.labelhub.backend.task;

import java.util.List;

public record TaskMetadata(
    List<String> tags,
    // 以下两个字段的存储为 tasks.reward_rule JSON 的 legacy 键(reward / rewardPerItem),
    // 自 V37 迁移起语义为「贡献分」:reward 为贡献规则文本,rewardPerItem 为单条贡献分。
    String reward,
    String strategy,
    Long datasetId,
    Integer maxClaimPerUser,
    List<Long> assignedLabelerIds,
    String schema,
    Long schemaVersionId,
    Integer schemaVersion,
    Boolean aiReviewEnabled,
    Long aiReviewRuleId,
    String aiReviewRuleName,
    Boolean llmAssistEnabled,
    String itemSelectionMode,
    String taskType,
    Double rewardPerItem,
    String assistantMode) {

  public String resolvedAssistantMode() {
    return java.util.Set.of("basic", "review").contains(assistantMode == null ? "" : assistantMode)
        ? assistantMode : "auto";
  }

  public String resolvedStrategy() {
    return strategy == null || strategy.isBlank() ? "first-come" : strategy;
  }

  public String resolvedTaskType() {
    return taskType == null || taskType.isBlank() ? "Annotation Task" : taskType;
  }

  public boolean resolvedAiReviewEnabled() {
    return aiReviewEnabled == null || aiReviewEnabled;
  }

  public boolean resolvedLlmAssistEnabled() {
    return llmAssistEnabled != null && llmAssistEnabled;
  }

  public String resolvedItemSelectionMode() {
    return itemSelectionMode == null || itemSelectionMode.isBlank() ? "all" : itemSelectionMode;
  }

  public Integer resolvedMaxClaimPerUser() {
    return maxClaimPerUser;
  }

  public List<Long> resolvedAssignedLabelerIds() {
    return assignedLabelerIds == null ? List.of() : assignedLabelerIds;
  }
}
