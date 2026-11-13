package com.labelhub.agent.parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.model.AiReviewLlmResult;
import com.labelhub.agent.runtime.AgentUsage;
import org.junit.jupiter.api.Test;

class AiReviewOutputParserTest {

  private static final String VALID_JSON =
      "{\"scores\":{\"accuracy\":90},\"totalScore\":90,\"decision\":\"PASS\","
          + "\"comment\":\"ok\",\"riskFlags\":[],\"evidence\":[]}";

  private final ObjectMapper objectMapper = new ObjectMapper();
  private final AiReviewOutputParser parser = new AiReviewOutputParser(objectMapper);

  @Test
  void parsesMessageOutputTextWhenReasoningComesFirst() throws Exception {
    JsonNode response = objectMapper.readTree("""
        {
          "output": [
            {"type": "reasoning", "content": [{"type": "reasoning_text", "text": "We need think first"}]},
            {"type": "message", "content": [{"type": "output_text", "text": "%s"}]}
          ]
        }
        """.formatted(escape(VALID_JSON)));

    AiReviewLlmResult result = parser.parse(response, 12, "deepseek-flash", AgentUsage.empty());

    assertThat(result.decision()).isEqualTo("PASS");
    assertThat(result.totalScore()).isEqualTo(90);
    assertThat(result.scores().path("accuracy").asInt()).isEqualTo(90);
  }

  @Test
  void parsesFieldIssuesWhenPresent() throws Exception {
    String json = "{\"scores\":{\"accuracy\":40},\"totalScore\":40,\"decision\":\"REJECT\","
        + "\"comment\":\"字段有问题\",\"riskFlags\":[],\"evidence\":[],"
        + "\"fieldIssues\":[{\"fieldName\":\"text_1\",\"severity\":\"high\","
        + "\"issueType\":\"MISSING\",\"message\":\"缺少内容\"}]}";
    JsonNode response = objectMapper.readTree(
        "{\"output_text\": \"%s\"}".formatted(escape(json)));

    AiReviewLlmResult result = parser.parse(response, 12, "openai", AgentUsage.empty());

    assertThat(result.fieldIssues()).hasSize(1);
    assertThat(result.fieldIssues().get(0).path("fieldName").asText()).isEqualTo("text_1");
  }

  @Test
  void defaultsFieldIssuesToEmptyWhenMissing() throws Exception {
    JsonNode response = objectMapper.readTree(
        "{\"output_text\": \"%s\"}".formatted(escape(VALID_JSON)));

    AiReviewLlmResult result = parser.parse(response, 12, "openai", AgentUsage.empty());

    assertThat(result.fieldIssues()).isEmpty();
  }

  @Test
  void parsesTopLevelOutputText() throws Exception {
    JsonNode response = objectMapper.readTree(
        "{\"output_text\": \"%s\"}".formatted(escape(VALID_JSON)));

    AiReviewLlmResult result = parser.parse(response, 12, "openai", AgentUsage.empty());

    assertThat(result.decision()).isEqualTo("PASS");
  }

  @Test
  void parsesContentPartWithGenericTextType() throws Exception {
    JsonNode response = objectMapper.readTree("""
        {
          "output": [
            {"type": "message", "content": [{"type": "text", "text": "%s"}]}
          ]
        }
        """.formatted(escape(VALID_JSON)));

    AiReviewLlmResult result = parser.parse(response, 12, "compatible", AgentUsage.empty());

    assertThat(result.decision()).isEqualTo("PASS");
  }

  @Test
  void usesLastMessageWhenMultipleMessagesExist() throws Exception {
    String rejected = VALID_JSON.replace("PASS", "REJECT").replace("90", "20");
    JsonNode response = objectMapper.readTree("""
        {
          "output": [
            {"type": "message", "content": [{"type": "output_text", "text": "%s"}]},
            {"type": "message", "content": [{"type": "output_text", "text": "%s"}]}
          ]
        }
        """.formatted(escape(VALID_JSON), escape(rejected)));

    AiReviewLlmResult result = parser.parse(response, 12, "multi-message", AgentUsage.empty());

    assertThat(result.decision()).isEqualTo("REJECT");
    assertThat(result.totalScore()).isEqualTo(20);
  }

  @Test
  void rejectsResponseWithOnlyReasoningText() throws Exception {
    JsonNode response = objectMapper.readTree("""
        {
          "output": [
            {"type": "reasoning", "content": [{"type": "reasoning_text", "text": "thinking..."}]}
          ]
        }
        """);

    assertThatThrownBy(() -> parser.parse(response, 12, "reasoning-only", AgentUsage.empty()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("does not contain output text");
  }

  private static String escape(String value) {
    return value.replace("\\", "\\\\").replace("\"", "\\\"");
  }
}
