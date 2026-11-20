package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 人工反馈监督样本采集：在人工审核原事务内调用，缺上下文明确失败并随事务回滚，不吞异常。
 *
 * <p>采集范围：approve / return / revise；escalate 非最终监督信号，由调用方跳过。
 * 输入 provenance：有可用 AI 执行快照时冻结其 input（execution_snapshot）；
 * 无 AI 或快照缺失时用当次人工审核上下文构造输入并标记 human_review_capture，不假冒历史输入。
 */
@Service
public class AiReviewFeedbackCaptureService {

  static final String ERROR_FALSE_REJECT = "FALSE_REJECT";
  static final String ERROR_FALSE_PASS = "FALSE_PASS";
  static final String ERROR_FIELD_CORRECTION = "FIELD_CORRECTION";
  static final String ERROR_AGREEMENT = "AGREEMENT";
  static final String ERROR_NO_AI_REFERENCE = "NO_AI_REFERENCE";
  static final String ERROR_UNCLASSIFIED = "UNCLASSIFIED";
  static final String INPUT_SOURCE_EXECUTION_SNAPSHOT = "execution_snapshot";
  static final String INPUT_SOURCE_HUMAN_REVIEW_CAPTURE = "human_review_capture";

  private final AiReviewFeedbackRepository feedbackRepository;
  private final AiReviewRepository aiReviewRepository;
  private final ObjectMapper objectMapper;

  public AiReviewFeedbackCaptureService(
      AiReviewFeedbackRepository feedbackRepository,
      AiReviewRepository aiReviewRepository,
      ObjectMapper objectMapper) {
    this.feedbackRepository = feedbackRepository;
    this.aiReviewRepository = aiReviewRepository;
    this.objectMapper = objectMapper;
  }

