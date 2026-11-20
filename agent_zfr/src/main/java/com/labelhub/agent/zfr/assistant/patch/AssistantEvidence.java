package com.labelhub.agent.zfr.assistant.patch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog;

/** 匹配仅表示引用存在，不表示模型的推理已经通过审核。 */
public final class AssistantEvidence {
  private AssistantEvidence() {}

  public static ObjectNode evidence(JsonNode input, AssignmentSnapshot snapshot, ObjectMapper mapper) {
    ObjectNode result = mapper.createObjectNode();
    if (!input.isObject()) throw new IllegalArgumentException("每条建议必须提供 evidence（quoted 或 insufficient）");
    String status = required(input, "status", 16);
    if ("insufficient".equals(status)) {
      if (!input.path("sourcePointer").asText("").isBlank() || !input.path("quote").asText("").isBlank())
        throw new IllegalArgumentException("证据不足时不要附带未校验的引用");
      result.put("status", status);
      String note = input.path("note").asText("缺少可引用原文，请人工核实");
      result.put("note", note.substring(0, Math.min(300, note.length())));
      return result;
    }
    if (!"quoted".equals(status)) throw new IllegalArgumentException("evidence.status 只能为 quoted 或 insufficient");
    String pointer = required(input, "sourcePointer", 300);
    String quote = required(input, "quote", 400);
    if (!pointer.startsWith("/")) throw new IllegalArgumentException("证据位置必须是题目 JSON Pointer");
    JsonNode source;
    try { source = snapshot.maskedRawPayload().at(pointer); }
    catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("证据位置无效"); }
    if (!source.isTextual() || masked(pointer, source.asText()) || !source.asText().contains(quote))
      throw new IllegalArgumentException("证据摘录不匹配当前题目可见原文");
    return result.put("status", "quoted").put("sourcePointer", pointer).put("quote", quote).put("sourceMatched", true);
  }

  public static JsonNode rule(JsonNode input, JsonNode field, String fieldName,
      AssistantSkillCatalog catalog, String owner, ObjectMapper mapper) {
    if (input.isMissingNode() || input.isNull()) return mapper.nullNode();
    String kind = required(input, "kind", 16);
    String quote = required(input, "quote", 400);
    ObjectNode result = mapper.createObjectNode().put("kind", kind).put("quote", quote);
    if ("field".equals(kind)) {
      if (!containsText(field, quote)) throw new IllegalArgumentException("规则摘录不匹配当前字段定义");
      return result.put("sourceMatched", true);
    }
    if (!"skill".equals(kind) || catalog == null) throw new IllegalArgumentException("规范依据无效");
    String name = required(input, "skillName", 64);
    String path = input.path("path").asText("SKILL.md");
    String version = required(input, "version", 64);
    String actualVersion;
    String content;
    if ("SKILL.md".equals(path)) {
      var skill = catalog.load(name, owner).orElseThrow(() -> new IllegalArgumentException("规范不存在"));
      actualVersion = skill.version(); content = skill.body();
      content = content.substring(0, Math.min(8000, content.length()));
    } else {
      var resource = catalog.resource(name, owner, path, fieldName, field.path("label").asText(""));
      actualVersion = resource.summary().version(); content = resource.content();
    }
    if (!actualVersion.equals(version)) throw new IllegalArgumentException("规范版本已变化，请重新读取依据");
    if (!content.contains(quote)) throw new IllegalArgumentException("规则摘录不匹配规范原文");
    return result.put("skillName", name).put("path", path).put("version", version).put("sourceMatched", true);
  }

  public static ArrayNode sources(AssignmentSnapshot snapshot, ObjectMapper mapper) {
    ArrayNode result = mapper.createArrayNode();
    appendSources(snapshot.maskedRawPayload(), "", result, 0);
    return result;
  }
  private static void appendSources(JsonNode node, String pointer, ArrayNode result, int depth) {
    if (result.size() >= 12 || depth > 8) return;
    if (node.isTextual() && !node.asText().isBlank() && !masked(pointer, node.asText())) {
      result.addObject().put("sourcePointer", pointer)
          .put("excerpt", node.asText().substring(0, Math.min(400, node.asText().length())));
    } else if (node.isObject()) {
      var fields = node.fields();
      while (fields.hasNext() && result.size() < 12) {
        var field = fields.next();
        appendSources(field.getValue(), pointer + "/" + field.getKey().replace("~", "~0").replace("/", "~1"), result, depth + 1);
      }
    } else if (node.isArray()) {
      for (int i = 0; i < node.size() && result.size() < 12; i++) appendSources(node.get(i), pointer + "/" + i, result, depth + 1);
    }
  }
  private static boolean masked(String pointer, String text) {
    return pointer.toLowerCase(java.util.Locale.ROOT).contains("media_url") || text.contains("[masked media url]");
  }
  private static boolean containsText(JsonNode node, String quote) {
    if (node.isTextual()) return node.asText().contains(quote);
    for (JsonNode child : node) if (containsText(child, quote)) return true;
    return false;
  }
  private static String required(JsonNode node, String key, int max) {
    JsonNode value = node.path(key);
    if (!value.isTextual() || value.asText().isBlank() || value.asText().length() > max)
      throw new IllegalArgumentException(key + " 必须是 1-" + max + " 字符");
    return value.asText();
  }
}
