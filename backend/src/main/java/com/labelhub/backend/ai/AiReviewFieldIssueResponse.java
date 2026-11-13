package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

public record AiReviewFieldIssueResponse(
    String fieldName,
    String fieldLabel,
    String severity,
    String issueType,
    String message,
    String suggestion,
    String evidence) {

  private static final int MAX_ISSUES = 50;

  public static List<AiReviewFieldIssueResponse> fromJson(JsonNode node) {
    if (node == null || !node.isArray()) {
      return List.of();
    }
    List<AiReviewFieldIssueResponse> issues = new ArrayList<>();
    for (JsonNode item : node) {
      if (issues.size() >= MAX_ISSUES) {
        break;
      }
      if (item == null || !item.isObject()) {
        continue;
      }
      String fieldName = text(item, "fieldName");
      if (fieldName.isBlank()) {
        continue;
      }
      issues.add(new AiReviewFieldIssueResponse(
          fieldName,
          text(item, "fieldLabel"),
          normalizeSeverity(text(item, "severity")),
          text(item, "issueType"),
          text(item, "message"),
          textOrNull(item, "suggestion"),
          textOrNull(item, "evidence")));
    }
    return issues;
  }

  private static String text(JsonNode node, String field) {
    if (node == null || !node.has(field) || node.get(field).isNull()) {
      return "";
    }
    JsonNode value = node.get(field);
    return value.isTextual() ? value.asText().trim() : value.toString();
  }

  private static String textOrNull(JsonNode node, String field) {
    String value = text(node, field);
    return value.isBlank() ? null : value;
  }

  private static String normalizeSeverity(String value) {
    return switch (value == null ? "" : value.trim().toLowerCase(java.util.Locale.ROOT)) {
      case "high", "medium", "low" -> value.trim().toLowerCase(java.util.Locale.ROOT);
      default -> "medium";
    };
  }
}
