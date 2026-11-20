package com.labelhub.backend.ai;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(version()));
    when(evalRepository.listItems(RUN_ID)).thenReturn(List.of(successItem()));
    when(evalRepository.findLatestHumanDecisions(RUN_ID)).thenReturn(Map.of());
  }

  @Test
  void executeWritesResultAndFinishesRun() {
    when(previewClient.preview(any())).thenReturn(previewResponse());

    executor.execute(RUN_ID);

    verify(evalRepository).markItemSuccess(
        eq(1L), eq("PASS"), eq(88.5), any(), any(), any(), any(), any(),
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
      com.fasterxml.jackson.databind.JsonNode payload = invocation.getArgument(0);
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
    verify(evalRepository).markItemSuccess(eq(1L), eq("PASS"), eq(88.5), any(), any(), any(), any(),
        any(), eq(10), eq(20), eq(30), eq(123), snapshot.capture());
    assertThat(objectMapper.readTree(snapshot.getValue()).path("input").path("taskTitle").asText()).isEqualTo("任务");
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

  private static AiReviewEvalRepository.EvalItemRecord successItem() {
    return new AiReviewEvalRepository.EvalItemRecord(
        1L, 10L, 1, "success", "PASS", 88.5, "{\"accuracy\":90}", "ok",
        "[]", "[]", "[]", 10, 20, 30, 123, null);
  }

  private static AiReviewRepository.PreviewSampleRecord sample() {
    return new AiReviewRepository.PreviewSampleRecord(
        10L, 9L, "任务", "{\"question\":\"q\"}", "{\"answer\":\"a\"}", "{}");
  }

  private static AiReviewRepository.AiReviewRuleVersionRecord version() {
    return new AiReviewRepository.AiReviewRuleVersionRecord(
        RULE_ID, 1, "规则", null, "请审核 {{answer}}",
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
