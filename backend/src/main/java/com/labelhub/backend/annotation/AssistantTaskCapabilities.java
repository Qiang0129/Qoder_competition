package com.labelhub.backend.annotation;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** 基础任务只暴露标注必需能力；不通过任务标题猜测复杂度。 */
final class AssistantTaskCapabilities {
  private AssistantTaskCapabilities() {}
  static String resolve(JsonNode metadata, JsonNode fields) {
    String configured = metadata.path("assistantMode").asText("auto");
    if ("basic".equals(configured) || "review".equals(configured)) return configured;
    return leafCount(fields) > 3 || hasComplexField(fields) ? "review" : "basic";
  }
  static List<String> permissions(String mode) {
    return "review".equals(mode) ? List.of("read", "interact", "propose", "history", "skill", "review")
        : List.of("read", "interact", "propose");
  }
  private static int leafCount(JsonNode fields) {
    return (int) com.labelhub.backend.schema.SchemaFieldTree.flattenFieldList(fields).stream()
        .filter(field -> field.hasNonNull("fieldName"))
        .filter(field -> !List.of("group", "multi-tab", "show-item").contains(field.path("kind").asText()))
        .count();
  }
  private static boolean hasComplexField(JsonNode fields) {
    return com.labelhub.backend.schema.SchemaFieldTree.flattenFieldList(fields).stream()
        .anyMatch(field -> "json-editor".equals(field.path("kind").asText()));
  }
}
