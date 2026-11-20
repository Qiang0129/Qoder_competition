package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import jakarta.annotation.PreDestroy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 离线评估执行器：小并发、逐样本调用 Agent preview，单个失败不阻断整次运行。 */
@Component
public class AiReviewEvalExecutor {

  private static final Logger log = LoggerFactory.getLogger(AiReviewEvalExecutor.class);
  private static final int MAX_ERROR_CHARS = 1000;

  private final AiReviewEvalRepository evalRepository;
  private final AiReviewRepository aiReviewRepository;
  private final AiReviewPreviewClient previewClient;
  private final ObjectMapper objectMapper;
  private final AiReviewEvalProperties properties;
  private final TransactionTemplate transactionTemplate;
  private final ThreadPoolTaskExecutor taskExecutor;
  private final AiReviewScoringPolicy scoringPolicy = new AiReviewScoringPolicy();
  private final AiReviewVerificationPolicy verificationPolicy = new AiReviewVerificationPolicy();

  public AiReviewEvalExecutor(
      AiReviewEvalRepository evalRepository,
      AiReviewRepository aiReviewRepository,
      AiReviewPreviewClient previewClient,
      ObjectMapper objectMapper,
      AiReviewEvalProperties properties,
      PlatformTransactionManager transactionManager) {
    this.evalRepository = evalRepository;
    this.aiReviewRepository = aiReviewRepository;
    this.previewClient = previewClient;
    this.objectMapper = objectMapper;
    this.properties = properties;
    this.transactionTemplate = new TransactionTemplate(transactionManager);
    this.taskExecutor = new ThreadPoolTaskExecutor();
    this.taskExecutor.setCorePoolSize(Math.max(1, properties.getPoolSize()));
    this.taskExecutor.setMaxPoolSize(Math.max(1, properties.getPoolSize()));
    this.taskExecutor.setQueueCapacity(Math.max(0, properties.getQueueCapacity()));
    this.taskExecutor.setThreadNamePrefix("ai-review-eval-");
    this.taskExecutor.initialize();
  }

  @EventListener(ApplicationReadyEvent.class)
  public void recoverInterruptedRuns() {
    int items = evalRepository.failInterruptedItems();
    int runs = evalRepository.failInterruptedRuns();
    if (items > 0 || runs > 0) {
      log.warn("ai review eval interrupted runs recovered, runs={}, items={}", runs, items);
    }
  }

  public void submit(long runId) {
    if (!properties.isEnabled()) {
      evalRepository.failUnfinishedItems(runId, "EVAL_DISABLED");
      evalRepository.finishRun(runId, "failed", null, "EVAL_DISABLED");
      return;
    }
    try {
      taskExecutor.execute(() -> execute(runId));
    } catch (RuntimeException exception) {
      log.error("ai review eval submit rejected, runId={}", runId, exception);
      evalRepository.failUnfinishedItems(runId, "EVAL_SUBMIT_REJECTED");
      evalRepository.finishRun(runId, "failed", null, "EVAL_SUBMIT_REJECTED");
    }
  }