  /**
   * 在原事务内采集人工审核监督样本。调用点：ReviewService 在 createHumanReview 之后。
   *
   * <p>必须运行在人工审核事务（annotation 锁内）中；人工审核创建时刻取自同一辅助查询
   * 返回的 human_reviews.created_at，缺失即失败，不得用应用时钟替代。
   *
   * @param reviewerId 人工审核人
   * @param roundNo 本次审核轮次（注释锁内生成的 roundNo）
   * @param annotationId 被审核的原 annotation（revise 时为旧 annotation，不是新修订行）
   * @param assignmentId assignment 归属
   * @param itemId item 归属
   * @param taskId task 归属
   * @param originalAnswerJson 原答案（annotation 当前冻结答案）
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void capture(
      long reviewerId,
      int roundNo,
      long annotationId,
      long assignmentId,
      long itemId,
      long taskId,
      String originalAnswerJson) {
    AiReviewFeedbackRepository.HumanReviewRecord review = feedbackRepository
        .findHumanReview(annotationId, reviewerId, roundNo)
        .orElseThrow(() -> missingContext(
            "AI_REVIEW_FEEDBACK_REVIEW_NOT_FOUND",
            "human review row is not visible in the current transaction"));
    String decision = normalizeDecision(review.decision());
    if (review.createdAt() == null) {
      throw missingContext(
          "AI_REVIEW_FEEDBACK_REVIEW_CREATED_AT_MISSING",
          "human review created_at is not available for feedback capture");
    }

    // 只关联人工审核创建时刻之前已出结论的成功 AI 结果，不关联后来产生的结果。
    AiReviewFeedbackRepository.SampleAiResultRecord aiResult =
        feedbackRepository.findAiResultForHumanReview(annotationId, review.createdAt()).orElse(null);

    JsonNode originalAnswer = readJson(originalAnswerJson);
    String diffJson = review.diffJson();
    JsonNode diff = diffJson == null || diffJson.isBlank() ? null : readJson(diffJson);
    if ("revise".equals(decision)) {
      if (diff == null || !diff.path("after").isObject() || !diff.path("changedFields").isArray()) {
        throw missingContext(
            "AI_REVIEW_FEEDBACK_REVISION_DIFF_INVALID",
            "revise capture requires a diff with after and changedFields");
      }
    }
    JsonNode changedFields = diff == null ? null : diff.path("changedFields");

    AiResultSnapshot aiSnapshot = aiResult == null ? null : freezeAiResult(aiResult);
    ObjectNode inputSnapshot = buildInputSnapshot(annotationId, aiResult, originalAnswerJson);

    List<String> errorTypes = classify(decision, aiResult == null ? null : aiResult.decision(), changedFields);
    String errorTypesJson = writeJson(objectMapper.valueToTree(errorTypes));

    Long ruleId = aiResult == null ? null : aiResult.ruleId();
    Integer ruleVersion = aiResult == null ? null : readRuleVersion(aiResult.ruleSnapshotJson());

    feedbackRepository.insertSample(
        review.id(),
        annotationId,
        assignmentId,
        itemId,
        taskId,
        aiResult == null ? null : aiResult.jobId(),
        ruleId,
        ruleVersion,
        decision,
        review.reason(),
        errorTypesJson,
        writeJson(originalAnswer),
        writeJsonIfPresent(diff, "after"),
        writeJsonIfPresent(diff, "changedFields"),
        writeJson(inputSnapshot),
        aiSnapshot == null ? null : writeJson(aiSnapshot.node()),
        inputSnapshot.path("provenanceSource").asText(INPUT_SOURCE_HUMAN_REVIEW_CAPTURE));
  }

  /**
   * 冻结 AI 结果正文：不保留 prompt/attempts（可能含敏感上下文）与模型凭据。
   *
   * <p>executionProvenance 只取安全字段（schemaVersion / capturedAt / source / identity /
   * hashes / 白名单内的 model），旧快照缺失时为 null。verification 是第 7 项校准的
   * 明确输入，只冻结 policyVersion / required / status / supported / confidence，
   * 不含 prompt / attempts / reason / evidence。
   */
  private AiResultSnapshot freezeAiResult(AiReviewFeedbackRepository.SampleAiResultRecord aiResult) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("jobId", Long.toString(aiResult.jobId()));
    node.put("decision", aiResult.decision());
    if (aiResult.totalScore() != null) {
      node.put("totalScore", aiResult.totalScore());
    }
    node.set("scores", readJson(aiResult.scoresJson()));
    node.put("comment", aiResult.comment() == null ? "" : aiResult.comment());
    node.set("riskFlags", readJson(aiResult.riskFlagsJson()));
    node.set("evidence", readJson(aiResult.evidenceJson()));
    node.set("fieldIssues", readJson(aiResult.fieldIssuesJson()));
    if (aiResult.modelName() != null) {
      node.put("modelName", aiResult.modelName());
    }
    if (aiResult.resultCreatedAt() != null) {
      node.put("resultCreatedAt", aiResult.resultCreatedAt().toString());
    }
    node.set("executionProvenance", executionProvenance(aiResult.executionSnapshotJson()));
    node.set("verification", verificationSummary(aiResult.executionSnapshotJson()));
    return new AiResultSnapshot(node);
  }

  /** 只读 provenance：白名单字段深拷贝，缺失/不可解析的旧快照返回 null。 */
  private JsonNode executionProvenance(String executionSnapshotJson) {
    JsonNode snapshot = readLenient(executionSnapshotJson);
    if (!snapshot.isObject() || snapshot.isEmpty()) {
      return null;
    }
    ObjectNode provenance = objectMapper.createObjectNode();
    for (String key : List.of("schemaVersion", "capturedAt", "source", "identity", "hashes")) {
      JsonNode value = snapshot.get(key);
      if (value != null && !value.isNull()) {
        provenance.set(key, value.deepCopy());
      }
    }
    JsonNode model = snapshot.path("model");
    if (model.isObject()) {
      ObjectNode safeModel = objectMapper.createObjectNode();
      for (String key : List.of("model", "reasoningEffort", "wireApi", "timeoutMs")) {
        JsonNode value = model.get(key);
        if (value != null && !value.isNull()) {
          safeModel.set(key, value.deepCopy());
        }
      }
      provenance.set("model", safeModel);
    }
    return provenance.isEmpty() ? null : provenance;
  }

  /** verification 摘要：校准输入字段，快照无 verification（旧 v1）时为 null。 */
  private JsonNode verificationSummary(String executionSnapshotJson) {
    JsonNode verification = readLenient(executionSnapshotJson).path("verification");
    if (!verification.isObject() || verification.isEmpty()) {
      return null;
    }
    ObjectNode summary = objectMapper.createObjectNode();
    for (String key : List.of("policyVersion", "required", "status", "supported", "confidence")) {
      JsonNode value = verification.get(key);
      if (value != null && !value.isNull()) {
        summary.set(key, value.deepCopy());
      }
    }
    return summary.isEmpty() ? null : summary;
  }

  /**
   * 构造输入快照：优先取 AI 执行快照的 input（与模型实际输入一致）；
   * 否则用人工审核时可用的标注/题目/Schema 冻结，标明 provenance 来源。
   */
  private ObjectNode buildInputSnapshot(
      long annotationId,
      AiReviewFeedbackRepository.SampleAiResultRecord aiResult,
      String originalAnswerJson) {
    if (aiResult != null && aiResult.executionSnapshotJson() != null && !aiResult.executionSnapshotJson().isBlank()) {
      JsonNode executionSnapshot = readLenient(aiResult.executionSnapshotJson());
      JsonNode input = executionSnapshot.path("input");
      if (input.isObject()) {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.set("input", input.deepCopy());
        snapshot.put("provenanceSource", INPUT_SOURCE_EXECUTION_SNAPSHOT);
        snapshot.put("jobId", Long.toString(aiResult.jobId()));
        return snapshot;
      }
    }
    AiReviewRepository.PreviewSampleRecord sample = aiReviewRepository.findPreviewSample(annotationId)
        .orElseThrow(() -> missingContext(
            "AI_REVIEW_FEEDBACK_SAMPLE_CONTEXT_MISSING",
            "annotation context is not available for feedback capture"));
    ObjectNode input = objectMapper.createObjectNode();
    input.put("taskTitle", sample.taskTitle());
    input.set("rawPayload", readJson(sample.rawPayloadJson()));
    input.set("answerJson", readJson(originalAnswerJson));
    input.set("schemaSnapshot", readJson(sample.schemaSnapshotJson()));
    ObjectNode snapshot = objectMapper.createObjectNode();
    snapshot.set("input", input);
    snapshot.put("provenanceSource", INPUT_SOURCE_HUMAN_REVIEW_CAPTURE);
    return snapshot;
  }

  /** 按确定事实分类；可多值；无其他分类时补 UNCLASSIFIED。 */
  List<String> classify(String humanDecision, String aiDecision, JsonNode changedFields) {
    LinkedHashSet<String> types = new LinkedHashSet<>();
    boolean hasAi = aiDecision != null && !aiDecision.isBlank();
    String ai = aiDecision == null ? "" : aiDecision.trim().toUpperCase(Locale.ROOT);
    String human = humanDecision == null ? "" : humanDecision.trim().toLowerCase(Locale.ROOT);
    if (hasAi) {
      if ("REJECT".equals(ai) && "approve".equals(human)) {
        types.add(ERROR_FALSE_REJECT);
      }
      if ("PASS".equals(ai) && ("return".equals(human) || "revise".equals(human))) {
        types.add(ERROR_FALSE_PASS);
      }
      if (("PASS".equals(ai) && "approve".equals(human)) || ("REJECT".equals(ai) && "return".equals(human))) {
        types.add(ERROR_AGREEMENT);
      }
    } else {
      // 无 AI 参考是独立事实，可与字段级修正并存。
      types.add(ERROR_NO_AI_REFERENCE);
    }
    // 字段级修正依据人工 diff 本身，不依赖是否有 AI 结果。
    if ("revise".equals(human) && changedFields != null && changedFields.isArray() && !changedFields.isEmpty()) {
      types.add(ERROR_FIELD_CORRECTION);
    }
    if (types.isEmpty()) {
      types.add(ERROR_UNCLASSIFIED);
    }
    return new ArrayList<>(types);
  }

  Integer readRuleVersion(String ruleSnapshotJson) {
    JsonNode snapshot = readJson(ruleSnapshotJson);
    JsonNode version = snapshot.path("version");
    return version.isNumber() && version.canConvertToInt() ? version.asInt() : null;
  }

  /** diff 子字段缺失（如旧数据无 after）时写 null，不写入占位空对象。 */
  private String writeJsonIfPresent(JsonNode diff, String field) {
    if (diff == null || !diff.has(field)) {
      return null;
    }
    return writeJson(diff.get(field));
  }

  private JsonNode readJson(String json) {
    if (json == null || json.isBlank()) {
      return objectMapper.createObjectNode();
    }
    try {
      return objectMapper.readTree(json);
    } catch (Exception exception) {
      throw missingContext("AI_REVIEW_FEEDBACK_JSON_INVALID", "feedback capture json is not readable");
    }
  }

  /** 历史执行快照解析失败时降级为人工审核上下文，不让旧格式阻塞采集。 */
  private JsonNode readLenient(String json) {
    try {
      return objectMapper.readTree(json);
    } catch (Exception exception) {
      return objectMapper.createObjectNode();
    }
  }

  private String writeJson(JsonNode node) {
    try {
      return objectMapper.writeValueAsString(node);
    } catch (Exception exception) {
      throw new IllegalStateException("failed to serialize feedback sample json", exception);
    }
  }

  private String normalizeDecision(String decision) {
    String normalized = decision == null ? "" : decision.trim().toLowerCase(Locale.ROOT);
    if (!List.of("approve", "return", "revise").contains(normalized)) {
      throw missingContext(
          "AI_REVIEW_FEEDBACK_DECISION_UNSUPPORTED",
          "feedback capture only supports approve/return/revise");
    }
    return normalized;
  }

  private ApiException missingContext(String code, String message) {
    // 失败随原事务回滚，不吞异常、不伪成功。
    return new ApiException(HttpStatus.CONFLICT, code, message);
  }

  private record AiResultSnapshot(ObjectNode node) {}
}
