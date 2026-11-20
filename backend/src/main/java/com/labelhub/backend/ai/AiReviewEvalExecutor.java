package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import jakarta.annotation.PreDestroy;
import java.util.List;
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
      for (AiReviewEvalRepository.EvalItemRecord item : evalRepository.listPendingItems(runId)) {
        executeItem(run, item);
      }
      ObjectNode summary = AiReviewEvalSummaries.build(
          objectMapper,
          evalRepository.listItems(runId),
          evalRepository.findLatestHumanDecisions(runId),
          run.baselineVersion(),
          run.candidateVersion());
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
      JsonNode payload = buildPayload(sample, version);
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
          payload.get("ruleSnapshot"), textOrNull(parsed, "modelName"), "preview");
      snapshots.validateResponse(executionSnapshot, parsed.get("rawResponse"));
      transactionTemplate.executeWithoutResult(status -> {
        evalRepository.markItemSuccess(
            item.id(),
            textOrNull(parsed, "decision"),
            doubleOrNull(parsed, "totalScore"),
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

  private JsonNode buildPayload(
      AiReviewRepository.PreviewSampleRecord sample,
      AiReviewRepository.AiReviewRuleVersionRecord version) {
    AiReviewRepository.AiReviewRuleRecord snapshotRule = new AiReviewRepository.AiReviewRuleRecord(
        version.ruleId(),
        version.name(),
        version.scopeTaskId(),
        version.scopeTaskId() == null ? null : sample.taskTitle(),
        version.promptTemplate(),
        version.dimensionsJson(),
        version.passThreshold() == null ? 0D : version.passThreshold(),
        version.needHumanThreshold() == null ? 0D : version.needHumanThreshold(),
        version.maxRetry(),
        version.retryBackoffSec(),
        version.status(),
        version.version(),
        version.changedByName(),
        version.createdAt(),
        version.createdAt());
    String ruleSnapshot = AiReviewRuleSnapshots.write(objectMapper, snapshotRule);
    ObjectNode payload = objectMapper.createObjectNode();
    payload.put("mode", "run");
    payload.put("taskTitle", sample.taskTitle());
    payload.set("rawPayload", readJson(sample.rawPayloadJson()));
    payload.set("answerJson", readJson(sample.answerJson()));
    payload.set("schemaSnapshot", readJson(sample.schemaSnapshotJson()));
    payload.set("ruleSnapshot", readJson(ruleSnapshot));
    return payload;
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

  private static Double doubleOrNull(JsonNode node, String field) {
    if (node == null || !node.hasNonNull(field) || !node.get(field).isNumber()) {
      return null;
    }
    return node.get(field).asDouble();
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