  void execute(long runId) {
    Optional<AiReviewEvalRepository.EvalRunRecord> found = evalRepository.findRun(runId);
    if (found.isEmpty() || evalRepository.markRunRunning(runId) == 0) {
      return;
    }
    AiReviewEvalRepository.EvalRunRecord run = found.get();
    try {
      JsonNode context = readContext(runId);
      boolean gold = isGoldContext(context);
      for (AiReviewEvalRepository.EvalItemRecord item : evalRepository.listPendingItems(runId)) {
        if (gold) {
          executeGoldItem(run, item, context);
        } else {
          executeItem(run, item);
        }
      }
      List<AiReviewEvalRepository.EvalItemRecord> items = evalRepository.listItems(runId);
      ObjectNode summary;
      if (gold) {
        summary = AiReviewEvalSummaries.build(
            objectMapper,
            items,
            frozenHumanDecisionsForSummary(context),
            run.baselineVersion(),
            run.candidateVersion());
        summary.set("gold", AiReviewGoldEvaluationMetrics.build(objectMapper, items, context));
      } else {
        summary = AiReviewEvalSummaries.build(
            objectMapper,
            items,
            evalRepository.findLatestHumanDecisions(runId),
            run.baselineVersion(),
            run.candidateVersion());
      }
      evalRepository.finishRun(runId, "completed", writeJson(summary), null);
      log.info(
          "ai review eval completed, runId={}, ruleId={}, versions={}/{}",
          runId,
          run.ruleId(),
          run.baselineVersion(),
          run.candidateVersion());
    } catch (RuntimeException exception) {
      String error = errorSummary(exception);
      log.error("ai review eval failed, runId={}", runId, exception);
      evalRepository.failUnfinishedItems(runId, "EVAL_INTERRUPTED");
      evalRepository.finishRun(runId, "failed", null, error);
    }
  }

  private void executeItem(
      AiReviewEvalRepository.EvalRunRecord run,
      AiReviewEvalRepository.EvalItemRecord item) {
    try {
      AiReviewRepository.PreviewSampleRecord sample = aiReviewRepository
          .findPreviewSample(item.annotationId())
          .orElseThrow(() -> new IllegalStateException("eval sample is unavailable"));
      AiReviewRepository.AiReviewRuleVersionRecord version = aiReviewRepository
          .findRuleVersion(run.ruleId(), item.ruleVersion())
          .orElseThrow(() -> new IllegalStateException("eval rule version is unavailable"));
      // 执行器用 item 冻结的上下文，不重新检索；旧 item context=null 走无上下文路径。
      JsonNode contextSnapshot = readNullableJson(item.contextSnapshotJson());
      JsonNode payload = buildPayload(sample, version, contextSnapshot);
      JsonNode response = previewClient.preview(payload);
      JsonNode parsed = response.path("parsed");
      if (!parsed.isObject()) {
        throw new IllegalStateException("agent returned no parsed result");
      }
      JsonNode usage = response.path("usage");
      AiReviewExecutionSnapshots snapshots = new AiReviewExecutionSnapshots(objectMapper);
      JsonNode executionSnapshot = snapshots.validate(parsed.get("executionSnapshot"),
          snapshots.input(sample.taskTitle(), payload.get("rawPayload"), payload.get("answerJson"),
              payload.get("schemaSnapshot")),
          payload.get("ruleSnapshot"), contextSnapshot, textOrNull(parsed, "modelName"), "preview");
      snapshots.validateResponse(executionSnapshot, parsed.get("rawResponse"));
      // A/B 与生产 complete 同口径：按实际 rule/scores 独立重算并应用核验守卫，不保存 Agent 传的 decision。
      ScoredDecision scored = applyVerificationGuard(executionSnapshot, payload.get("ruleSnapshot"),
          parsed.get("scores"), parsed.get("riskFlags"), parsed.get("fieldIssues"));
      transactionTemplate.executeWithoutResult(status -> {
        evalRepository.markItemSuccess(
            item.id(),
            scored.decision(),
            scored.totalScore(),
            jsonOrNull(parsed.get("scores")),
            textOrNull(parsed, "comment"),
            jsonOrNull(parsed.get("riskFlags")),
            jsonOrNull(parsed.get("evidence")),
            jsonOrNull(parsed.get("fieldIssues")),
            intOrNull(usage, "inputTokens"),
            intOrNull(usage, "outputTokens"),
            intOrNull(usage, "totalTokens"),
            intOrNull(response, "latencyMs"),
            jsonOrNull(executionSnapshot));
        evalRepository.advanceRun(run.id(), false);
      });
    } catch (RuntimeException exception) {
      String error = errorSummary(exception);
      log.warn(
          "ai review eval item failed, runId={}, itemId={}, annotationId={}, reason={}",
          run.id(),
          item.id(),
          item.annotationId(),
          error);
      transactionTemplate.executeWithoutResult(status -> {
        evalRepository.markItemFailed(item.id(), error);
        evalRepository.advanceRun(run.id(), true);
      });
    }
  }

