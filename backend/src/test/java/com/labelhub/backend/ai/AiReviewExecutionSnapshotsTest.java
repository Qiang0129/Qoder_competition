package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import org.junit.jupiter.api.Test;

class AiReviewExecutionSnapshotsTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final AiReviewExecutionSnapshots snapshots = new AiReviewExecutionSnapshots(mapper);
  private final ObjectNode input = snapshots.input("任务", mapper.createObjectNode(),
      mapper.createObjectNode().put("answer", "a"), mapper.createObjectNode());
  private final ObjectNode rule = mapper.createObjectNode().put("ruleId", "7").put("version", 1);

  @Test
  void acceptsLegacyNullAndReturnsDetachedValidSnapshot() {
    assertThat(snapshots.validate(null, input, rule, "model", "preview")).isNull();
    assertThat(snapshots.validate(mapper.nullNode(), input, rule, "model", "preview")).isNull();
    ObjectNode original = fixture();
    JsonNode result = validate(original);
    original.put("capturedAt", "changed");
    assertThat(result.path("capturedAt").asText()).isEqualTo("2026-11-20T08:00:00Z");
  }

  @Test
  void hashProtocolIgnoresKeyOrderButNotValuesOrArrayOrder() throws Exception {
    assertThat(snapshots.hash(mapper.readTree("{}")))
        .isEqualTo("44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a");
    assertThat(snapshots.hash(mapper.readTree("{\"a\":[2,1],\"z\":{\"b\":2,\"a\":1}}")))
        .isEqualTo(snapshots.hash(mapper.readTree("{\"z\":{\"a\":1,\"b\":2},\"a\":[2,1]}")))
        .isNotEqualTo(snapshots.hash(mapper.readTree("{\"z\":{\"a\":1,\"b\":2},\"a\":[1,2]}")));
  }

  @Test
  void rejectsTamperedHashAndUnknownVersion() {
    ObjectNode badHash = fixture();
    ((ObjectNode) badHash.get("hashes")).put("prompt", "0".repeat(64));
    rejected(badHash);
    rejected(fixture().put("schemaVersion", 2));
    rejected(fixture().put("capturedAt", "invalid"));
  }

  @Test
  void rejectsDifferentInputAndRuleEvenAfterRehashing() {
    ObjectNode changedInput = fixture();
    ((ObjectNode) changedInput.get("input")).put("taskTitle", "其他任务");
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, changedInput);
    rejected(changedInput);
    ObjectNode changedRule = fixture();
    ((ObjectNode) changedRule.get("rule")).put("version", 2);
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, changedRule);
    rejected(changedRule);
  }

  @Test
  void rejectsCredentialsAndMismatchedModelsEvenAfterRehashing() {
    for (String endpoint : new String[]{"https://user:pass@example.test/responses",
        "https://example.test/responses?key=private", "https://example.test/responses#secret"}) {
      ObjectNode candidate = fixture();
      ((ObjectNode) candidate.get("model")).put("endpoint", endpoint);
      AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, candidate);
      rejected(candidate);
    }
    ObjectNode credentials = fixture();
    ((ObjectNode) credentials.get("model")).put("apiKey", "private");
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, credentials);
    rejected(credentials);
    ObjectNode otherModel = fixture();
    ((ObjectNode) otherModel.get("model")).put("model", "other");
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, otherModel);
    rejected(otherModel);
  }

  @Test
  void rejectsChangedPolicyAndUnexpectedSource() {
    ObjectNode changed = fixture();
    ((ObjectNode) changed.get("scoring")).put("roundingDecimals", 2);
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, changed);
    rejected(changed);
    rejected(fixture().put("source", "job"));
    rejected(fixture().put("apiKey", "private"));
  }

  @Test
  void acceptsExactlyOneRepairWithVerifiablePromptsAndFailureCode() {
    ObjectNode root = fixture();
    ObjectNode first = (ObjectNode) root.path("attempts").get(0);
    first.put("success", false).put("errorCode", "AGENT_OUTPUT_INVALID");
    ObjectNode second = first.deepCopy();
    second.put("phase", "repair").put("success", true).put("userPrompt", "题目与答案\n修复错误");
    second.remove("errorCode");
    ((com.fasterxml.jackson.databind.node.ArrayNode) root.get("attempts")).add(second);
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, root);
    assertThat(validate(root).path("attempts").size()).isEqualTo(2);
    first.put("errorCode", "AGENT_TIMEOUT");
    rejected(root);
  }

  @Test
  void validatesJobIdentityAndRejectsForeignAnnotation() {
    ObjectNode root = fixture().put("source", "job");
    ((ObjectNode) root.get("identity")).put("taskId", "1").put("annotationId", "2").put("jobId", "3");
    snapshots.validate(root, input, rule, "model", "job");
    snapshots.validateIdentity(root, 1, 2, 3);
    assertThatThrownBy(() -> snapshots.validateIdentity(root, 1, 9, 3)).isInstanceOf(ApiException.class);
  }

  @Test
  void rejectsSnapshotWhoseFinalResponseDoesNotMatchStoredResult() {
    ObjectNode root = fixture();
    snapshots.validateResponse(root, root.path("attempts").get(0).get("rawResponse"));
    assertThatThrownBy(() -> snapshots.validateResponse(root, mapper.createObjectNode()))
        .isInstanceOf(ApiException.class);
  }

  @Test
  void acceptsV2NotRequiredAndKeepsInitialAttemptsUntouched() {
    ObjectNode root = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationNotRequired(mapper));
    JsonNode validated = validate(root);
    assertThat(validated.path("schemaVersion").asInt()).isEqualTo(2);
    assertThat(validated.path("attempts").size()).isEqualTo(1);
    assertThat(validated.path("verification").path("status").asText()).isEqualTo("not_required");
    // v1 的哈希集合在 v2 不再合法（缺第六个 verification 哈希）。
    ObjectNode missingHash = root.deepCopy();
    ((ObjectNode) missingHash.get("hashes")).remove("verification");
    rejected(missingHash);
  }

  @Test
  void acceptsV2ConfirmedWithVerifiableEvidence() {
    ObjectNode root = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            mapper, true, 0.9, "证据与原文一致", "a"));
    assertThat(validate(root).path("verification").path("supported").asBoolean()).isTrue();
  }

  @Test
  void acceptsV2DisputedAndBoundaryConfidences() {
    for (double confidence : new double[]{0D, 0.7999, 0.8, 1D}) {
      ObjectNode root = AiReviewExecutionSnapshotFixtures.withVerification(
          mapper, fixture(), input,
          AiReviewExecutionSnapshotFixtures.verificationDecided(
              mapper, false, confidence, "证据与初审结论矛盾", "a"));
      assertThat(validate(root).path("verification").path("confidence").asDouble())
          .isEqualTo(confidence);
    }
  }

  @Test
  void acceptsV2UnavailableWithOneOrTwoFailureAttempts() {
    // 1 条失败轮：真实 Agent 单轮超时，reason 用 verification_failed_ 拼白名单码。
    ObjectNode singleTimeout = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationUnavailable(
            mapper, "verification_failed_AGENT_TIMEOUT", "AGENT_TIMEOUT"));
    assertThat(validate(singleTimeout).path("verification").path("attempts").size()).isEqualTo(1);

    // 2 条失败轮：initial 输出非法触发修复，修复轮模型异常仍落库转人工。
    ObjectNode repairModelFailure = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationUnavailable(
            mapper, "verification_output_invalid",
            "AGENT_OUTPUT_INVALID", "AGENT_TIMEOUT"));
    assertThat(validate(repairModelFailure).path("verification").path("attempts").size())
        .isEqualTo(2);
  }

  @Test
  void acceptsV2PromptRejectedWithoutVerificationCall() {
    // Prompt 被守卫拒绝：prompt=null、attempts=[]、reason 固定为 verification_prompt_rejected。
    ObjectNode root = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationPromptRejected(mapper));
    JsonNode verification = validate(root).path("verification");
    assertThat(verification.path("status").asText()).isEqualTo("unavailable");
    assertThat(verification.path("reason").asText()).isEqualTo("verification_prompt_rejected");

    // prompt=null 但 reason 不是 prompt_rejected 的形状不合法。
    ObjectNode forged = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationPromptRejected(mapper));
    ((ObjectNode) forged.get("verification")).put("reason", "verification_failed_AGENT_TIMEOUT");
    AiReviewExecutionSnapshotFixtures.refreshVerificationOnly(mapper, forged);
    rejected(forged);

    // prompt=null 且 attempts 非空的形状不合法。
    ObjectNode withAttempt = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationPromptRejected(mapper));
    ObjectNode attempt = ((ArrayNode) ((ObjectNode) withAttempt.get("verification"))
        .putArray("attempts")).addObject();
    attempt.put("phase", "initial").put("userPrompt", "原输入与初审结果")
        .put("success", false).put("errorCode", "AGENT_TIMEOUT");
    AiReviewExecutionSnapshotFixtures.refreshAttemptHashes(mapper, withAttempt.get("verification"));
    AiReviewExecutionSnapshotFixtures.refreshVerificationOnly(mapper, withAttempt);
    rejected(withAttempt);
  }

  @Test
  void rejectsV2UnavailableReasonOutsideProtocol() {
    // reason 只允许 prompt_rejected、output_invalid 或 verification_failed_ 拼白名单码。
    for (String reason : new String[]{"AGENT_TIMEOUT", "verification_failed_AGENT_UNKNOWN",
        "verification_failed_", "自定义失败原因"}) {
      ObjectNode root = AiReviewExecutionSnapshotFixtures.withVerification(
          mapper, fixture(), input,
          AiReviewExecutionSnapshotFixtures.verificationUnavailable(
              mapper, reason, "AGENT_OUTPUT_INVALID"));
      rejected(root);
    }
  }

  @Test
  void acceptsV2EvidenceQuotesWithSurroundingWhitespace() {
    // 证据 strip 后在原文中匹配即可，不设最短长度门槛。
    ObjectNode root = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            mapper, true, 0.9, "证据与原文一致", " a "));
    assertThat(validate(root).path("verification").path("evidence").get(0).asText())
        .isEqualTo(" a ");

    // 短引用（低于旧的 4 字符门槛）同样合法。
    ObjectNode shortQuote = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            mapper, true, 0.9, "证据与原文一致", "a"));
    assertThat(validate(shortQuote).path("verification").path("evidence").size()).isEqualTo(1);
  }

  @Test
  void acceptsV2RepairAfterFailedVerificationAttempt() {
    ObjectNode verification = AiReviewExecutionSnapshotFixtures.verificationDecided(
        mapper, true, 0.9, "证据与原文一致", "a");
    ArrayNode attempts = (ArrayNode) verification.get("attempts");
    ObjectNode original = attempts.get(0).deepCopy();
    ObjectNode first = original.deepCopy();
    first.put("success", false).put("errorCode", "AGENT_OUTPUT_INVALID");
    first.remove("rawResponse");
    attempts.set(0, first);
    ObjectNode second = original.deepCopy();
    second.put("phase", "repair").put("userPrompt", "原输入与初审结果\n修复错误").put("success", true);
    attempts.add(second);
    AiReviewExecutionSnapshotFixtures.refreshAttemptHashes(mapper, verification);
    ObjectNode root = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input, verification);
    assertThat(validate(root).path("verification").path("attempts").size()).isEqualTo(2);
  }

  @Test
  void rejectsV2TamperedVerificationSummaryAndHash() {
    ObjectNode confirmed = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            mapper, true, 0.9, "证据与原文一致", "a"));

    ObjectNode confidence = confirmed.deepCopy();
    ((ObjectNode) confidence.get("verification")).put("confidence", 0.5);
    AiReviewExecutionSnapshotFixtures.refreshVerificationOnly(mapper, confidence);
    rejected(confidence);

    ObjectNode status = confirmed.deepCopy();
    ((ObjectNode) status.get("verification")).put("status", "disputed");
    AiReviewExecutionSnapshotFixtures.refreshVerificationOnly(mapper, status);
    rejected(status);

    ObjectNode badHash = confirmed.deepCopy();
    ((ObjectNode) badHash.get("hashes")).put("verification", "0".repeat(64));
    rejected(badHash);
  }

  @Test
  void rejectsV2FabricatedNotRequiredOrMissingVerification() {
    ObjectNode notRequired = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationNotRequired(mapper));
    // not_required 的 attempts 必须为空数组，不允许残留失败轮。
    ObjectNode withAttempt = notRequired.deepCopy();
    ((ObjectNode) withAttempt.get("verification")).putArray("attempts").addObject()
        .put("phase", "initial").put("userPrompt", "原输入与初审结果").put("success", false)
        .put("errorCode", "AGENT_TIMEOUT");
    AiReviewExecutionSnapshotFixtures.refreshVerificationOnly(mapper, withAttempt);
    rejected(withAttempt);

    // v2 缺 verification 整段直接拒绝。
    ObjectNode missing = fixture().put("schemaVersion", 2);
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, missing);
    rejected(missing);

    // v1 携带 verification 也不允许。
    ObjectNode v1WithVerification = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationNotRequired(mapper));
    v1WithVerification.put("schemaVersion", 1);
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, v1WithVerification);
    rejected(v1WithVerification);
  }

  @Test
  void rejectsV2EvidenceNotPresentInOriginalInput() {
    // 证据只引用初审理由或其他示例，不在 rawPayload/answerJson 的字符串叶节点中。
    ObjectNode root = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            mapper, true, 0.9, "证据与原文一致", "初审理由文本"), false);
    rejected(root);
  }

  @Test
  void rejectsV2ConfirmedWithoutEvidence() {
    // supported=true 必须有非空证据引用；disputed 无证据是合法形状。
    ObjectNode noEvidence = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(mapper, true, 0.9, "证据与原文一致"));
    rejected(noEvidence);

    ObjectNode disputedNoEvidence = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(mapper, false, 0.9, "证据与初审结论矛盾"));
    assertThat(validate(disputedNoEvidence).path("verification").path("supported").asBoolean())
        .isFalse();
  }

  @Test
  void rejectsV2ConfidenceOutOfRangeAndMissingNullFields() {
    ObjectNode above = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            mapper, true, 1.01, "证据与原文一致", "a"));
    rejected(above);

    ObjectNode blankReason = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            mapper, true, 0.9, "  ", "a"));
    rejected(blankReason);

    ObjectNode notRequired = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationNotRequired(mapper));
    ((ObjectNode) notRequired.get("verification")).remove("reason");
    AiReviewExecutionSnapshotFixtures.refreshVerificationOnly(mapper, notRequired);
    rejected(notRequired);
  }

  @Test
  void rejectsV2UnavailableEchoingCauseOrWithSuccessAttempt() {
    ObjectNode echo = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationUnavailable(
            mapper, "verification_failed_Connection reset by https://gateway.example/secret",
            "AGENT_TIMEOUT"));
    rejected(echo);

    ObjectNode withSuccess = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(mapper, true, 0.9, "成功", "a"));
    ((ObjectNode) withSuccess.get("verification")).put("status", "unavailable");
    AiReviewExecutionSnapshotFixtures.refreshVerificationOnly(mapper, withSuccess);
    rejected(withSuccess);
  }

  @Test
  void rejectsV2VerificationRepairAfterNonOutputFailure() {
    // 核验修复轮只允许在 initial 输出非法/为空后触发。
    ObjectNode verification = AiReviewExecutionSnapshotFixtures.verificationDecided(
        mapper, true, 0.9, "证据与原文一致", "a");
    ArrayNode attempts = (ArrayNode) verification.get("attempts");
    ObjectNode original = attempts.get(0).deepCopy();
    ObjectNode first = original.deepCopy();
    first.put("success", false).put("errorCode", "AGENT_TIMEOUT");
    first.remove("rawResponse");
    attempts.set(0, first);
    ObjectNode second = original.deepCopy();
    second.put("phase", "repair").put("userPrompt", "原输入与初审结果\n修复错误").put("success", true);
    attempts.add(second);
    AiReviewExecutionSnapshotFixtures.refreshAttemptHashes(mapper, verification);
    ObjectNode root = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input, verification);
    rejected(root);
  }

  @Test
  void rejectsV2VerificationOutputWithExtraModelFields() {
    // 成功轮模型 JSON 只允许 supported/confidence/reason/evidence 四字段。
    ObjectNode root = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            mapper, true, 0.9, "证据与原文一致", "a"));
    ObjectNode output = mapper.createObjectNode();
    output.put("supported", true).put("confidence", 0.9).put("reason", "证据与原文一致");
    output.putArray("evidence").add("a");
    output.put("verdict", "extra");
    ((ObjectNode) root.path("verification").path("attempts").get(0))
        .put("rawResponse", mapper.createObjectNode().put("output_text", output.toString()));
    AiReviewExecutionSnapshotFixtures.refreshVerificationOnly(mapper, root);
    rejected(root);
  }

  @Test
  void extractsVerificationOutputViaRecursiveFirstTextFallback() {
    // 无顶层 output_text 也无 message 项时，递归找首个 text，且跳过 reasoning。
    ObjectNode root = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            mapper, true, 0.9, "证据与原文一致", "a"));
    ObjectNode output = mapper.createObjectNode();
    output.put("supported", true).put("confidence", 0.9).put("reason", "证据与原文一致");
    output.putArray("evidence").add("a");
    ObjectNode response = mapper.createObjectNode();
    ArrayNode nested = response.putArray("items");
    ObjectNode reasoning = nested.addObject();
    reasoning.put("type", "reasoning");
    ((ArrayNode) reasoning.putArray("content")).addObject().put("text", "思考过程");
    ObjectNode holder = nested.addObject();
    holder.putObject("text").put("type", "text");
    ((ObjectNode) holder.get("text")).put("text", output.toString());
    ((ObjectNode) root.path("verification").path("attempts").get(0)).set("rawResponse", response);
    AiReviewExecutionSnapshotFixtures.refreshVerificationOnly(mapper, root);
    assertThat(validate(root).path("verification").path("status").asText()).isEqualTo("confirmed");
  }

  @Test
  void rejectsV2VerificationSuccessResponseMismatchingSummary() {
    ObjectNode root = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            mapper, true, 0.9, "证据与原文一致", "a"));
    // 成功轮响应里实际 supported=false，摘要却写 true。
    ObjectNode attempt = (ObjectNode) root.path("verification").path("attempts").get(0);
    ObjectNode output = mapper.createObjectNode();
    output.put("supported", false).put("confidence", 0.9).put("reason", "证据与原文一致");
    output.putArray("evidence").add("a");
    attempt.put("rawResponse", mapper.createObjectNode().put("output_text", output.toString()));
    AiReviewExecutionSnapshotFixtures.refreshVerificationOnly(mapper, root);
    rejected(root);

    // 响应文本不是 JSON，也无法与摘要关联。
    ObjectNode malformed = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            mapper, true, 0.9, "证据与原文一致", "a"));
    ((ObjectNode) malformed.path("verification").path("attempts").get(0))
        .put("rawResponse", mapper.createObjectNode().put("output_text", "不是JSON"));
    AiReviewExecutionSnapshotFixtures.refreshVerificationOnly(mapper, malformed);
    rejected(malformed);
  }

  @Test
  void acceptsV2ResponsesArrayTextExtraction() {
    ObjectNode root = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            mapper, true, 0.9, "证据与原文一致", "a"));
    ObjectNode output = mapper.createObjectNode();
    output.put("supported", true).put("confidence", 0.9).put("reason", "证据与原文一致");
    output.putArray("evidence").add("a");
    // Responses output[] 形式：reasoning 内容必须被跳过，取 message 的 content[].text。
    ObjectNode response = mapper.createObjectNode();
    ArrayNode outputArray = response.putArray("output");
    ObjectNode reasoning = outputArray.addObject();
    reasoning.put("type", "reasoning");
    ((ArrayNode) reasoning.putArray("content")).addObject().put("type", "text").put("text", "思考过程");
    ObjectNode message = outputArray.addObject();
    message.put("type", "message");
    ((ArrayNode) message.putArray("content")).addObject()
        .put("type", "output_text").put("text", output.toString());
    ((ObjectNode) root.path("verification").path("attempts").get(0)).set("rawResponse", response);
    AiReviewExecutionSnapshotFixtures.refreshVerificationOnly(mapper, root);
    assertThat(validate(root).path("verification").path("status").asText()).isEqualTo("confirmed");
  }

  @Test
  void rejectsV2VerificationPromptShapeViolations() {
    ObjectNode wrongSchemaName = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            mapper, true, 0.9, "证据与原文一致", "a"));
    ((ObjectNode) wrongSchemaName.path("verification").path("prompt"))
        .put("outputSchemaName", "labelhub_ai_review_result");
    AiReviewExecutionSnapshotFixtures.refreshVerificationOnly(mapper, wrongSchemaName);
    rejected(wrongSchemaName);

    ObjectNode extraKey = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input,
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            mapper, true, 0.9, "证据与原文一致", "a"));
    ((ObjectNode) extraKey.get("verification")).put("apiKey", "private");
    AiReviewExecutionSnapshotFixtures.refreshVerificationOnly(mapper, extraKey);
    rejected(extraKey);
  }

  @Test
  void acceptsV2ContextMatchingTrustedContext() {
    ObjectNode context = context();
    ObjectNode root = v2WithContext(context);

    assertThat(validateContext(root, context).path("context")).isEqualTo(context);
  }

  @Test
  void rejectsV2ContextWithMissingOrTamperedHash() {
    ObjectNode context = context();
    ObjectNode missing = v2WithContext(context);
    ((ObjectNode) missing.get("hashes")).remove("context");
    rejectedWithContext(missing, context);

    ObjectNode tampered = v2WithContext(context);
    ((ObjectNode) tampered.get("hashes")).put("context", "0".repeat(64));
    rejectedWithContext(tampered, context);
  }

  @Test
  void rejectsV2ContextWhoseContentDiffersFromTrustedContext() {
    ObjectNode context = context();
    // 快照自洽（哈希覆盖当前内容），但与可信上下文的 canonical 哈希不一致。
    ObjectNode root = v2WithContext(context);
    ObjectNode other = context.deepCopy().put("retrievalVersion", "tampered");
    rejectedWithContext(root, other);
  }

  @Test
  void rejectsMissingContextWhenTrustedContextIsFrozen() {
    ObjectNode v2 = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input, AiReviewExecutionSnapshotFixtures.verificationNotRequired(mapper));
    rejectedWithContext(v2, context());
  }

  @Test
  void rejectsOrphanContextHashWithoutContextNode() {
    ObjectNode v2 = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input, AiReviewExecutionSnapshotFixtures.verificationNotRequired(mapper));
    ((ObjectNode) v2.get("hashes")).put("context", snapshots.hash(context()));
    rejectedWithContext(v2, null);
  }

  @Test
  void rejectsV1CarryingContext() {
    ObjectNode root = fixture();
    root.set("context", context());
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, root);
    rejectedWithContext(root, context());
  }

  private ObjectNode v2WithContext(ObjectNode context) {
    ObjectNode v2 = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, fixture(), input, AiReviewExecutionSnapshotFixtures.verificationNotRequired(mapper));
    return AiReviewExecutionSnapshotFixtures.withContext(mapper, v2, context);
  }

  private ObjectNode context() {
    ObjectNode context = mapper.createObjectNode();
    context.put("retrievalVersion", "lexical-few-shot-v1");
    context.putArray("examples");
    return context;
  }

  private JsonNode validateContext(JsonNode candidate, JsonNode expectedContext) {
    return snapshots.validate(candidate, input, rule, expectedContext, "model", "preview");
  }

  private void rejectedWithContext(JsonNode candidate, JsonNode expectedContext) {
    assertThatThrownBy(() -> validateContext(candidate, expectedContext))
        .isInstanceOfSatisfying(ApiException.class,
            exception -> assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_SNAPSHOT"));
  }

  private ObjectNode fixture() {
    return AiReviewExecutionSnapshotFixtures.create(mapper, input, rule, "preview");
  }

  private JsonNode validate(JsonNode candidate) {
    return snapshots.validate(candidate, input, rule, "model", "preview");
  }

  private void rejected(JsonNode candidate) {
    assertThatThrownBy(() -> validate(candidate)).isInstanceOfSatisfying(ApiException.class,
        exception -> {
          assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_SNAPSHOT");
          assertThat(exception.getMessage()).doesNotContain("private", "secret", "题目与答案");
        });
  }
}
