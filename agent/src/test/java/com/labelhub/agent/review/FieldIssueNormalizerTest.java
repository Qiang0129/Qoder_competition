package com.labelhub.agent.review;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;

class FieldIssueNormalizerTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private final FieldIssueNormalizer normalizer = new FieldIssueNormalizer(MAPPER);

  @Test
  void keepsKnownFieldsAndNormalizesValues() throws Exception {
    JsonNode schema = MAPPER.readTree("""
        {"fields":[{"fieldName":"text_1","label":"标题"},{"fieldName":"text_2","label":"描述"}]}
        """);
    JsonNode raw = MAPPER.readTree("""
        [
          {"fieldName":"text_1","severity":"HIGH","issueType":"missing","message":" 缺少标题 ","suggestion":"补充","evidence":"必填"},
          {"fieldName":"unknown","severity":"high","issueType":"x","message":"未知字段"},
          {"fieldName":"text_2","severity":"bad","issueType":"","message":"内容不一致"},
          {"fieldName":"text_1","severity":"low","issueType":"x","message":" "}
        ]
        """);

    ArrayNode result = normalizer.normalize(raw, schema);

    assertThat(result).hasSize(2);
    assertThat(result.get(0).path("fieldName").asText()).isEqualTo("text_1");
    assertThat(result.get(0).path("fieldLabel").asText()).isEqualTo("标题");
    assertThat(result.get(0).path("severity").asText()).isEqualTo("high");
    assertThat(result.get(0).path("issueType").asText()).isEqualTo("MISSING");
    assertThat(result.get(0).path("message").asText()).isEqualTo("缺少标题");
    assertThat(result.get(1).path("severity").asText()).isEqualTo("medium");
    assertThat(result.get(1).path("issueType").asText()).isEqualTo("OTHER");
  }

  @Test
  void dropsEverythingWhenSchemaHasNoFields() throws Exception {
    ArrayNode result = normalizer.normalize(
        MAPPER.readTree("[{\"fieldName\":\"text_1\",\"severity\":\"high\",\"issueType\":\"x\",\"message\":\"x\"}]"),
        MAPPER.readTree("{\"fields\":[]}"));

    assertThat(result).isEmpty();
  }

  @Test
  void capsAtFiftyIssues() throws Exception {
    JsonNode schema = MAPPER.readTree("{\"fields\":[{\"fieldName\":\"text_1\",\"label\":\"标题\"}]}");
    var issues = MAPPER.createArrayNode();
    for (int index = 0; index < 60; index++) {
      issues.addObject()
          .put("fieldName", "text_1")
          .put("severity", "low")
          .put("issueType", "format")
          .put("message", "问题 " + index);
    }

    ArrayNode result = normalizer.normalize(issues, schema);

    assertThat(result).hasSize(50);
  }
}