  /** 重算得到的确定性总分与最终裁决。 */
  private record ScoredDecision(double totalScore, String decision) {}

  /**
   * A/B 侧核验守卫：与 AiReviewService.complete 共用 AiReviewVerificationPolicy.apply。
   *
   * <p>评分必须由后端从实际 rule/scores 重算（校验失败按失败项处理），required 独立判定，
   * 最终裁决只允许保留系统裁决或降级 NEED_HUMAN_REVIEW，禁止持久化 Agent 伪造放行。
   */
  private ScoredDecision applyVerificationGuard(
      JsonNode executionSnapshot,
      JsonNode ruleSnapshot,
      JsonNode scores,
      JsonNode riskFlags,
      JsonNode fieldIssues
  ) {
    ObjectNode rule = ruleSnapshot.isObject() ? ((ObjectNode) ruleSnapshot).deepCopy() : null;
    if (rule == null) {
      throw new IllegalStateException("eval rule snapshot is not an object");
    }
    List<AiReviewDimension> dimensions = AiReviewRuleSnapshots.readDimensions(
        objectMapper, rule.path("dimensions").toString());
    double passThreshold = rule.path("passThreshold").asDouble(
        AiReviewScoringPolicy.DEFAULT_PASS_THRESHOLD);
    double needHumanThreshold = rule.path("needHumanThreshold").asDouble(
        AiReviewScoringPolicy.DEFAULT_NEED_HUMAN_THRESHOLD);
    AiReviewScoringPolicy.Result scoring =
        scoringPolicy.score(scores, dimensions, passThreshold, needHumanThreshold);
    // v1/null 快照由 apply 内部兼容，返回确定性基础裁决。
    return new ScoredDecision(
        scoring.totalScore(),
        verificationPolicy.apply(executionSnapshot, scoring.decision(), riskFlags, fieldIssues));
  }

  private JsonNode buildPayload(
      AiReviewRepository.PreviewSampleRecord sample,
      AiReviewRepository.AiReviewRuleVersionRecord version,
      JsonNode contextSnapshot) {
    String ruleSnapshot = AiReviewRuleSnapshots.write(
        objectMapper,
        AiReviewRuleSnapshots.toRuleRecord(version, sample.taskTitle()));
    ObjectNode payload = objectMapper.createObjectNode();
    payload.put("mode", "run");
    payload.put("taskTitle", sample.taskTitle());
    payload.set("rawPayload", readJson(sample.rawPayloadJson()));
    payload.set("answerJson", readJson(sample.answerJson()));
    payload.set("schemaSnapshot", readJson(sample.schemaSnapshotJson()));
    payload.set("ruleSnapshot", readJson(ruleSnapshot));
    if (contextSnapshot != null && !contextSnapshot.isNull()) {
      payload.set("contextSnapshot", contextSnapshot);
    }
    return payload;
  }

