package com.labelhub.agent.parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.model.AiReviewLlmResult;
import com.labelhub.agent.runtime.AgentRuntimeException;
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
        .isInstanceOfSatisfying(AgentRuntimeException.class, exception -> {
          assertThat(exception.errorCode()).isEqualTo(AgentRuntimeException.EMPTY_OUTPUT);
          assertThat(exception.retryable()).isTrue();
        });
  }

  @Test
  void parsesJsonInsideMarkdownFence() throws Exception {
    JsonNode response = outputText("```json\n" + VALID_JSON + "\n```");

    AiReviewLlmResult result = parser.parse(response, 12, "compatible", AgentUsage.empty());

    assertThat(result.decision()).isEqualTo("PASS");
  }

  @Test
  void parsesJsonSurroundedByProse() throws Exception {
    JsonNode response = outputText("这是预审结果：\n" + VALID_JSON + "\n以上。");

    AiReviewLlmResult result = parser.parse(response, 12, "compatible", AgentUsage.empty());

    assertThat(result.decision()).isEqualTo("PASS");
  }

  @Test
  void parsesJsonWithBracesInsideString() throws Exception {
    String json = VALID_JSON.replace("\"comment\":\"ok\"", "\"comment\":\"包含 { 和 } 的说明\"");
    JsonNode response = outputText("结果如下：\n" + json + "\n结束。");

    AiReviewLlmResult result = parser.parse(response, 12, "compatible", AgentUsage.empty());

    assertThat(result.comment()).isEqualTo("包含 { 和 } 的说明");
  }

  @Test
  void rejectsTextWithoutJsonObject() {
    JsonNode response = outputText("这里没有任何 JSON 对象");

    assertThatThrownBy(() -> parser.parse(response, 12, "compatible", AgentUsage.empty()))
        .isInstanceOfSatisfying(AgentRuntimeException.class, exception -> {
          assertThat(exception.errorCode()).isEqualTo(AgentRuntimeException.OUTPUT_INVALID);
          assertThat(exception.retryable()).isTrue();
        });
  }

  @Test
  void rejectsUnbalancedJson() {
    JsonNode response = outputText("{\"scores\": {\"accuracy\": 90}");

    assertThatThrownBy(() -> parser.parse(response, 12, "compatible", AgentUsage.empty()))
        .isInstanceOfSatisfying(AgentRuntimeException.class, exception ->
            assertThat(exception.errorCode()).isEqualTo(AgentRuntimeException.OUTPUT_INVALID));
  }

  private JsonNode outputText(String text) {
    ObjectNode response = objectMapper.createObjectNode();
    response.put("output_text", text);
    return response;
  }

  private static String escape(String value) {
    return value.replace("\\", "\\\\").replace("\"", "\\\"");
  }
}
