package com.labelhub.backend.ai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;

/** 规则快照的唯一序列化口径，生产 job 与离线评估共用。 */
final class AiReviewRuleSnapshots {

  private static final TypeReference<List<AiReviewDimension>> DIMENSION_LIST =
      new TypeReference<>() {};

  private AiReviewRuleSnapshots() {}

  static String write(ObjectMapper objectMapper, AiReviewRepository.AiReviewRuleRecord rule) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("ruleId", Long.toString(rule.id()));
    node.put("name", rule.name());
    if (rule.scopeTaskId() != null) {
      node.put("scopeTaskId", Long.toString(rule.scopeTaskId()));
      node.put("scopeTaskTitle", rule.scopeTaskTitle());
    }
    node.put("promptTemplate", rule.promptTemplate());
    node.set("dimensions", objectMapper.valueToTree(readDimensions(objectMapper, rule.dimensionsJson())));
    node.put("passThreshold", rule.passThreshold());
    node.put("needHumanThreshold", rule.needHumanThreshold());
    node.put("maxRetry", rule.maxRetry());
    node.put("retryBackoffSec", rule.retryBackoffSec());
    node.put("version", rule.version());
    return writeJson(objectMapper, node);
  }

  /** 从版本历史构造与 payload 原 rule 同口径的规则快照记录。 */
  static AiReviewRepository.AiReviewRuleRecord toRuleRecord(
      AiReviewRepository.AiReviewRuleVersionRecord version,
      String scopeTaskTitle) {
    return new AiReviewRepository.AiReviewRuleRecord(
        version.ruleId(),
        version.name(),
        version.scopeTaskId(),
        version.scopeTaskId() == null ? null : scopeTaskTitle,
        version.promptTemplate(),
        version.dimensionsJson(),
        version.passThreshold() == null ? 0D : version.passThreshold(),
        version.needHumanThreshold() == null ? 0D : version.needHumanThreshold(),
        version.maxRetry(),
        version.retryBackoffSec(),
        version.status(),
        version.version(),
        version.changedByName(),
        version.createdAt(),
        version.createdAt());
  }

  static List<AiReviewDimension> readDimensions(ObjectMapper objectMapper, String json) {
    if (json == null || json.isBlank()) {
      return List.of();
    }
    try {
      return objectMapper.readValue(json, DIMENSION_LIST);
    } catch (Exception exception) {
      return List.of();
    }
  }

  private static String writeJson(ObjectMapper objectMapper, JsonNode node) {
    try {
      return objectMapper.writeValueAsString(node);
    } catch (Exception exception) {
      throw new IllegalStateException("rule snapshot cannot be serialized", exception);
    }
  }
}
