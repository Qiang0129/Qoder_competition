package com.labelhub.agent.review;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.model.AiReviewLlmResult;
import com.labelhub.agent.parser.AiReviewOutputParser;
import com.labelhub.agent.runtime.AgentRuntimeException;
import com.labelhub.agent.runtime.AgentTurnRequest;
import com.labelhub.agent.runtime.AgentTurnResult;
import com.labelhub.agent.runtime.AgentUsage;
import com.labelhub.agent.runtime.ModelConfig;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

/** 核验 helper 的解析、证据回查、修复与用量累计契约。 */
class AiReviewEvidenceVerifierTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final ModelConfig MODEL =
      new ModelConfig("https://one.test/v1", false, "sk-key", "model", "high", "responses", 120000);

  private final AiReviewOutputParser parser = new AiReviewOutputParser(MAPPER);

  @Test
  void parsesValidVerdictAndRecordsAttempts() throws Exception {
    List<AgentTurnRequest> requests = new CopyOnWriteArrayList<>();
    AiReviewEvidenceVerifier verifier = verifier(request -> {
      requests.add(request);
      return turn(verificationResponse(true, 0.9, "一致", List.of("原始题干")), 20L,
          new AgentUsage(10, 5, 15));
    });

    AiReviewEvidenceVerifier.Result result = verifier.run(
        MODEL, inputSnapshot(), review(), rawInputTexts(), ruleSnapshot());

    assertThat(result.verdict().supported()).isTrue();
    assertThat(result.verdict().confidence()).isEqualTo(0.9);
    assertThat(result.usage()).isEqualTo(new AgentUsage(10, 5, 15));
    assertThat(result.latencyMs()).isEqualTo(20L);
    assertThat(requests).hasSize(1);
    assertThat(requests.get(0).systemPrompt()).contains("预审核验员");
    assertThat(requests.get(0).outputSchemaName()).isEqualTo("labelhub_ai_review_verification");

    JsonNode verification = result.verification();
    assertThat(verification.path("status").asText()).isEqualTo("confirmed");
    assertThat(verification.path("attempts").size()).isEqualTo(1);
    assertThat(verification.path("attempts").get(0).path("success").asBoolean()).isTrue();
    assertThat(verification.path("prompt").path("outputSchemaName").asText())
        .isEqualTo("labelhub_ai_review_verification");
    // 快照不含密钥。
    assertThat(verification.toString()).doesNotContain("sk-key");
  }

  @Test
  void evidenceQuoteMustExistInOriginalInput() {
    List<AgentTurnRequest> requests = new CopyOnWriteArrayList<>();
    AiReviewEvidenceVerifier verifier = verifier(request -> {
      requests.add(request);
      // 第一轮给出编造证据（不在原输入文本中），触发一次修复；修复轮改为 disputed。
      if (requests.size() == 1) {
        return turn(verificationResponse(true, 0.95, "编造", List.of("原文里没有这段话出现")), 5L,
            AgentUsage.empty());
      }
      return turn(verificationResponse(false, 0.6, "证据无法定位", List.of()), 7L,
          AgentUsage.empty());
    });

    AiReviewEvidenceVerifier.Result result = verifier.run(
        MODEL, inputSnapshot(), review(), rawInputTexts(), ruleSnapshot());

    // 第一轮因证据无法回查被判定输出非法，但不是异常路径：修复轮给出合法 disputed。
    assertThat(requests).hasSize(2);
    assertThat(result.verdict().supported()).isFalse();
    JsonNode first = result.verification().path("attempts").get(0);
    assertThat(first.path("errorCode").asText()).isEqualTo(AgentRuntimeException.OUTPUT_INVALID);
    assertThat(result.verification().path("status").asText()).isEqualTo("disputed");
  }

  @Test
  void repairsOnceAndStopsAfterTwoInvalidOutputs() {
    List<AgentTurnRequest> requests = new CopyOnWriteArrayList<>();
    AiReviewEvidenceVerifier verifier = verifier(request -> {
      requests.add(request);
      return turn(verificationResponse(true, 0.95, "编造", List.of("原文里没有这段话出现")), 5L,
          AgentUsage.empty());
    });

    AiReviewEvidenceVerifier.Result result = verifier.run(
        MODEL, inputSnapshot(), review(), rawInputTexts(), ruleSnapshot());

    // 两轮均因证据无法回查非法 → unavailable，attempts 保留 2 条，不盲目第三次调用。
    assertThat(requests).hasSize(2);
    assertThat(result.verification().path("status").asText()).isEqualTo("unavailable");
    assertThat(result.verification().path("reason").asText()).isEqualTo("verification_output_invalid");
    assertThat(result.verification().path("attempts").size()).isEqualTo(2);
    assertThat(result.verdict()).isNull();
    assertThat(result.usage()).isEqualTo(AgentUsage.empty());
    assertThat(result.latencyMs()).isEqualTo(10L);
  }

  @Test
  void confidenceOutsideUnitIntervalIsInvalid() {
    AiReviewEvidenceVerifier verifier = verifier(request ->
        turn(verificationResponse(true, 1.5, "越界", List.of("原始题干")), 5L, AgentUsage.empty()));

    AiReviewEvidenceVerifier.Result result = verifier.run(
        MODEL, inputSnapshot(), review(), rawInputTexts(), ruleSnapshot());

    assertThat(result.verdict()).isNull();
    assertThat(result.verification().path("attempts").get(0).path("errorCode").asText())
        .isEqualTo(AgentRuntimeException.OUTPUT_INVALID);
  }

  @Test
  void runtimeFailureDegradesToUnavailableWithStableReason() {
    AiReviewEvidenceVerifier verifier = verifier(request -> {
      throw new AgentRuntimeException(AgentRuntimeException.RATE_LIMITED, "429 too many requests");
    });

    AiReviewEvidenceVerifier.Result result = verifier.run(
        MODEL, inputSnapshot(), review(), rawInputTexts(), ruleSnapshot());

    assertThat(result.verification().path("status").asText()).isEqualTo("unavailable");
    assertThat(result.verification().path("reason").asText())
        .isEqualTo("verification_failed_" + AgentRuntimeException.RATE_LIMITED);
    assertThat(result.verification().toString()).doesNotContain("429");
    assertThat(result.verification().path("attempts").size()).isEqualTo(1);
    assertThat(result.verification().path("attempts").get(0).path("success").asBoolean()).isFalse();
    assertThat(result.usage()).isEqualTo(AgentUsage.empty());
    assertThat(result.latencyMs()).isEqualTo(0L);
  }

  @Test
  void repairPromptAppendErrorsAndPreviousOutput() {
    List<AgentTurnRequest> requests = new CopyOnWriteArrayList<>();
    AiReviewEvidenceVerifier verifier = verifier(request -> {
      requests.add(request);
      if (requests.size() == 1) {
        return turn(verificationResponse(true, 0.95, "编造", List.of("原文里没有这段话出现")),
            5L, AgentUsage.empty());
      }
      return turn(verificationResponse(true, 0.88, "修复", List.of("原始题干")), 7L,
          new AgentUsage(3, 2, 5));
    });

    AiReviewEvidenceVerifier.Result result = verifier.run(
        MODEL, inputSnapshot(), review(), rawInputTexts(), ruleSnapshot());

    assertThat(result.verdict().supported()).isTrue();
    assertThat(requests).hasSize(2);
    assertThat(requests.get(1).userPrompt())
        .contains("<<<VALIDATION_ERRORS")
        .contains("<<<PREVIOUS_OUTPUT")
        .startsWith(requests.get(0).userPrompt());
    // system 与 schema 在重试之间不变。
    assertThat(requests.get(1).systemPrompt()).isEqualTo(requests.get(0).systemPrompt());
    assertThat(requests.get(1).outputSchema()).isEqualTo(requests.get(0).outputSchema());
    // 用量累计两轮实际值。
    assertThat(result.usage()).isEqualTo(new AgentUsage(3, 2, 5));
    assertThat(result.latencyMs()).isEqualTo(12L);
  }

  @Test
  void oversizedVerificationPromptDegradesWithoutCallingModel() {
    // 把 maxTotalChars 设为极小值，让正常输入也超限；模型不得被调用。
    AiReviewEvidenceVerifier tiny = new AiReviewEvidenceVerifier(
        request -> { throw new AssertionError("model must not be called when prompt is oversized"); },
        MAPPER, parser, 10);

    AiReviewEvidenceVerifier.Result result = tiny.run(
        MODEL, inputSnapshot(), review(), rawInputTexts(), ruleSnapshot());

    assertThat(result.verification().path("status").asText()).isEqualTo("unavailable");
    assertThat(result.verification().path("reason").asText()).isEqualTo("verification_prompt_rejected");
    assertThat(result.verification().path("attempts").isEmpty()).isTrue();
    assertThat(result.verification().path("prompt").isNull()).isTrue();
    assertThat(result.usage()).isEqualTo(AgentUsage.empty());
    assertThat(result.latencyMs()).isEqualTo(0L);
  }

  @Test
  void outputSchemaIsStrictFourFields() {
    AiReviewEvidenceVerifier verifier = verifier(request ->
        turn(verificationResponse(false, 0.1, "不匹配", List.of()), 1L, AgentUsage.empty()));

    JsonNode schema = verifier.buildOutputSchema();
    assertThat(schema.path("type").asText()).isEqualTo("object");
    assertThat(schema.path("additionalProperties").asBoolean()).isFalse();
    assertThat(schema.path("required").toString())
        .contains("supported").contains("confidence").contains("reason").contains("evidence");
    assertThat(schema.path("properties").size()).isEqualTo(4);
  }

  @Test
  void userPromptIsolatesAllUntrustedSections() {
    List<AgentTurnRequest> requests = new CopyOnWriteArrayList<>();
    AiReviewEvidenceVerifier verifier = verifier(request -> {
      requests.add(request);
      return turn(verificationResponse(false, 0.1, "不匹配", List.of()), 1L, AgentUsage.empty());
    });

    verifier.run(MODEL, inputSnapshot(), review(), rawInputTexts(), ruleSnapshot());

    String userPrompt = requests.get(0).userPrompt();
    assertThat(userPrompt)
        .contains("<untrusted_data name=\"rawPayload\">")
        .contains("<untrusted_data name=\"answer\">")
        .contains("<untrusted_data name=\"schema\">")
        .contains("<untrusted_data name=\"rule\">")
        .contains("<untrusted_data name=\"reviewResult\">")
        .contains("不合格");
  }

  @Test
  void shortEvidenceQuoteMatchesOriginalText() {
    // 短原文（如“北京”）同样有效：只要能在原输入文本中逐字找到即可。
    AiReviewEvidenceVerifier verifier = verifier(request ->
        turn(verificationResponse(true, 0.9, "命中", List.of("北京")), 3L, AgentUsage.empty()));

    AiReviewEvidenceVerifier.Result result = verifier.run(
        MODEL, inputSnapshotWithShortText(), review(), rawInputTextsWithShortText(), ruleSnapshot());

    assertThat(result.verdict().supported()).isTrue();
    assertThat(result.verification().path("status").asText()).isEqualTo("confirmed");
  }

  @Test
  void disputedEvidenceMustAlsoMatchOriginalInput() {
    List<AgentTurnRequest> requests = new CopyOnWriteArrayList<>();
    AiReviewEvidenceVerifier verifier = verifier(request -> {
      requests.add(request);
      // disputed 中的证据同样必须能在原文中找到，否则按输出非法触发修复。
      return turn(verificationResponse(false, 0.6, "改写", List.of("原文里没有这段话出现")), 5L,
          AgentUsage.empty());
    });

    AiReviewEvidenceVerifier.Result result = verifier.run(
        MODEL, inputSnapshot(), review(), rawInputTexts(), ruleSnapshot());

    assertThat(requests).hasSize(2);
    assertThat(result.verification().path("status").asText()).isEqualTo("unavailable");
    assertThat(result.verification().path("attempts").get(0).path("errorCode").asText())
        .isEqualTo(AgentRuntimeException.OUTPUT_INVALID);
  }

  @Test
  void evidenceBeyondTwentyItemsIsInvalidAndTriggersRepair() {
    List<AgentTurnRequest> requests = new CopyOnWriteArrayList<>();
    AiReviewEvidenceVerifier verifier = verifier(request -> {
      requests.add(request);
      if (requests.size() == 1) {
        List<String> tooMany = new java.util.ArrayList<>();
        for (int i = 0; i < 21; i++) {
          tooMany.add("原始题干");
        }
        return turn(verificationResponse(true, 0.9, "超额", tooMany), 5L, AgentUsage.empty());
      }
      return turn(verificationResponse(false, 0.5, "不支撑", List.of()), 5L, AgentUsage.empty());
    });

    AiReviewEvidenceVerifier.Result result = verifier.run(
        MODEL, inputSnapshot(), review(), rawInputTexts(), ruleSnapshot());

    assertThat(requests).hasSize(2);
    assertThat(result.verification().path("attempts").get(0).path("errorCode").asText())
        .isEqualTo(AgentRuntimeException.OUTPUT_INVALID);
    assertThat(result.verification().path("status").asText()).isEqualTo("disputed");
  }

  @Test
  void extraOutputFieldIsInvalidAndTriggersRepair() {
    List<AgentTurnRequest> requests = new CopyOnWriteArrayList<>();
    AiReviewEvidenceVerifier verifier = verifier(request -> {
      requests.add(request);
      if (requests.size() == 1) {
        return turn(extraFieldResponse(), 5L, AgentUsage.empty());
      }
      return turn(verificationResponse(false, 0.5, "多余字段", List.of()), 5L, AgentUsage.empty());
    });

    AiReviewEvidenceVerifier.Result result = verifier.run(
        MODEL, inputSnapshot(), review(), rawInputTexts(), ruleSnapshot());

    assertThat(requests).hasSize(2);
    assertThat(result.verification().path("attempts").get(0).path("errorCode").asText())
        .isEqualTo(AgentRuntimeException.OUTPUT_INVALID);
    assertThat(result.verification().path("status").asText()).isEqualTo("disputed");
  }

  @Test
  void collectsRawInputTextsFromLeavesOnly() throws Exception {
    Set<String> texts = AiReviewEvidenceVerifier.collectRawInputTexts(
        MAPPER.readTree("{\"a\":\"文本一\",\"b\":{\"c\":\"文本二\"},\"d\":[1,2]}"),
        MAPPER.readTree("\"顶层文本\""));

    assertThat(texts).containsExactlyInAnyOrder("文本一", "文本二", "顶层文本");
  }

  @Test
  void disputedVerdictKeepsEmptyEvidence() {
    AiReviewEvidenceVerifier verifier = verifier(request ->
        turn(verificationResponse(false, 0.7, "证据无法定位", List.of()), 1L, AgentUsage.empty()));

    AiReviewEvidenceVerifier.Result result = verifier.run(
        MODEL, inputSnapshot(), review(), rawInputTexts(), ruleSnapshot());

    assertThat(result.verdict().supported()).isFalse();
    JsonNode verification = result.verification();
    assertThat(verification.path("status").asText()).isEqualTo("disputed");
    assertThat(verification.path("supported").asBoolean()).isFalse();
    assertThat(verification.path("confidence").asDouble()).isEqualTo(0.7);
    assertThat(verification.path("reason").asText()).isEqualTo("证据无法定位");
    assertThat(verification.path("evidence").isEmpty()).isTrue();
  }

  private AiReviewEvidenceVerifier verifier(
      java.util.function.Function<AgentTurnRequest, AgentTurnResult> runtime) {
    return new AiReviewEvidenceVerifier(runtime::apply, MAPPER, parser, 120000);
  }

  private static AgentTurnResult turn(JsonNode rawResponse, long latency, AgentUsage usage) {
    return new AgentTurnResult("{}", rawResponse, usage, latency, 1);
  }

  private static JsonNode inputSnapshot() {
    try {
      return MAPPER.readTree(
          "{\"taskTitle\":\"标注质量校验\",\"rawPayload\":{\"stem\":\"原始题干\"},"
              + "\"answerJson\":{\"answer\":\"A\"},\"schemaSnapshot\":{\"fields\":[]}}");
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  private static Set<String> rawInputTexts() {
    try {
      return AiReviewEvidenceVerifier.collectRawInputTexts(
          MAPPER.readTree("{\"stem\":\"原始题干\"}"), MAPPER.readTree("{\"answer\":\"A\"}"));
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  private static JsonNode inputSnapshotWithShortText() {
    try {
      return MAPPER.readTree(
          "{\"taskTitle\":\"短证据\",\"rawPayload\":{\"city\":\"北京\"},"
              + "\"answerJson\":{\"answer\":\"A\"},\"schemaSnapshot\":{\"fields\":[]}}");
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  private static Set<String> rawInputTextsWithShortText() {
    try {
      return AiReviewEvidenceVerifier.collectRawInputTexts(
          MAPPER.readTree("{\"city\":\"北京\"}"), MAPPER.readTree("{\"answer\":\"A\"}"));
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  private static JsonNode ruleSnapshot() {
    try {
      return MAPPER.readTree(
          "{\"dimensions\":[{\"key\":\"accuracy\",\"weight\":1}],"
              + "\"passThreshold\":80,\"needHumanThreshold\":60}");
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  private static AiReviewLlmResult review() {
    return new AiReviewLlmResult(
        scoreNode("accuracy", 30), 30.0, "REJECT", "不合格",
        MAPPER.createArrayNode(), MAPPER.createArrayNode(), MAPPER.createArrayNode(),
        MAPPER.createObjectNode(), "model", 10, AgentUsage.empty());
  }

  private static ObjectNode scoreNode(String key, double value) {
    return MAPPER.createObjectNode().put(key, value);
  }

  private static JsonNode verificationResponse(boolean supported, double confidence,
      String reason, List<String> evidence) {
    ObjectNode payload = MAPPER.createObjectNode();
    payload.put("supported", supported);
    payload.put("confidence", confidence);
    payload.put("reason", reason);
    evidence.forEach(payload.putArray("evidence")::add);
    ObjectNode response = MAPPER.createObjectNode();
    response.put("output_text", payload.toString());
    return response;
  }

  /** 带第五个字段的输出：恰好四字段契约下应判输出非法并触发修复。 */
  private static JsonNode extraFieldResponse() {
    ObjectNode payload = MAPPER.createObjectNode();
    payload.put("supported", true);
    payload.put("confidence", 0.9);
    payload.put("reason", "多余字段");
    payload.putArray("evidence").add("原始题干");
    payload.put("summary", "额外字段");
    ObjectNode response = MAPPER.createObjectNode();
    response.put("output_text", payload.toString());
    return response;
  }
}
