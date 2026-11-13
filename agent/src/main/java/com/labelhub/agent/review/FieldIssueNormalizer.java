package com.labelhub.agent.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** 按 Schema 过滤并归一化模型返回的字段问题，未知字段不进入最终结果。 */
public final class FieldIssueNormalizer {

  private static final int MAX_ISSUES = 50;
  private static final int MAX_MESSAGE = 500;
  private static final int MAX_SUGGESTION = 500;
  private static final int MAX_EVIDENCE = 1000;
  private static final int MAX_ISSUE_TYPE = 32;

  private final ObjectMapper objectMapper;

  public FieldIssueNormalizer(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
  }

  public ArrayNode normalize(JsonNode rawIssues, JsonNode schemaSnapshot) {
    ArrayNode normalized = objectMapper.createArrayNode();
    if (rawIssues == null || !rawIssues.isArray()) {
      return normalized;
    }
    Map<String, String> fieldLabels = fieldLabels(schemaSnapshot);
    if (fieldLabels.isEmpty()) {
      return normalized;
    }
    for (JsonNode raw : rawIssues) {
      if (normalized.size() >= MAX_ISSUES) {
        break;
      }
      if (raw == null || !raw.isObject()) {
        continue;
      }
      String fieldName = text(raw, "fieldName");
      String message = truncate(text(raw, "message"), MAX_MESSAGE);
      if (fieldName.isBlank() || !fieldLabels.containsKey(fieldName) || message.isBlank()) {
        continue;
      }
      String issueType = truncate(
          text(raw, "issueType").toUpperCase(Locale.ROOT), MAX_ISSUE_TYPE);
      ObjectNode issue = normalized.addObject();
      issue.put("fieldName", fieldName);
      issue.put("fieldLabel", fieldLabels.get(fieldName));
      issue.put("severity", normalizeSeverity(text(raw, "severity")));
      issue.put("issueType", issueType.isBlank() ? "OTHER" : issueType);
      issue.put("message", message);
      String suggestion = truncate(text(raw, "suggestion"), MAX_SUGGESTION);
      if (!suggestion.isBlank()) {
        issue.put("suggestion", suggestion);
      }
      String evidence = truncate(text(raw, "evidence"), MAX_EVIDENCE);
      if (!evidence.isBlank()) {
        issue.put("evidence", evidence);
      }
    }
    return normalized;
  }

  private Map<String, String> fieldLabels(JsonNode schemaSnapshot) {
    Map<String, String> labels = new LinkedHashMap<>();
    JsonNode fields = schemaSnapshot == null ? null : schemaSnapshot.path("fields");
    if (fields == null || !fields.isArray()) {
      return labels;
    }
    for (JsonNode field : fields) {
      String fieldName = text(field, "fieldName");
      if (fieldName.isBlank()) {
        continue;
      }
      String label = text(field, "label");
      labels.put(fieldName, label.isBlank() ? fieldName : label);
    }
    return labels;
  }

  private String normalizeSeverity(String value) {
    String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    return switch (normalized) {
      case "high", "medium", "low" -> normalized;
      default -> "medium";
    };
  }

  private String text(JsonNode node, String field) {
    if (node == null || !node.has(field) || node.get(field).isNull()) {
      return "";
    }
    JsonNode value = node.get(field);
    return value.isTextual() ? value.asText() : value.toString();
  }

  private String truncate(String value, int maxLength) {
    String trimmed = value == null ? "" : value.trim();
    return trimmed.length() <= maxLength ? trimmed : trimmed.substring(0, maxLength);
  }
}
