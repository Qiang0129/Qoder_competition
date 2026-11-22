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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

  @Mock
  private AiReviewEvaluationEnvironment evaluationEnvironment;

  private final ObjectMapper objectMapper = new ObjectMapper();

  private AiReviewEvalService service;

  @BeforeEach
  void setUp() {
    service = new AiReviewEvalService(
        evalRepository,
        aiReviewRepository,
        evalExecutor,
        fewShotRetriever,
        objectMapper,
        evaluationEnvironment);
  }

  @Test
  void goldEvaluationRejectsAnotherRevisionOfAnOptimizationSource() {
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(version(1)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(version(2)));
    when(aiReviewRepository.findBatchTaskContext(9L))
        .thenReturn(Optional.of(new AiReviewRepository.BatchTaskContextRecord(9L, "active", RULE_ID)));
    when(aiReviewRepository.listOptimizationItemIds(RULE_ID, 2)).thenReturn(List.of(100L));
    when(evalRepository.findGoldSample(999L, 9L)).thenReturn(Optional.of(
        goldSample(999L, 99L, 100L, "approve", null, "{}", null)));

    assertThatThrownBy(() -> service.createEvaluation(ownerAuth(), RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", null, null, "gold", List.of("999"))))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("AI_REVIEW_OPTIMIZATION_HOLDOUT_OVERLAP"));
    verify(evalExecutor, never()).submit(anyLong());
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
    ObjectNode context = retrievedContext();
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
    ArgumentCaptor<Set<Long>> excluded = ArgumentCaptor.forClass(Set.class);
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

  @Test
  void createGoldEvaluationFreezesContextFromGoldLabels() throws Exception {
    stubGoldTask();
    when(evalRepository.findRulePublishedVersion(RULE_ID)).thenReturn(null);
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(versionScoped(1, 9L)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(versionScoped(2, 9L)));
    when(evaluationEnvironment.capture()).thenReturn(objectMapper.createObjectNode());
    ObjectNode retrieved = retrievedContext();
    when(fewShotRetriever.retrieve(eq(9L), any(), any(), any(), any())).thenReturn(retrieved);
    when(evalRepository.listGoldSamples(9L, 50)).thenReturn(List.of(
        goldSample(1L, 10L, 100L, "approve", null,
            "{\"input\":{\"taskTitle\":\"任务\",\"rawPayload\":{},\"answerJson\":{},\"schemaSnapshot\":{}}}",
            "{\"expectedScores\":{\"accuracy\":90},\"expectedFieldPaths\":[\"/title\"]}")));
    when(evalRepository.createRun(RULE_ID, 1, 2, 9L, 1, 2, 1L)).thenReturn(99L);
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));

    AiReviewEvalRunResponse response = service.createEvaluation(
        ownerAuth(),
        RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", null, null, "gold", null));

    assertThat(response.runId()).isEqualTo("99");
    verify(evalRepository).createItem(99L, 10L, RULE_ID, 1, retrieved.toString());
    verify(evalRepository).createItem(99L, 10L, RULE_ID, 2, retrieved.toString());
    verify(aiReviewRepository, never()).findPreviewSample(anyLong());

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Set<Long>> excluded = ArgumentCaptor.forClass(Set.class);
    verify(fewShotRetriever).retrieve(eq(9L), excluded.capture(), any(), any(), any());
    assertThat(excluded.getValue()).containsExactly(100L);

    ArgumentCaptor<String> contextCaptor = ArgumentCaptor.forClass(String.class);
    verify(evalRepository).writeEvaluationContext(eq(99L), contextCaptor.capture());
    JsonNode context = objectMapper.readTree(contextCaptor.getValue());
    assertThat(context.path("datasetVersion").asText()).isEqualTo("gold-eval-v1");
    assertThat(context.path("bootstrap").asBoolean()).isFalse();
    JsonNode sample = context.path("samples").get(0);
    assertThat(sample.path("sampleId").asText()).isEqualTo("1");
    assertThat(sample.path("annotationId").asText()).isEqualTo("10");
    assertThat(sample.path("itemId").asText()).isEqualTo("100");
    assertThat(sample.path("humanDecision").asText()).isEqualTo("approve");
    assertThat(sample.path("expectedDecision").asText()).isEqualTo("PASS");
    assertThat(sample.path("expectedScores").path("accuracy").asDouble()).isEqualTo(90.0);
    assertThat(sample.path("expectedFieldPaths").get(0).asText()).isEqualTo("/title");
    assertThat(sample.path("input").path("taskTitle").asText()).isEqualTo("任务");
    assertThat(sample.path("context").path("retrievalVersion").asText())
        .isEqualTo("lexical-few-shot-v1");
  }

  @Test
  void createGoldEvaluationDerivesFieldPathsWhenLabelsMissing() throws Exception {
    stubGoldTask();
    when(evalRepository.findRulePublishedVersion(RULE_ID)).thenReturn(null);
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(versionScoped(1, 9L)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(versionScoped(2, 9L)));
    when(evaluationEnvironment.capture()).thenReturn(objectMapper.createObjectNode());
    ObjectNode retrieved = retrievedContext();
    when(fewShotRetriever.retrieve(eq(9L), any(), any(), any(), any())).thenReturn(retrieved);
    when(evalRepository.listGoldSamples(9L, 50)).thenReturn(List.of(
        goldSample(1L, 10L, 100L, "revise", "[\"title\",\"desc\"]",
            "{\"input\":{\"taskTitle\":\"任务\",\"rawPayload\":{},\"answerJson\":{},"
                + "\"schemaSnapshot\":{\"fields\":[{\"fieldName\":\"title\"},{\"fieldName\":\"desc\"}]}}}",
            null)));
    when(evalRepository.createRun(RULE_ID, 1, 2, 9L, 1, 2, 1L)).thenReturn(99L);
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));

    service.createEvaluation(ownerAuth(), RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", null, null, "gold", null));

    ArgumentCaptor<String> contextCaptor = ArgumentCaptor.forClass(String.class);
    verify(evalRepository).writeEvaluationContext(eq(99L), contextCaptor.capture());
    JsonNode sample = objectMapper.readTree(contextCaptor.getValue()).path("samples").get(0);
    assertThat(sample.path("expectedScores").isNull()).isTrue();
    assertThat(sample.path("expectedDecision").asText()).isEqualTo("REJECT");
    assertThat(sample.path("expectedFieldPaths").get(0).asText()).isEqualTo("/desc");
    assertThat(sample.path("expectedFieldPaths").get(1).asText()).isEqualTo("/title");
  }

  @Test
  void createGoldEvaluationDerivesFieldPathsWithRfc6901Escaping() throws Exception {
    stubGoldTask();
    when(evalRepository.findRulePublishedVersion(RULE_ID)).thenReturn(null);
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(versionScoped(1, 9L)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(versionScoped(2, 9L)));
    when(evaluationEnvironment.capture()).thenReturn(objectMapper.createObjectNode());
    when(fewShotRetriever.retrieve(eq(9L), any(), any(), any(), any())).thenReturn(retrievedContext());
    when(evalRepository.listGoldSamples(9L, 50)).thenReturn(List.of(
        goldSample(1L, 10L, 100L, "approve", "[\"a/b\",\"a~b\",\"unknown\"]",
            "{\"input\":{\"taskTitle\":\"任务\",\"rawPayload\":{},\"answerJson\":{},"
                + "\"schemaSnapshot\":{\"fields\":[{\"fieldName\":\"a/b\"},{\"fieldName\":\"a~b\"}]}}}",
            null)));
    when(evalRepository.createRun(RULE_ID, 1, 2, 9L, 1, 2, 1L)).thenReturn(99L);
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));

    service.createEvaluation(ownerAuth(), RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", null, null, "gold", null));

    ArgumentCaptor<String> contextCaptor = ArgumentCaptor.forClass(String.class);
    verify(evalRepository).writeEvaluationContext(eq(99L), contextCaptor.capture());
    JsonNode sample = objectMapper.readTree(contextCaptor.getValue()).path("samples").get(0);
    assertThat(sample.path("expectedFieldPaths").get(0).asText()).isEqualTo("/a~0b");
    assertThat(sample.path("expectedFieldPaths").get(1).asText()).isEqualTo("/a~1b");
  }

  @Test
  void createGoldEvaluationReturnsNullWhenAllChangedFieldsUnknown() throws Exception {
    stubGoldTask();
    when(evalRepository.findRulePublishedVersion(RULE_ID)).thenReturn(null);
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(versionScoped(1, 9L)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(versionScoped(2, 9L)));
    when(evaluationEnvironment.capture()).thenReturn(objectMapper.createObjectNode());
    when(fewShotRetriever.retrieve(eq(9L), any(), any(), any(), any())).thenReturn(retrievedContext());
    when(evalRepository.listGoldSamples(9L, 50)).thenReturn(List.of(
        goldSample(1L, 10L, 100L, "approve", "[\"missing\"]",
            "{\"input\":{\"taskTitle\":\"任务\",\"rawPayload\":{},\"answerJson\":{},"
                + "\"schemaSnapshot\":{\"fields\":[{\"fieldName\":\"title\"}]}}}",
            null)));
    when(evalRepository.createRun(RULE_ID, 1, 2, 9L, 1, 2, 1L)).thenReturn(99L);
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));

    service.createEvaluation(ownerAuth(), RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", null, null, "gold", null));

    ArgumentCaptor<String> contextCaptor = ArgumentCaptor.forClass(String.class);
    verify(evalRepository).writeEvaluationContext(eq(99L), contextCaptor.capture());
    JsonNode sample = objectMapper.readTree(contextCaptor.getValue()).path("samples").get(0);
    assertThat(sample.path("expectedFieldPaths").isNull()).isTrue();
  }

  @Test
  void createGoldEvaluationPreservesExplicitEmptyFieldPaths() throws Exception {
    stubGoldTask();
    when(evalRepository.findRulePublishedVersion(RULE_ID)).thenReturn(null);
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(versionScoped(1, 9L)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(versionScoped(2, 9L)));
    when(evaluationEnvironment.capture()).thenReturn(objectMapper.createObjectNode());
    when(fewShotRetriever.retrieve(eq(9L), any(), any(), any(), any())).thenReturn(retrievedContext());
    when(evalRepository.listGoldSamples(9L, 50)).thenReturn(List.of(
        goldSample(1L, 10L, 100L, "approve", "[\"title\"]",
            "{\"input\":{\"taskTitle\":\"任务\",\"rawPayload\":{},\"answerJson\":{},"
                + "\"schemaSnapshot\":{\"fields\":[{\"fieldName\":\"title\"}]}}}",
            "{\"expectedScores\":null,\"expectedFieldPaths\":[]}")));
    when(evalRepository.createRun(RULE_ID, 1, 2, 9L, 1, 2, 1L)).thenReturn(99L);
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));

    service.createEvaluation(ownerAuth(), RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", null, null, "gold", null));

    ArgumentCaptor<String> contextCaptor = ArgumentCaptor.forClass(String.class);
    verify(evalRepository).writeEvaluationContext(eq(99L), contextCaptor.capture());
    JsonNode sample = objectMapper.readTree(contextCaptor.getValue()).path("samples").get(0);
    assertThat(sample.path("expectedFieldPaths").isArray()).isTrue();
    assertThat(sample.path("expectedFieldPaths").size()).isZero();
  }

  @Test
  void createGoldEvaluationPreservesExplicitNullFieldPaths() throws Exception {
    stubGoldTask();
    when(evalRepository.findRulePublishedVersion(RULE_ID)).thenReturn(null);
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(versionScoped(1, 9L)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(versionScoped(2, 9L)));
    when(evaluationEnvironment.capture()).thenReturn(objectMapper.createObjectNode());
    when(fewShotRetriever.retrieve(eq(9L), any(), any(), any(), any())).thenReturn(retrievedContext());
    when(evalRepository.listGoldSamples(9L, 50)).thenReturn(List.of(
        goldSample(1L, 10L, 100L, "approve", "[\"title\"]",
            "{\"input\":{\"taskTitle\":\"任务\",\"rawPayload\":{},\"answerJson\":{},"
                + "\"schemaSnapshot\":{\"fields\":[{\"fieldName\":\"title\"}]}}}",
            "{\"expectedScores\":null,\"expectedFieldPaths\":null}")));
    when(evalRepository.createRun(RULE_ID, 1, 2, 9L, 1, 2, 1L)).thenReturn(99L);
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));

    service.createEvaluation(ownerAuth(), RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", null, null, "gold", null));

    ArgumentCaptor<String> contextCaptor = ArgumentCaptor.forClass(String.class);
    verify(evalRepository).writeEvaluationContext(eq(99L), contextCaptor.capture());
    JsonNode sample = objectMapper.readTree(contextCaptor.getValue()).path("samples").get(0);
    assertThat(sample.path("expectedFieldPaths").isNull()).isTrue();
  }

  @Test
  void createGoldEvaluationBootstrapBuildsOneItemPerSample() throws Exception {
    stubGoldTask();
    when(evalRepository.findRulePublishedVersion(RULE_ID)).thenReturn(null);
    when(aiReviewRepository.findRuleVersion(RULE_ID, 3)).thenReturn(Optional.of(versionScoped(3, 9L)));
    when(evaluationEnvironment.capture()).thenReturn(objectMapper.createObjectNode());
    ObjectNode retrieved = retrievedContext();
    when(fewShotRetriever.retrieve(eq(9L), any(), any(), any(), any())).thenReturn(retrieved);
    when(evalRepository.listGoldSamples(9L, 50)).thenReturn(List.of(
        goldSample(1L, 10L, 100L, "approve", null,
            "{\"input\":{\"taskTitle\":\"任务\",\"rawPayload\":{},\"answerJson\":{},\"schemaSnapshot\":{}}}",
            null)));
    when(evalRepository.createRun(RULE_ID, 3, 3, 9L, 1, 1, 1L)).thenReturn(99L);
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));

    service.createEvaluation(ownerAuth(), RULE_ID,
        new AiReviewEvalCreateRequest(3, 3, "9", null, null, "gold", null));

    verify(evalRepository, times(1)).createItem(anyLong(), anyLong(), anyLong(), anyInt(), any());
    verify(evalRepository).createItem(99L, 10L, RULE_ID, 3, retrieved.toString());
    ArgumentCaptor<String> contextCaptor = ArgumentCaptor.forClass(String.class);
    verify(evalRepository).writeEvaluationContext(eq(99L), contextCaptor.capture());
    assertThat(objectMapper.readTree(contextCaptor.getValue()).path("bootstrap").asBoolean()).isTrue();
  }

  @Test
  void createGoldEvaluationRejectsBootstrapWhenAlreadyPublished() {
    stubGoldTask();
    when(evalRepository.findRulePublishedVersion(RULE_ID)).thenReturn(3);

    assertThatThrownBy(() -> service.createEvaluation(
        ownerAuth(),
        RULE_ID,
        new AiReviewEvalCreateRequest(3, 3, "9", null, null, "gold", null)))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("INVALID_AI_REVIEW_EVAL_VERSIONS");
    verify(evalRepository, never()).createRun(
        anyLong(), anyInt(), anyInt(), anyLong(), anyInt(), anyInt(), anyLong());
  }

  @Test
  void createGoldEvaluationRejectsScopeMismatch() {
    stubGoldTask();
    when(evalRepository.findRulePublishedVersion(RULE_ID)).thenReturn(null);
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(versionScoped(1, 999L)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(versionScoped(2, 9L)));

    assertThatThrownBy(() -> service.createEvaluation(
        ownerAuth(),
        RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", null, null, "gold", null)))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("AI_REVIEW_EVAL_SCOPE_MISMATCH");
  }

  @Test
  void createGoldEvaluationAllowsGlobalRuleScope() throws Exception {
    stubGoldTask();
    when(evalRepository.findRulePublishedVersion(RULE_ID)).thenReturn(null);
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(version(1)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(version(2)));
    when(evaluationEnvironment.capture()).thenReturn(objectMapper.createObjectNode());
    when(fewShotRetriever.retrieve(eq(9L), any(), any(), any(), any())).thenReturn(retrievedContext());
    when(evalRepository.listGoldSamples(9L, 50)).thenReturn(List.of(
        goldSample(1L, 10L, 100L, "approve", null,
            "{\"input\":{\"taskTitle\":\"任务\",\"rawPayload\":{},\"answerJson\":{},\"schemaSnapshot\":{}}}",
            null)));
    when(evalRepository.createRun(RULE_ID, 1, 2, 9L, 1, 2, 1L)).thenReturn(99L);
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));

    AiReviewEvalRunResponse response = service.createEvaluation(
        ownerAuth(),
        RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", null, null, "gold", null));

    assertThat(response.runId()).isEqualTo("99");
  }

  @Test
  void createGoldEvaluationScopedRuleHashesIgnoreScopeTaskTitle() throws Exception {
    stubGoldTask();
    when(evalRepository.findRulePublishedVersion(RULE_ID)).thenReturn(null);
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(versionScoped(1, 9L)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(versionScoped(2, 9L)));
    when(evaluationEnvironment.capture()).thenReturn(objectMapper.createObjectNode());
    when(fewShotRetriever.retrieve(eq(9L), any(), any(), any(), any())).thenReturn(retrievedContext());
    when(evalRepository.listGoldSamples(9L, 50)).thenReturn(List.of(
        goldSample(1L, 10L, 100L, "approve", null,
            "{\"input\":{\"taskTitle\":\"任务\",\"rawPayload\":{},\"answerJson\":{},\"schemaSnapshot\":{}}}",
            null)));
    when(evalRepository.createRun(RULE_ID, 1, 2, 9L, 1, 2, 1L)).thenReturn(99L);
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));

    service.createEvaluation(ownerAuth(), RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", null, null, "gold", null));

    ArgumentCaptor<String> contextCaptor = ArgumentCaptor.forClass(String.class);
    verify(evalRepository).writeEvaluationContext(eq(99L), contextCaptor.capture());
    JsonNode context = objectMapper.readTree(contextCaptor.getValue());
    AiReviewExecutionSnapshots hashes = new AiReviewExecutionSnapshots(objectMapper);
    JsonNode baselineSnapshot = objectMapper.readTree(AiReviewRuleSnapshots.write(objectMapper,
        AiReviewRuleSnapshots.toRuleRecord(versionScoped(1, 9L), "任务")));
    ((ObjectNode) baselineSnapshot).remove("scopeTaskTitle");
    assertThat(context.path("baselineRuleHash").asText()).isEqualTo(hashes.hash(baselineSnapshot));
  }

  @Test
  void createGoldEvaluationRejectsUnknownHumanDecision() {
    stubGoldTask();
    when(evalRepository.findRulePublishedVersion(RULE_ID)).thenReturn(null);
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(versionScoped(1, 9L)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(versionScoped(2, 9L)));
    when(evalRepository.listGoldSamples(9L, 50)).thenReturn(List.of(
        goldSample(1L, 10L, 100L, "maybe", null,
            "{\"input\":{\"taskTitle\":\"任务\",\"rawPayload\":{},\"answerJson\":{},\"schemaSnapshot\":{}}}",
            null)));

    assertThatThrownBy(() -> service.createEvaluation(
        ownerAuth(),
        RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", null, null, "gold", null)))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("INVALID_AI_REVIEW_GOLD_DECISION");
    verify(evalRepository, never()).createRun(
        anyLong(), anyInt(), anyInt(), anyLong(), anyInt(), anyInt(), anyLong());
  }

  @Test
  void createGoldEvaluationRejectsUnknownExplicitSampleId() {
    stubGoldTask();
    when(evalRepository.findRulePublishedVersion(RULE_ID)).thenReturn(null);
    when(aiReviewRepository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(versionScoped(1, 9L)));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(versionScoped(2, 9L)));
    when(evalRepository.findGoldSample(999L, 9L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.createEvaluation(
        ownerAuth(),
        RULE_ID,
        new AiReviewEvalCreateRequest(1, 2, "9", null, null, "gold", List.of("999"))))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("AI_REVIEW_GOLD_SAMPLE_NOT_FOUND");
  }

  @Test
  void getGoldEvaluationUsesFrozenHumanDecisionNotLiveLookup() {
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));
    when(evalRepository.findEvaluationContext(99L)).thenReturn(Optional.of("""
        {"datasetVersion":"gold-eval-v1","bootstrap":false,"baselineVersion":1,"candidateVersion":2,
         "samples":[{"sampleId":"1","annotationId":"10","humanDecision":"return","expectedDecision":"REJECT"}]}
        """));
    when(evalRepository.listItems(99L)).thenReturn(List.of(item(1L, 10L, 1, "PASS", 90.0)));
    when(evalRepository.findLatestHumanDecisions(99L)).thenReturn(Map.of(10L, "approve"));

    AiReviewEvalDetailResponse detail = service.getEvaluation(ownerAuth(), RULE_ID, 99L);

    assertThat(detail.items().get(0).humanDecision()).isEqualTo("return");
    verify(evalRepository, never()).findLatestHumanDecisions(anyLong());
  }

  @Test
  void getEvaluationFailsClosedOnCorruptedManifest() {
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));
    when(evalRepository.findEvaluationContext(99L)).thenReturn(Optional.of("{not-json"));

    assertThatThrownBy(() -> service.getEvaluation(ownerAuth(), RULE_ID, 99L))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("AI_REVIEW_EVAL_CONTEXT_INVALID");
    verify(evalRepository, never()).findLatestHumanDecisions(anyLong());
  }

  @Test
  void getEvaluationFailsClosedOnUnknownDatasetVersion() {
    when(evalRepository.findRun(99L)).thenReturn(Optional.of(run(99L)));
    when(evalRepository.findEvaluationContext(99L))
        .thenReturn(Optional.of("{\"datasetVersion\":\"other-v1\",\"samples\":[]}"));

    assertThatThrownBy(() -> service.getEvaluation(ownerAuth(), RULE_ID, 99L))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("AI_REVIEW_EVAL_CONTEXT_INVALID");
    verify(evalRepository, never()).findLatestHumanDecisions(anyLong());
  }

  private void stubGoldTask() {
    when(aiReviewRepository.findBatchTaskContext(9L))
        .thenReturn(Optional.of(new AiReviewRepository.BatchTaskContextRecord(9L, "active", RULE_ID)));
  }

  private ObjectNode retrievedContext() {
    ObjectNode context = objectMapper.createObjectNode();
    context.put("retrievalVersion", "lexical-few-shot-v1");
    context.putArray("examples");
    return context;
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

  private static AiReviewRepository.AiReviewRuleVersionRecord versionScoped(int version, Long scopeTaskId) {
    return new AiReviewRepository.AiReviewRuleVersionRecord(
        RULE_ID,
        version,
        "规则",
        scopeTaskId,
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

  private static AiReviewEvalRepository.GoldSampleRecord goldSample(
      long sampleId,
      long annotationId,
      long itemId,
      String humanDecision,
      String fieldChangesJson,
      String inputSnapshotJson,
      String goldLabelsJson) {
    return new AiReviewEvalRepository.GoldSampleRecord(
        sampleId,
        annotationId,
        itemId,
        humanDecision,
        fieldChangesJson,
        inputSnapshotJson,
        goldLabelsJson);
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
