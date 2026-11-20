package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewEvalServiceTest {

  private static final long RULE_ID = 7L;

  @Mock
  private AiReviewEvalRepository evalRepository;

  @Mock
  private AiReviewRepository aiReviewRepository;

  @Mock
  private AiReviewEvalExecutor evalExecutor;

  @Mock
  private AiReviewFewShotRetriever fewShotRetriever;

  private AiReviewEvalService service;

  @BeforeEach
  void setUp() {
    service = new AiReviewEvalService(
        evalRepository,
        aiReviewRepository,
        evalExecutor,
        fewShotRetriever,
        new ObjectMapper());
  }

  @Test
  void createEvaluationExpandsEachSampleIntoTwoVersionItems() {
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(version(1)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(version(2)));
    when(aiReviewRepository.findBatchTaskContext(9L))
        .thenReturn(Optional.of(new AiReviewRepository.BatchTaskContextRecord(9L, "active", RULE_ID)));
    when(evalRepository.listSamples(9L, 20)).thenReturn(List.of(
        new AiReviewEvalRepository.EvalSampleRecord(10L, 100L, "approve"),
        new AiReviewEvalRepository.EvalSampleRecord(11L, 101L, null)));
    when(aiReviewRepository.findPreviewSample(10L)).thenReturn(Optional.of(preview(10L, 100L)));
    when(aiReviewRepository.findPreviewSample(11L)).thenReturn(Optional.of(preview(11L, 101L)));
    ObjectNode context = new ObjectMapper().createObjectNode();
    context.put("retrievalVersion", "lexical-few-shot-v1");
    context.putArray("examples");
    when(fewShotRetriever.retrieve(eq(9L), any(), any(), any(), any())).thenReturn(context);
    when(evalRepository.createRun(RULE_ID, 1, 2, 9L, 20, 4, 1L)).thenReturn(99L);
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));

    AiReviewEvalRunResponse response = service.createEvaluation(
        ownerAuth(),
        RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", 20, null));

    assertThat(response.runId()).isEqualTo("99");
    verify(evalRepository).createItem(99L, 10L, RULE_ID, 1, context.toString());
    verify(evalRepository).createItem(99L, 10L, RULE_ID, 2, context.toString());
    verify(evalRepository).createItem(99L, 11L, RULE_ID, 1, context.toString());
    verify(evalRepository).createItem(99L, 11L, RULE_ID, 2, context.toString());
    // 整批待评估 itemId 一起排除，两条版本共用同一上下文。
    @SuppressWarnings("unchecked")
    ArgumentCaptor<java.util.Set<Long>> excluded = ArgumentCaptor.forClass(java.util.Set.class);
    verify(fewShotRetriever, times(2)).retrieve(
        eq(9L), excluded.capture(), any(), any(), any());
    assertThat(excluded.getAllValues().get(0)).containsExactlyInAnyOrder(100L, 101L);
    assertThat(excluded.getAllValues().get(1)).containsExactlyInAnyOrder(100L, 101L);
    verify(evalExecutor).submit(99L);
  }

  @Test
  void createEvaluationRejectsSameVersions() {
    assertThatThrownBy(() -> service.createEvaluation(
        ownerAuth(),
        RULE_ID,
        new AiReviewEvalCreateRequest(2, 2, "9", 20, null)))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("INVALID_AI_REVIEW_EVAL_VERSIONS");
    verify(evalRepository, never()).createRun(
        anyLong(), anyInt(), anyInt(), anyLong(), anyInt(), anyInt(), anyLong());
  }

  @Test
  void createEvaluationRejectsOutOfRangeSampleLimit() {
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(version(1)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(version(2)));
    when(aiReviewRepository.findBatchTaskContext(9L))
        .thenReturn(Optional.of(new AiReviewRepository.BatchTaskContextRecord(9L, "active", RULE_ID)));

    assertThatThrownBy(() -> service.createEvaluation(
        ownerAuth(),
        RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", 51, null)))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("INVALID_AI_REVIEW_EVAL_SAMPLE_LIMIT");
  }

  @Test
  void createEvaluationRejectsTaskWithoutSamples() {
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(version(1)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(version(2)));
    when(aiReviewRepository.findBatchTaskContext(9L))
        .thenReturn(Optional.of(new AiReviewRepository.BatchTaskContextRecord(9L, "active", RULE_ID)));
    when(evalRepository.listSamples(9L, 20)).thenReturn(List.of());

    assertThatThrownBy(() -> service.createEvaluation(
        ownerAuth(),
        RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", 20, null)))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("AI_REVIEW_EVAL_NO_SAMPLES");
  }

  @Test
  void getEvaluationRejectsRunFromAnotherRule() {
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));

    assertThatThrownBy(() -> service.getEvaluation(ownerAuth(), 8L, 99L))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("AI_REVIEW_EVAL_RUN_NOT_FOUND");
  }

  @Test
  void getEvaluationMapsItemsAndHumanDecision() {
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));
    when(evalRepository.listItems(99L)).thenReturn(List.of(item(1L, 10L, 1, "PASS", 90.0)));
    when(evalRepository.findLatestHumanDecisions(99L)).thenReturn(Map.of(10L, "approve"));

    AiReviewEvalDetailResponse detail = service.getEvaluation(ownerAuth(), RULE_ID, 99L);

    assertThat(detail.run().runId()).isEqualTo("99");
    assertThat(detail.items()).hasSize(1);
    assertThat(detail.items().get(0).humanDecision()).isEqualTo("approve");
    assertThat(detail.items().get(0).decision()).isEqualTo("PASS");
    assertThat(detail.items().get(0).executionSnapshot().path("schemaVersion").asInt()).isEqualTo(1);
  }

  private static AiReviewRepository.PreviewSampleRecord preview(long annotationId, long itemId) {
    return new AiReviewRepository.PreviewSampleRecord(
        annotationId, 9L, itemId, "任务", "{\"q\":\"question\"}", "{\"a\":\"answer\"}", "{}");
  }

  private static AiReviewRepository.AiReviewRuleVersionRecord version(int version) {
    return new AiReviewRepository.AiReviewRuleVersionRecord(
        RULE_ID,
        version,
        "规则",
        null,
        "请审核 {{answer}}",
        "[{\"key\":\"accuracy\",\"label\":\"准确性\",\"weight\":1.0,\"maxScore\":100.0}]",
        80.0,
        70.0,
        2,
        30,
        "enabled",
        "owner",
        "test",
        LocalDateTime.now());
  }

  private static AiReviewEvalRepository.EvalRunRecord run(long id) {
    return new AiReviewEvalRepository.EvalRunRecord(
        id,
        RULE_ID,
        1,
        2,
        9L,
        "任务",
        20,
        "pending",
        4,
        0,
        0,
        null,
        null,
        "Owner",
        LocalDateTime.now(),
        null,
        null);
  }

  private static AiReviewEvalRepository.EvalItemRecord item(
      long id, long annotationId, int version, String decision, Double score) {
    return new AiReviewEvalRepository.EvalItemRecord(
        id,
        annotationId,
        version,
        "success",
        decision,
        score,
        "{\"accuracy\":90}",
        "ok",
        "[]",
        "[]",
        "[]",
        10,
        20,
        30,
        100,
        null,
        "{\"schemaVersion\":1}");
  }

  private static UsernamePasswordAuthenticationToken ownerAuth() {
    AuthenticatedUser owner = new AuthenticatedUser(
        1L, "owner", "Owner", List.of("owner"), List.of());
    return new UsernamePasswordAuthenticationToken(owner, null, List.of());
  }
}
