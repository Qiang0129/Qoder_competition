package com.labelhub.backend.ai;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewEvalExecutorTest {

  private static final long RUN_ID = 99L;
  private static final long RULE_ID = 7L;
  private static final String GOLD_CONTEXT =
      "{\"retrievalVersion\":\"lexical-few-shot-v1\",\"examples\":[]}";

  @Mock
  private AiReviewEvalRepository evalRepository;

  @Mock
  private AiReviewRepository aiReviewRepository;

  @Mock
  private AiReviewPreviewClient previewClient;

  private AiReviewEvalExecutor executor;
  private ObjectMapper objectMapper;

  @BeforeEach
  void setUp() {
    objectMapper = new ObjectMapper();
    executor = new AiReviewEvalExecutor(
        evalRepository,
        aiReviewRepository,
        previewClient,
        objectMapper,
        new AiReviewEvalProperties(),
        transactionManager());
    when(evalRepository.findRun(RUN_ID)).thenReturn(Optional.of(run()));
    when(evalRepository.markRunRunning(RUN_ID)).thenReturn(1);
    when(evalRepository.listPendingItems(RUN_ID)).thenReturn(List.of(pendingItem()));
    when(aiReviewRepository.findPreviewSample(10L)).thenReturn(Optional.of(sample()));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(version(1)));
    when(evalRepository.listItems(RUN_ID)).thenReturn(List.of(successItem()));
    when(evalRepository.findLatestHumanDecisions(RUN_ID)).thenReturn(Map.of());
  }

  @Test
  void executeWritesResultAndFinishesRun() {
    when(previewClient.preview(any())).thenReturn(previewResponse());

    executor.execute(RUN_ID);

    verify(evalRepository).markItemSuccess(
        eq(1L), eq("PASS"), eq(90.0), any(), any(), any(), any(), any(),
        eq(10), eq(20), eq(30), eq(123), isNull());
    verify(evalRepository).advanceRun(RUN_ID, false);
    verify(evalRepository).finishRun(eq(RUN_ID), eq("completed"), anyString(), isNull());
  }

  @Test
  void singleItemFailureDoesNotFailRun() {
    when(aiReviewRepository.findPreviewSample(10L)).thenReturn(Optional.empty());

    executor.execute(RUN_ID);

    verify(evalRepository).markItemFailed(eq(1L), contains("eval sample is unavailable"));
    verify(evalRepository).advanceRun(RUN_ID, true);
    verify(evalRepository).finishRun(eq(RUN_ID), eq("completed"), anyString(), isNull());
  }

  @Test
  void previewFailureIsRecordedAsItemError() {
    when(previewClient.preview(any())).thenThrow(new ApiException(
        HttpStatus.GATEWAY_TIMEOUT,
        "AI_PREVIEW_TIMEOUT",
        "agent preview timed out"));

    executor.execute(RUN_ID);

    verify(evalRepository).markItemFailed(eq(1L), contains("AI_PREVIEW_TIMEOUT"));
    verify(evalRepository).finishRun(eq(RUN_ID), eq("completed"), anyString(), isNull());
  }

  @Test
  void startupRecoveryMarksInterruptedRunsAndItemsFailed() {
    when(evalRepository.failInterruptedItems()).thenReturn(2);
    when(evalRepository.failInterruptedRuns()).thenReturn(1);

    executor.recoverInterruptedRuns();

    verify(evalRepository).failInterruptedItems();
    verify(evalRepository).failInterruptedRuns();
  }

  @Test
  void savesExecutionSnapshotFromTheActualEvaluationPayload() throws Exception {
    when(previewClient.preview(any())).thenAnswer(invocation -> {
      JsonNode payload = invocation.getArgument(0);
      ObjectNode response = previewResponse();
      ObjectNode parsed = (ObjectNode) response.get("parsed");
      AiReviewExecutionSnapshots snapshots = new AiReviewExecutionSnapshots(objectMapper);
      ObjectNode snapshot = AiReviewExecutionSnapshotFixtures.create(objectMapper,
          snapshots.input(payload.path("taskTitle").asText(), payload.get("rawPayload"),
              payload.get("answerJson"), payload.get("schemaSnapshot")),
          payload.get("ruleSnapshot"), "preview");
      parsed.set("executionSnapshot", snapshot);
      parsed.put("modelName", "model");
      parsed.set("rawResponse", snapshot.path("attempts").get(0).get("rawResponse"));
      return response;
    });

    executor.execute(RUN_ID);

    ArgumentCaptor<String> snapshot = ArgumentCaptor.forClass(String.class);
    verify(evalRepository).markItemSuccess(eq(1L), eq("PASS"), eq(90.0), any(), any(), any(), any(),
        any(), eq(10), eq(20), eq(30), eq(123), snapshot.capture());
    assertThat(objectMapper.readTree(snapshot.getValue()).path("input").path("taskTitle").asText()).isEqualTo("任务");
  }

  /** 在实际评估 payload 基础上升级为 v2：规则 80/70，scores=40 → 系统 REJECT。 */
  private ObjectNode v2SnapshotFromPayload(
      JsonNode payload,
      ObjectNode verification) throws Exception {
    AiReviewExecutionSnapshots snapshots = new AiReviewExecutionSnapshots(objectMapper);
    ObjectNode input = snapshots.input(payload.path("taskTitle").asText(),
        payload.get("rawPayload"), payload.get("answerJson"), payload.get("schemaSnapshot"));
    ObjectNode snapshot = AiReviewExecutionSnapshotFixtures.create(objectMapper, input,
        payload.get("ruleSnapshot"), "preview");
    // eval 的 payload 无法回填，注入=false；证据 "a" 已存在于 answerJson={"answer":"a"}。
    return AiReviewExecutionSnapshotFixtures.withVerification(
        objectMapper, snapshot, input, verification, false);
  }

  @Test
  void recomputesDecisionFromActualRuleAndScoresInsteadOfAgentDecision() throws Exception {
    when(previewClient.preview(any())).thenAnswer(invocation -> {
      JsonNode payload = invocation.getArgument(0);
      ObjectNode response = previewResponse();
      ObjectNode parsed = (ObjectNode) response.get("parsed");
      // Agent 伪造高分 PASS；后端必须按 scores=40 重算出 REJECT 并应用守卫。
      parsed.put("decision", "PASS").put("totalScore", 95.0);
      parsed.putObject("scores").put("accuracy", 40);
      ObjectNode snapshot = v2SnapshotFromPayload(payload,
          AiReviewExecutionSnapshotFixtures.verificationDecided(
              objectMapper, true, 0.9, "证据与原文一致", "a"));
      parsed.set("executionSnapshot", snapshot);
      parsed.put("modelName", "model");
      parsed.set("rawResponse", snapshot.path("attempts").get(0).get("rawResponse"));
      return response;
    });

    executor.execute(RUN_ID);

    // confirmed & confidence>=0.8：保留重算后的系统 REJECT，总分按重算值落库。
    verify(evalRepository).markItemSuccess(eq(1L), eq("REJECT"), eq(40.0), any(), any(), any(),
        any(), any(), eq(10), eq(20), eq(30), eq(123), any());
  }

  @Test
  void lowConfidenceVerificationFallsBackToHumanWithoutForgedPass() throws Exception {
    when(previewClient.preview(any())).thenAnswer(invocation -> {
      JsonNode payload = invocation.getArgument(0);
      ObjectNode response = previewResponse();
      ObjectNode parsed = (ObjectNode) response.get("parsed");
      parsed.put("decision", "PASS").put("totalScore", 95.0);
      parsed.putObject("scores").put("accuracy", 40);
      ObjectNode snapshot = v2SnapshotFromPayload(payload,
          AiReviewExecutionSnapshotFixtures.verificationDecided(
              objectMapper, true, 0.5, "证据与原文一致", "a"));
      parsed.set("executionSnapshot", snapshot);
      parsed.put("modelName", "model");
      parsed.set("rawResponse", snapshot.path("attempts").get(0).get("rawResponse"));
      return response;
    });

    executor.execute(RUN_ID);

    verify(evalRepository).markItemSuccess(eq(1L), eq("NEED_HUMAN_REVIEW"), eq(40.0), any(), any(),
        any(), any(), any(), eq(10), eq(20), eq(30), eq(123), any());
  }

  @Test
  void forgedNotRequiredOnRejectSampleFailsOnlyThatItem() throws Exception {
    when(previewClient.preview(any())).thenAnswer(invocation -> {
      JsonNode payload = invocation.getArgument(0);
      ObjectNode response = previewResponse();
      ObjectNode parsed = (ObjectNode) response.get("parsed");
      parsed.put("decision", "PASS").put("totalScore", 95.0);
      parsed.putObject("scores").put("accuracy", 40);
      ObjectNode snapshot = v2SnapshotFromPayload(payload,
          AiReviewExecutionSnapshotFixtures.verificationNotRequired(objectMapper));
      parsed.set("executionSnapshot", snapshot);
      parsed.put("modelName", "model");
      parsed.set("rawResponse", snapshot.path("attempts").get(0).get("rawResponse"));
      return response;
    });

    executor.execute(RUN_ID);

    verify(evalRepository).markItemFailed(eq(1L), contains("INVALID_AI_REVIEW_SNAPSHOT"));
    verify(evalRepository).advanceRun(RUN_ID, true);
  }

  @Test
  void normalPassWithV2NotRequiredKeepsRecomputedDecision() throws Exception {
    when(previewClient.preview(any())).thenAnswer(invocation -> {
      JsonNode payload = invocation.getArgument(0);
      ObjectNode response = previewResponse();
      ObjectNode parsed = (ObjectNode) response.get("parsed");
      ObjectNode snapshot = v2SnapshotFromPayload(payload,
          AiReviewExecutionSnapshotFixtures.verificationNotRequired(objectMapper));
      parsed.set("executionSnapshot", snapshot);
      parsed.put("modelName", "model");
      parsed.set("rawResponse", snapshot.path("attempts").get(0).get("rawResponse"));
      return response;
    });

    executor.execute(RUN_ID);

    // scores=90 → 重算 PASS（90.0），not_required 与系统判定一致，保留。
    verify(evalRepository).markItemSuccess(eq(1L), eq("PASS"), eq(90.0), any(), any(), any(), any(),
        any(), eq(10), eq(20), eq(30), eq(123), any());
  }

  @Test
  void mismatchedSnapshotFailsOnlyTheCurrentEvaluationItem() {
    ObjectNode response = previewResponse();
    ((ObjectNode) response.get("parsed")).putObject("executionSnapshot").put("schemaVersion", 99);
    when(previewClient.preview(any())).thenReturn(response);

    executor.execute(RUN_ID);

    verify(evalRepository).markItemFailed(eq(1L), contains("INVALID_AI_REVIEW_SNAPSHOT"));
    verify(evalRepository).advanceRun(RUN_ID, true);
    verify(evalRepository).finishRun(eq(RUN_ID), eq("completed"), anyString(), isNull());
  }

  @Test
  void contextItemSnapshotCarriesContextIntoStoredResult() throws Exception {
    when(evalRepository.listPendingItems(RUN_ID)).thenReturn(List.of(pendingItemWithContext()));
    when(previewClient.preview(any())).thenAnswer(invocation -> {
      JsonNode payload = invocation.getArgument(0);
      ObjectNode response = previewResponse();
      ObjectNode parsed = (ObjectNode) response.get("parsed");
      ObjectNode snapshot = v2SnapshotFromPayload(payload,
          AiReviewExecutionSnapshotFixtures.verificationNotRequired(objectMapper));
      ObjectNode withContext = AiReviewExecutionSnapshotFixtures.withContext(
          objectMapper, snapshot, payload.get("contextSnapshot"));
      parsed.set("executionSnapshot", withContext);
      parsed.put("modelName", "model");
      parsed.set("rawResponse", withContext.path("attempts").get(0).get("rawResponse"));
      return response;
    });

    executor.execute(RUN_ID);

    ArgumentCaptor<JsonNode> sentPayload =
        ArgumentCaptor.forClass(JsonNode.class);
    verify(previewClient).preview(sentPayload.capture());
    assertThat(sentPayload.getValue().path("contextSnapshot").path("retrievalVersion").asText())
        .isEqualTo("lexical-few-shot-v1");

    ArgumentCaptor<String> storedSnapshot = ArgumentCaptor.forClass(String.class);
    verify(evalRepository).markItemSuccess(eq(1L), eq("PASS"), eq(90.0), any(), any(), any(), any(),
        any(), eq(10), eq(20), eq(30), eq(123), storedSnapshot.capture());
    assertThat(objectMapper.readTree(storedSnapshot.getValue())
        .path("context").path("retrievalVersion").asText()).isEqualTo("lexical-few-shot-v1");
  }

  @Test
  void contextItemFailsWhenAgentOmitsContextFromSnapshot() throws Exception {
    when(evalRepository.listPendingItems(RUN_ID)).thenReturn(List.of(pendingItemWithContext()));
    when(previewClient.preview(any())).thenAnswer(invocation -> {
      JsonNode payload = invocation.getArgument(0);
      ObjectNode response = previewResponse();
      ObjectNode parsed = (ObjectNode) response.get("parsed");
      // 快照合法但不携带上下文；item 已冻结上下文，缺失按当前 item 失败。
      ObjectNode snapshot = v2SnapshotFromPayload(payload,
          AiReviewExecutionSnapshotFixtures.verificationNotRequired(objectMapper));
      parsed.set("executionSnapshot", snapshot);
      parsed.put("modelName", "model");
      parsed.set("rawResponse", snapshot.path("attempts").get(0).get("rawResponse"));
      return response;
    });

    executor.execute(RUN_ID);

    verify(evalRepository).markItemFailed(eq(1L), contains("INVALID_AI_REVIEW_SNAPSHOT"));
    verify(evalRepository).advanceRun(RUN_ID, true);
  }

  @Test
  void goldExecutionUsesFrozenInputContextAndRecomputesDecision() throws Exception {
    when(evalRepository.findEvaluationContext(RUN_ID)).thenReturn(Optional.of(goldManifest(GOLD_CONTEXT)));
    when(evalRepository.listPendingItems(RUN_ID)).thenReturn(List.of(goldPendingItem(GOLD_CONTEXT)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(version(2)));
    when(evalRepository.listItems(RUN_ID)).thenReturn(List.of(goldSuccessItem()));
    when(previewClient.preview(any())).thenAnswer(invocation -> {
      JsonNode payload = invocation.getArgument(0);
      ObjectNode response = previewResponse();
      ObjectNode parsed = (ObjectNode) response.get("parsed");
      parsed.put("decision", "PASS").put("totalScore", 95.0);
      parsed.putObject("scores").put("accuracy", 40);
      AiReviewExecutionSnapshots snapshots = new AiReviewExecutionSnapshots(objectMapper);
      ObjectNode input = snapshots.input(payload.path("taskTitle").asText(),
          payload.get("rawPayload"), payload.get("answerJson"), payload.get("schemaSnapshot"));
      ObjectNode snapshot = AiReviewExecutionSnapshotFixtures.create(objectMapper, input,
          payload.get("ruleSnapshot"), "preview");
      snapshot = AiReviewExecutionSnapshotFixtures.withVerification(objectMapper, snapshot, input,
          AiReviewExecutionSnapshotFixtures.verificationDecided(
              objectMapper, true, 0.9, "证据与原文一致", "a"), false);
      snapshot = AiReviewExecutionSnapshotFixtures.withContext(
          objectMapper, snapshot, payload.get("contextSnapshot"));
      parsed.set("executionSnapshot", snapshot);
      parsed.put("modelName", "model");
      parsed.set("rawResponse", snapshot.path("attempts").get(0).get("rawResponse"));
      return response;
    });

    executor.execute(RUN_ID);

    verify(evalRepository).markItemSuccess(eq(1L), eq("REJECT"), eq(40.0), any(), any(), any(), any(),
        any(), eq(10), eq(20), eq(30), eq(123), any());
    verify(aiReviewRepository, never()).findPreviewSample(anyLong());
    verify(evalRepository, never()).findLatestHumanDecisions(anyLong());
    ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
    verify(evalRepository).finishRun(eq(RUN_ID), eq("completed"), summary.capture(), isNull());
    assertThat(objectMapper.readTree(summary.getValue()).has("gold")).isTrue();
    assertThat(objectMapper.readTree(summary.getValue()).path("gold").path("sampleCount").asInt())
        .isEqualTo(1);
  }

  @Test
  void goldItemContextMismatchFailsOnlyThatItem() {
    String mismatchedContext = "{\"retrievalVersion\":\"lexical-few-shot-v1\",\"examples\":[{\"x\":1}]}";
    when(evalRepository.findEvaluationContext(RUN_ID)).thenReturn(Optional.of(goldManifest(GOLD_CONTEXT)));
    when(evalRepository.listPendingItems(RUN_ID)).thenReturn(List.of(goldPendingItem(mismatchedContext)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(version(2)));
    when(evalRepository.listItems(RUN_ID)).thenReturn(List.of(goldSuccessItem()));

    executor.execute(RUN_ID);

    verify(evalRepository).markItemFailed(
        eq(1L), contains("gold item context does not match frozen manifest context"));
    verify(evalRepository).advanceRun(RUN_ID, true);
    verify(evalRepository).finishRun(eq(RUN_ID), eq("completed"), anyString(), isNull());
  }

  @Test
  void goldCorruptedManifestFailsRunInsteadOfFallingBackToLive() {
    when(evalRepository.findEvaluationContext(RUN_ID)).thenReturn(Optional.of("{not-json"));

    executor.execute(RUN_ID);

    verify(aiReviewRepository, never()).findPreviewSample(anyLong());
    verify(evalRepository).failUnfinishedItems(eq(RUN_ID), eq("EVAL_INTERRUPTED"));
    verify(evalRepository).finishRun(
        eq(RUN_ID), eq("failed"), isNull(), contains("evaluation context is invalid"));
  }

  @Test
  void goldUnknownDatasetVersionFailsRunInsteadOfFallingBackToLive() {
    when(evalRepository.findEvaluationContext(RUN_ID))
        .thenReturn(Optional.of("{\"datasetVersion\":\"other-v1\",\"samples\":[]}"));

    executor.execute(RUN_ID);

    verify(aiReviewRepository, never()).findPreviewSample(anyLong());
    verify(evalRepository).finishRun(
        eq(RUN_ID), eq("failed"), isNull(), contains("dataset version is unknown"));
  }

  private ObjectNode previewResponse() {
    ObjectNode root = objectMapper.createObjectNode();
    ObjectNode parsed = root.putObject("parsed");
    parsed.put("decision", "PASS");
    parsed.put("totalScore", 88.5);
    parsed.putObject("scores").put("accuracy", 90);
    parsed.putArray("riskFlags");
    parsed.putArray("evidence");
    parsed.putArray("fieldIssues");
    ObjectNode usage = root.putObject("usage");
    usage.put("inputTokens", 10);
    usage.put("outputTokens", 20);
    usage.put("totalTokens", 30);
    root.put("latencyMs", 123);
    return root;
  }

  private static AiReviewEvalRepository.EvalRunRecord run() {
    return new AiReviewEvalRepository.EvalRunRecord(
        RUN_ID, RULE_ID, 1, 2, 9L, "任务", 20, "pending", 2, 0, 0,
        null, null, "Owner", LocalDateTime.now(), null, null);
  }

  private static AiReviewEvalRepository.EvalItemRecord pendingItem() {
    return new AiReviewEvalRepository.EvalItemRecord(
        1L, 10L, 1, "pending", null, null, null, null, null, null, null,
        null, null, null, null, null);
  }

  private static AiReviewEvalRepository.EvalItemRecord pendingItemWithContext() {
    return new AiReviewEvalRepository.EvalItemRecord(
        1L, 10L, 1, "pending", null, null, null, null, null, null, null,
        null, null, null, null, null,
        "{\"retrievalVersion\":\"lexical-few-shot-v1\",\"examples\":[]}", null);
  }

  private static AiReviewEvalRepository.EvalItemRecord successItem() {
    return new AiReviewEvalRepository.EvalItemRecord(
        1L, 10L, 1, "success", "PASS", 88.5, "{\"accuracy\":90}", "ok",
        "[]", "[]", "[]", 10, 20, 30, 123, null);
  }

  private static AiReviewEvalRepository.EvalItemRecord goldPendingItem(String contextJson) {
    return new AiReviewEvalRepository.EvalItemRecord(
        1L, 10L, 2, "pending", null, null, null, null, null, null, null,
        null, null, null, null, null, contextJson, null);
  }

  private static AiReviewEvalRepository.EvalItemRecord goldSuccessItem() {
    return new AiReviewEvalRepository.EvalItemRecord(
        1L, 10L, 2, "success", "REJECT", 40.0, "{\"accuracy\":40}", "ok",
        "[]", "[]", "[]", 10, 20, 30, 123, null, GOLD_CONTEXT, null);
  }

  private static String goldManifest(String contextJson) {
    return """
        {"datasetVersion":"gold-eval-v1","bootstrap":false,"baselineVersion":1,"candidateVersion":2,
         "samples":[{"sampleId":"1","annotationId":"10","itemId":"100","humanDecision":"approve",
           "expectedDecision":"PASS","expectedScores":null,"expectedFieldPaths":null,
           "input":{"taskTitle":"任务","rawPayload":{"question":"q"},"answerJson":{"answer":"a"},"schemaSnapshot":{}},
           "context":%s}]}
        """.formatted(contextJson);
  }

  private static AiReviewRepository.PreviewSampleRecord sample() {
    return new AiReviewRepository.PreviewSampleRecord(
        10L, 9L, "任务", "{\"question\":\"q\"}", "{\"answer\":\"a\"}", "{}");
  }

  private static AiReviewRepository.AiReviewRuleVersionRecord version(int version) {
    return new AiReviewRepository.AiReviewRuleVersionRecord(
        RULE_ID, version, "规则", null, "请审核 {{answer}}",
        "[{\"key\":\"accuracy\",\"label\":\"准确性\",\"weight\":1.0,\"maxScore\":100.0}]",
        80.0, 70.0, 2, 30, "enabled", "owner", "test", LocalDateTime.now());
  }

  private static PlatformTransactionManager transactionManager() {
    return new PlatformTransactionManager() {
      @Override
      public TransactionStatus getTransaction(TransactionDefinition definition) {
        return new SimpleTransactionStatus();
      }

      @Override
      public void commit(TransactionStatus status) {}

      @Override
      public void rollback(TransactionStatus status) {}
    };
  }
}