  private void executeGoldItem(
      AiReviewEvalRepository.EvalRunRecord run,
      AiReviewEvalRepository.EvalItemRecord item,
      JsonNode context) {
    try {
      JsonNode frozen = frozenSample(context, item.annotationId())
          .orElseThrow(() -> new IllegalStateException("gold sample context is unavailable"));
      JsonNode frozenInput = frozen.path("input");
      if (!frozenInput.isObject()) {
        throw new IllegalStateException("gold sample input is unavailable");
      }
      JsonNode manifestContext = frozen.get("context");
      if (manifestContext == null || !manifestContext.isObject()) {
        throw new IllegalStateException("gold sample context is unavailable");
      }
      AiReviewRepository.AiReviewRuleVersionRecord version = aiReviewRepository
          .findRuleVersion(run.ruleId(), item.ruleVersion())
          .orElseThrow(() -> new IllegalStateException("eval rule version is unavailable"));
      // item 冻结上下文必须与 manifest 冻结上下文 canonical hash 一致，且不可缺失。
      AiReviewExecutionSnapshots snapshots = new AiReviewExecutionSnapshots(objectMapper);
      JsonNode itemContext = readNullableJson(item.contextSnapshotJson());
      if (itemContext == null || itemContext.isNull()
          || !snapshots.hash(itemContext).equals(snapshots.hash(manifestContext))) {
        throw new IllegalStateException("gold item context does not match frozen manifest context");
      }
      JsonNode payload = buildGoldPayload(frozenInput, manifestContext, version);
      JsonNode response = previewClient.preview(payload);
      JsonNode parsed = response.path("parsed");
      if (!parsed.isObject()) {
        throw new IllegalStateException("agent returned no parsed result");
      }
      JsonNode usage = response.path("usage");
      JsonNode executionSnapshot = snapshots.validate(parsed.get("executionSnapshot"),
          frozenInput, payload.get("ruleSnapshot"), manifestContext,
          textOrNull(parsed, "modelName"), "preview");
      snapshots.validateResponse(executionSnapshot, parsed.get("rawResponse"));
      // gold 与 live 同口径：按实际 rule/scores 重算并应用核验守卫，不保存 Agent 自报 decision/totalScore。
      ScoredDecision scored = applyVerificationGuard(executionSnapshot, payload.get("ruleSnapshot"),
          parsed.get("scores"), parsed.get("riskFlags"), parsed.get("fieldIssues"));
      transactionTemplate.executeWithoutResult(status -> {
        evalRepository.markItemSuccess(
            item.id(),
            scored.decision(),
            scored.totalScore(),
            jsonOrNull(parsed.get("scores")),
            textOrNull(parsed, "comment"),
            jsonOrNull(parsed.get("riskFlags")),
            jsonOrNull(parsed.get("evidence")),
            jsonOrNull(parsed.get("fieldIssues")),
            intOrNull(usage, "inputTokens"),
            intOrNull(usage, "outputTokens"),
            intOrNull(usage, "totalTokens"),
            intOrNull(response, "latencyMs"),
            jsonOrNull(executionSnapshot));
        evalRepository.advanceRun(run.id(), false);
      });
    } catch (RuntimeException exception) {
      String error = errorSummary(exception);
      log.warn(
          "ai review eval item failed, runId={}, itemId={}, annotationId={}, reason={}",
          run.id(),
          item.id(),
          item.annotationId(),
          error);
      transactionTemplate.executeWithoutResult(status -> {
        evalRepository.markItemFailed(item.id(), error);
        evalRepository.advanceRun(run.id(), true);
      });
    }
  }

  private JsonNode buildGoldPayload(
      JsonNode frozenInput,
      JsonNode contextSnapshot,
      AiReviewRepository.AiReviewRuleVersionRecord version) {
    String ruleSnapshot = AiReviewRuleSnapshots.write(
        objectMapper,
        AiReviewRuleSnapshots.toRuleRecord(version, frozenInput.path("taskTitle").asText()));
    ObjectNode payload = objectMapper.createObjectNode();
    payload.put("mode", "run");
    payload.put("taskTitle", frozenInput.path("taskTitle").asText());
    payload.set("rawPayload", valueOrEmpty(frozenInput.get("rawPayload")));
    payload.set("answerJson", valueOrEmpty(frozenInput.get("answerJson")));
    payload.set("schemaSnapshot", valueOrEmpty(frozenInput.get("schemaSnapshot")));
    payload.set("ruleSnapshot", readJson(ruleSnapshot));
    if (contextSnapshot != null && !contextSnapshot.isNull()) {
      payload.set("contextSnapshot", contextSnapshot);
    }
    return payload;
  }

  private JsonNode valueOrEmpty(JsonNode value) {
    return value == null || value.isNull() || value.isMissingNode()
        ? objectMapper.createObjectNode() : value;
  }

  private JsonNode readContext(long runId) {
    String json = evalRepository.findEvaluationContext(runId).orElse(null);
    if (json == null || json.isBlank()) {
      return null;
    }
    JsonNode context;
    try {
      context = objectMapper.readTree(json);
    } catch (Exception exception) {
      throw new IllegalStateException("evaluation context is invalid", exception);
    }
    if (context == null || !context.isObject()
        || !"gold-eval-v1".equals(context.path("datasetVersion").asText())) {
      throw new IllegalStateException("evaluation context dataset version is unknown");
    }
    return context;
  }

  private boolean isGoldContext(JsonNode context) {
    return context != null
        && context.isObject()
        && "gold-eval-v1".equals(context.path("datasetVersion").asText());
  }

  private Optional<JsonNode> frozenSample(JsonNode context, long annotationId) {
    JsonNode samples = context.path("samples");
    if (!samples.isArray()) {
      return Optional.empty();
    }
    for (JsonNode sample : samples) {
      if (sample.path("annotationId").asLong(-1) == annotationId) {
        return Optional.of(sample);
      }
    }
    return Optional.empty();
  }

  private Map<Long, String> frozenHumanDecisionsForSummary(JsonNode context) {
    Map<Long, String> decisions = new HashMap<>();
    JsonNode samples = context.path("samples");
    if (samples.isArray()) {
      for (JsonNode sample : samples) {
        String human = sample.path("humanDecision").asText(null);
        if (human == null) {
          continue;
        }
        String normalized = "revise".equals(human) ? "return" : human;
        if ("approve".equals(normalized) || "return".equals(normalized)) {
          decisions.put(sample.path("annotationId").asLong(), normalized);
        }
      }
    }
    return decisions;
  }

  private JsonNode readJson(String json) {
    if (json == null || json.isBlank()) {
      return objectMapper.createObjectNode();
    }
    try {
      return objectMapper.readTree(json);
    } catch (Exception exception) {
      throw new IllegalStateException("stored json is invalid", exception);
    }
  }

  /** 冻结上下文允许为 NULL（旧 item），与 readJson 的“空转对象”语义不同。 */
  private JsonNode readNullableJson(String json) {
    if (json == null || json.isBlank()) {
      return null;
    }
    try {
      return objectMapper.readTree(json);
    } catch (Exception exception) {
      throw new IllegalStateException("stored context json is invalid", exception);
    }
  }

  private String writeJson(JsonNode node) {
    try {
      return objectMapper.writeValueAsString(node);
    } catch (Exception exception) {
      throw new IllegalStateException("eval summary cannot be serialized", exception);
    }
  }

  private static String textOrNull(JsonNode node, String field) {
    if (node == null || !node.hasNonNull(field)) {
      return null;
    }
    JsonNode value = node.get(field);
    return value.isTextual() ? value.asText() : value.toString();
  }

  private static Integer intOrNull(JsonNode node, String field) {
    if (node == null || !node.hasNonNull(field) || !node.get(field).isNumber()) {
      return null;
    }
    return node.get(field).asInt();
  }

  private static String jsonOrNull(JsonNode node) {
    return node == null || node.isNull() ? null : node.toString();
  }

  private static String errorSummary(Throwable exception) {
    String message;
    if (exception instanceof ApiException apiException) {
      String detail = apiException.getMessage() == null ? "" : apiException.getMessage();
      message = apiException.getCode() + (detail.isBlank() ? "" : ": " + detail);
    } else {
      message = exception.getMessage() == null
          ? exception.getClass().getSimpleName()
          : exception.getMessage();
    }
    return message.length() <= MAX_ERROR_CHARS ? message : message.substring(0, MAX_ERROR_CHARS);
  }

  @PreDestroy
  public void shutdown() {
    taskExecutor.shutdown();
  }
}
