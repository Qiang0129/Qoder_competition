package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.annotation.AnnotationRepository;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.workflow.StateMachineService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewServiceCompleteTest {

  private static final long JOB_ID = 11L;
  private static final long ANNOTATION_ID = 22L;
  private static final String RUN_TOKEN = "run-token";
  private static final String RULE_SNAPSHOT = """
      {"dimensions":[{"key":"accuracy","label":"准确","weight":1.0,"maxScore":100}],
       "passThreshold":80,"needHumanThreshold":70,"maxRetry":2,"retryBackoffSec":30}
      """;

  @Mock
  private AiReviewRepository repository;

  @Mock
  private AiReviewQualityRepository qualityRepository;

  @Mock
  private AnnotationRepository annotationRepository;

  @Mock
  private AiReviewPreviewClient previewClient;

  @Mock
  private StateMachineService stateMachineService;

  @Mock
  private AiReviewFewShotRetriever fewShotRetriever;

  private final ObjectMapper objectMapper = new ObjectMapper();
  private AiReviewService service;

  @BeforeEach
  void setUp() {
    service = new AiReviewService(
        repository,
        qualityRepository,
        annotationRepository,
        previewClient,
        stateMachineService,
        objectMapper,
        new AiReviewProperties(),
        fewShotRetriever);
    when(repository.lockJob(JOB_ID)).thenReturn(Optional.of(job(RULE_SNAPSHOT)));
  }

  @Test
  void ignoresModelTotalAndDecisionAndUsesComputedValues() throws Exception {
    service.complete(agentAuth(), JOB_ID, request(scores(40), 99.0, "PASS"));

    verify(repository).createResult(
        eq(JOB_ID),
        any(),
        eq(40.0),
        eq("REJECT"),
        eq("ok"),
        any(),
        any(),
        any(),
        eq("prompt"),
        any(),
        eq("model"),
        eq(10),
        eq(1),
        eq(2),
        eq(3),
        any());
  }

  @Test
  void computesWhenModelValuesAreMissing() throws Exception {
    service.complete(agentAuth(), JOB_ID, request(scores(85), null, null));

    verify(repository).createResult(
        eq(JOB_ID), any(), eq(85.0), eq("PASS"), any(), any(), any(), any(), any(), any(),
        any(), any(), any(), any(), any(), any());
  }

  @Test
  void appliesNeedHumanThreshold() throws Exception {
    service.complete(agentAuth(), JOB_ID, request(scores(70), 70.0, "PASS"));

    verify(repository).createResult(
        eq(JOB_ID), any(), eq(70.0), eq("NEED_HUMAN_REVIEW"), any(), any(), any(), any(), any(),
        any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void rejectsUnknownDimension() throws Exception {
    ObjectNode scores = scores(80).put("overall", 90);

    assertThatThrownBy(() -> service.complete(agentAuth(), JOB_ID, request(scores, 80.0, "PASS")))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_RESULT"));
    verify(repository, never()).createResult(
        anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
        any(), any(), any(), any());
  }

  @Test
  void rejectsMissingDimension() throws Exception {
    assertThatThrownBy(() -> service.complete(
            agentAuth(), JOB_ID, request(objectMapper.createObjectNode(), 80.0, "PASS")))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_RESULT"));
  }

  @Test
  void rejectsInvalidRule() throws Exception {
    when(repository.lockJob(JOB_ID)).thenReturn(Optional.of(job(
        "{\"dimensions\":[{\"key\":\"accuracy\",\"weight\":0.5,\"maxScore\":100}],"
            + "\"passThreshold\":80,\"needHumanThreshold\":70}")));

    assertThatThrownBy(() -> service.complete(agentAuth(), JOB_ID, request(scores(80), 80.0, "PASS")))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_RULE"));
  }

  @Test
  void savesValidatedSnapshotTogetherWithAuthoritativeResult() throws Exception {
    ObjectNode snapshot = jobSnapshot();
    service.complete(agentAuth(), JOB_ID, withSnapshot(snapshot, RUN_TOKEN));

    ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
    verify(repository).createResult(eq(JOB_ID), any(), eq(85.0), eq("PASS"), any(),
        any(), any(), any(), any(), any(), eq("model"), any(), any(), any(), any(), stored.capture());
    assertThat(objectMapper.readTree(stored.getValue())).isEqualTo(snapshot);
  }

  @Test
  void staleRunIsRejectedBeforeLoadingOrValidatingSnapshot() throws Exception {
    assertThatThrownBy(() -> service.complete(agentAuth(), JOB_ID,
        withSnapshot(objectMapper.createObjectNode(), "stale")))
        .isInstanceOfSatisfying(ApiException.class,
            failure -> assertThat(failure.getCode()).isEqualTo("AI_REVIEW_RUN_STALE"));
    verify(repository, never()).findJobPayload(anyLong());
    verify(repository, never()).markSucceeded(anyLong());
  }

  @Test
  void rejectsSnapshotFromAnotherJobWithoutCompleting() throws Exception {
    ObjectNode snapshot = jobSnapshot();
    ((ObjectNode) snapshot.get("identity")).put("jobId", "999");
    assertThatThrownBy(() -> service.complete(agentAuth(), JOB_ID, withSnapshot(snapshot, RUN_TOKEN)))
        .isInstanceOfSatisfying(ApiException.class,
            failure -> assertThat(failure.getCode()).isEqualTo("INVALID_AI_REVIEW_SNAPSHOT"));
    verify(repository, never()).markSucceeded(anyLong());
  }

  @Test
  void readsStoredSnapshotAndKeepsLegacyNull() throws Exception {
    for (String stored : new String[]{null, "{\"schemaVersion\":1}"}) {
      when(repository.findResultByAnnotation(ANNOTATION_ID)).thenReturn(Optional.of(
          new AiReviewRepository.AiReviewResultRecord(JOB_ID, ANNOTATION_ID, "{\"accuracy\":85}",
              85.0, "PASS", "ok", "[]", "[]", "[]", "rule", "{}", "model", 10, 1, 2, 3, stored)));
      AiReviewResultResponse response = service.getResult(new UsernamePasswordAuthenticationToken(
          new AuthenticatedUser(1L, "owner", "Owner", List.of("owner"), List.of()), null), ANNOTATION_ID);
      assertThat(response.executionSnapshot()).isEqualTo(stored == null ? null : objectMapper.readTree(stored));
    }
  }

  @Test
  void normalPassKeepsSystemDecisionWithV2NotRequired() throws Exception {
    ObjectNode snapshot = jobSnapshotWithVerification(
        AiReviewExecutionSnapshotFixtures.verificationNotRequired(objectMapper));

    service.complete(agentAuth(), JOB_ID, withSnapshot(snapshot, RUN_TOKEN));

    // 普通 PASS 无风险不强制核验，not_required 与系统判定一致，保留系统裁决。
    verify(repository).createResult(eq(JOB_ID), any(), eq(85.0), eq("PASS"), any(),
        any(), any(), any(), any(), any(), eq("model"), any(), any(), any(), any(), any());
  }

  @Test
  void rejectWithoutRiskFlagsFallsBackToHumanWhenVerificationUnconfirmed() throws Exception {
    ObjectNode snapshot = jobSnapshotWithVerification(
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            objectMapper, false, 0.9, "证据与初审结论矛盾", "answer-a"));
    // scores=40 → 系统 REJECT，必须核验；disputed → 降级人工。
    AiReviewCompleteRequest request = withSnapshot(snapshot, RUN_TOKEN, scores(40));

    service.complete(agentAuth(), JOB_ID, request);

    verify(repository).createResult(eq(JOB_ID), any(), eq(40.0), eq("NEED_HUMAN_REVIEW"), any(),
        any(), any(), any(), any(), any(), eq("model"), any(), any(), any(), any(), any());
  }

  @Test
  void confirmedHighConfidenceKeepsSystemReject() throws Exception {
    ObjectNode snapshot = jobSnapshotWithVerification(
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            objectMapper, true, 0.9, "证据与原文一致", "answer-a"));
    AiReviewCompleteRequest request = withSnapshot(snapshot, RUN_TOKEN, scores(40));

    service.complete(agentAuth(), JOB_ID, request);

    verify(repository).createResult(eq(JOB_ID), any(), eq(40.0), eq("REJECT"), any(),
        any(), any(), any(), any(), any(), eq("model"), any(), any(), any(), any(), any());
  }

  @Test
  void confidenceBoundary0Dot8KeepsDecisionAndBelowFallsBack() throws Exception {
    for (double confidence : new double[]{0.7999, 0.8}) {
      ObjectNode snapshot = jobSnapshotWithVerification(
          AiReviewExecutionSnapshotFixtures.verificationDecided(
              objectMapper, true, confidence, "证据与原文一致", "answer-a"));
      AiReviewCompleteRequest request = withSnapshot(snapshot, RUN_TOKEN, scores(40));

      service.complete(agentAuth(), JOB_ID, request);

      String expected = confidence >= 0.8 ? "REJECT" : "NEED_HUMAN_REVIEW";
      verify(repository).createResult(eq(JOB_ID), any(), eq(40.0), eq(expected), any(),
          any(), any(), any(), any(), any(), eq("model"), any(), any(), any(), any(), any());
    }
  }

  @Test
  void unavailableVerificationFallsBackToHuman() throws Exception {
    ObjectNode snapshot = jobSnapshotWithVerification(
        AiReviewExecutionSnapshotFixtures.verificationUnavailable(
            objectMapper, "verification_failed_AGENT_MODEL_UNAVAILABLE", "AGENT_TIMEOUT"));
    AiReviewCompleteRequest request = withSnapshot(snapshot, RUN_TOKEN, scores(40));

    service.complete(agentAuth(), JOB_ID, request);

    verify(repository).createResult(eq(JOB_ID), any(), eq(40.0), eq("NEED_HUMAN_REVIEW"), any(),
        any(), any(), any(), any(), any(), eq("model"), any(), any(), any(), any(), any());
  }

  @Test
  void forgedNotRequiredOnRequiredResultIsRejected() throws Exception {
    // scores=40 → 系统 REJECT 必须核验，Agent 伪造 not_required 豁免必须拒绝。
    ObjectNode snapshot = jobSnapshotWithVerification(
        AiReviewExecutionSnapshotFixtures.verificationNotRequired(objectMapper));
    AiReviewCompleteRequest request = withSnapshot(snapshot, RUN_TOKEN, scores(40));

    assertThatThrownBy(() -> service.complete(agentAuth(), JOB_ID, request))
        .isInstanceOfSatisfying(ApiException.class,
            failure -> assertThat(failure.getCode()).isEqualTo("INVALID_AI_REVIEW_SNAPSHOT"));
    verify(repository, never()).markSucceeded(anyLong());
  }

  @Test
  void forgedRequiredOnPassiveResultIsRejected() throws Exception {
    // 普通 PASS 不应核验，Agent 伪造 required=true 也必须拒绝。
    ObjectNode snapshot = jobSnapshotWithVerification(
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            objectMapper, true, 0.9, "证据与原文一致", "answer-a"));
    AiReviewCompleteRequest request = withSnapshot(snapshot, RUN_TOKEN, scores(85));

    assertThatThrownBy(() -> service.complete(agentAuth(), JOB_ID, request))
        .isInstanceOfSatisfying(ApiException.class,
            failure -> assertThat(failure.getCode()).isEqualTo("INVALID_AI_REVIEW_SNAPSHOT"));
    verify(repository, never()).markSucceeded(anyLong());
  }

  @Test
  void riskFlagsForceVerificationEvenWhenScorePasses() throws Exception {
    // 分数 PASS 但 riskFlags 非空 → 必须核验；not_required 伪造被拒。
    ObjectNode snapshot = jobSnapshotWithVerification(
        AiReviewExecutionSnapshotFixtures.verificationNotRequired(objectMapper));
    AiReviewCompleteRequest request = new AiReviewCompleteRequest(
        RUN_TOKEN, scores(85), 85.0, "PASS", "ok",
        objectMapper.createArrayNode().add("PROMPT_INJECTION_SUSPECTED"),
        objectMapper.createArrayNode(), objectMapper.createArrayNode(),
        "prompt", snapshot.path("attempts").get(0).get("rawResponse"),
        "model", 10, 1, 2, 3, snapshot);

    assertThatThrownBy(() -> service.complete(agentAuth(), JOB_ID, request))
        .isInstanceOfSatisfying(ApiException.class,
            failure -> assertThat(failure.getCode()).isEqualTo("INVALID_AI_REVIEW_SNAPSHOT"));
  }

  @Test
  void highSeverityFieldIssueForcesVerificationEvenWhenScorePasses() throws Exception {
    ObjectNode snapshot = jobSnapshotWithVerification(
        AiReviewExecutionSnapshotFixtures.verificationDecided(
            objectMapper, false, 0.9, "证据与初审结论矛盾", "answer-a"));
    var fieldIssues = objectMapper.createArrayNode();
    fieldIssues.addObject()
        .put("fieldName", "answer").put("severity", "high")
        .put("issueType", "MISSING").put("message", "缺失").put("suggestion", "").put("evidence", "answer-a");
    AiReviewCompleteRequest request = new AiReviewCompleteRequest(
        RUN_TOKEN, scores(85), 85.0, "PASS", "ok",
        objectMapper.createArrayNode(), objectMapper.createArrayNode(), fieldIssues,
        "prompt", snapshot.path("attempts").get(0).get("rawResponse"),
        "model", 10, 1, 2, 3, snapshot);

    service.complete(agentAuth(), JOB_ID, request);

    // 高危字段问题强制核验；disputed → 降级人工，总分不变。
    verify(repository).createResult(eq(JOB_ID), any(), eq(85.0), eq("NEED_HUMAN_REVIEW"), any(),
        any(), any(), any(), any(), any(), eq("model"), any(), any(), any(), any(), any());
  }

  @Test
  void legacySnapshotWithoutVerificationKeepsSystemDecisionForReject() throws Exception {
    // v1 快照（无核验能力的历史 Agent）遇到 REJECT 保持原行为，不强制拒绝。
    AiReviewCompleteRequest request = withSnapshot(jobSnapshot(), RUN_TOKEN, scores(40));

    service.complete(agentAuth(), JOB_ID, request);

    verify(repository).createResult(eq(JOB_ID), any(), eq(40.0), eq("REJECT"), any(),
        any(), any(), any(), any(), any(), eq("model"), any(), any(), any(), any(), any());
  }

  @Test
  void frozenContextCompleteRequiresMatchingContextSnapshot() throws Exception {
    ObjectNode context = contextNode();
    ObjectNode snapshot = jobSnapshotWithContext(context);
    when(repository.lockJob(JOB_ID)).thenReturn(Optional.of(jobWithContext(context.toString())));

    service.complete(agentAuth(), JOB_ID, withSnapshot(snapshot, RUN_TOKEN, scores(85)));

    verify(repository).createResult(eq(JOB_ID), any(), eq(85.0), eq("PASS"), any(),
        any(), any(), any(), any(), any(), eq("model"), any(), any(), any(), any(), any());
  }

  @Test
  void frozenContextRejectsSnapshotWithoutContext() throws Exception {
    ObjectNode context = contextNode();
    // 快照本身是合法 v2，但不携带上下文；DB 已冻结上下文，必须拒绝。
    ObjectNode snapshot = jobSnapshotWithVerification(
        AiReviewExecutionSnapshotFixtures.verificationNotRequired(objectMapper));
    when(repository.lockJob(JOB_ID)).thenReturn(Optional.of(jobWithContext(context.toString())));

    assertThatThrownBy(() -> service.complete(agentAuth(), JOB_ID,
        withSnapshot(snapshot, RUN_TOKEN, scores(85))))
        .isInstanceOfSatisfying(ApiException.class,
            failure -> assertThat(failure.getCode()).isEqualTo("INVALID_AI_REVIEW_SNAPSHOT"));
    verify(repository, never()).markSucceeded(anyLong());
  }

  @Test
  void frozenContextRejectsTamperedContextHash() throws Exception {
    ObjectNode context = contextNode();
    ObjectNode snapshot = jobSnapshotWithContext(context);
    ObjectNode other = context.deepCopy().put("retrievalVersion", "tampered");
    when(repository.lockJob(JOB_ID)).thenReturn(Optional.of(jobWithContext(other.toString())));

    assertThatThrownBy(() -> service.complete(agentAuth(), JOB_ID,
        withSnapshot(snapshot, RUN_TOKEN, scores(85))))
        .isInstanceOfSatisfying(ApiException.class,
            failure -> assertThat(failure.getCode()).isEqualTo("INVALID_AI_REVIEW_SNAPSHOT"));
    verify(repository, never()).markSucceeded(anyLong());
  }

  private ObjectNode jobSnapshotWithContext(ObjectNode context) throws Exception {
    ObjectNode snapshot = jobSnapshotWithVerification(
        AiReviewExecutionSnapshotFixtures.verificationNotRequired(objectMapper));
    when(repository.findJobPayload(JOB_ID)).thenReturn(Optional.of(
        new AiReviewRepository.AiReviewJobPayloadRecord(
            JOB_ID, ANNOTATION_ID, 33L, 55L, "标注质量校验",
            "{\"question\":\"q\",\"answer\":\"answer-a\"}", "text", null, null,
            "{\"answer\":\"answer-a\"}", "{}", RULE_SNAPSHOT, context.toString())));
    return AiReviewExecutionSnapshotFixtures.withContext(objectMapper, snapshot, context);
  }

  private ObjectNode contextNode() {
    ObjectNode context = objectMapper.createObjectNode();
    context.put("retrievalVersion", "lexical-few-shot-v1");
    context.putArray("examples");
    return context;
  }

  private ObjectNode jobSnapshotWithVerification(ObjectNode verification) throws Exception {
    when(repository.findJobPayload(JOB_ID)).thenReturn(Optional.of(
        new AiReviewRepository.AiReviewJobPayloadRecord(JOB_ID, ANNOTATION_ID, 33L, "标注质量校验",
            "{\"question\":\"q\",\"answer\":\"answer-a\"}", "text", null, null,
            "{\"answer\":\"answer-a\"}", "{}", RULE_SNAPSHOT)));
    ObjectNode rule = (ObjectNode) objectMapper.readTree(RULE_SNAPSHOT);
    rule.set("dimensions", objectMapper.valueToTree(List.of(new AiReviewDimension("accuracy", "准确", 1.0, 100.0))));
    AiReviewExecutionSnapshots snapshots = new AiReviewExecutionSnapshots(objectMapper);
    // input 必须与服务端 buildRawPayload + readJson 构造的完全一致，证据已在原文中。
    ObjectNode input = snapshots.input("标注质量校验",
        objectMapper.createObjectNode().put("question", "q").put("answer", "answer-a").put("media_type", "text"),
        objectMapper.createObjectNode().put("answer", "answer-a"), objectMapper.createObjectNode());
    ObjectNode snapshot = AiReviewExecutionSnapshotFixtures.create(objectMapper, input, rule, "job");
    ((ObjectNode) snapshot.get("identity")).put("taskId", "33").put("annotationId", "22").put("jobId", "11");
    return AiReviewExecutionSnapshotFixtures.withVerification(objectMapper, snapshot, input, verification);
  }

  private ObjectNode jobSnapshot() throws Exception {
    when(repository.findJobPayload(JOB_ID)).thenReturn(Optional.of(
        new AiReviewRepository.AiReviewJobPayloadRecord(JOB_ID, ANNOTATION_ID, 33L, "标注质量校验",
            "{}", "text", null, null, "{}", "{}", RULE_SNAPSHOT)));
    ObjectNode rule = (ObjectNode) objectMapper.readTree(RULE_SNAPSHOT);
    rule.set("dimensions", objectMapper.valueToTree(List.of(new AiReviewDimension("accuracy", "准确", 1.0, 100.0))));
    AiReviewExecutionSnapshots snapshots = new AiReviewExecutionSnapshots(objectMapper);
    ObjectNode input = snapshots.input("标注质量校验", objectMapper.createObjectNode().put("media_type", "text"),
        objectMapper.createObjectNode(), objectMapper.createObjectNode());
    ObjectNode snapshot = AiReviewExecutionSnapshotFixtures.create(objectMapper, input, rule, "job");
    ((ObjectNode) snapshot.get("identity")).put("taskId", "33").put("annotationId", "22").put("jobId", "11");
    return snapshot;
  }

  private AiReviewCompleteRequest withSnapshot(ObjectNode snapshot, String runToken) {
    return withSnapshot(snapshot, runToken, scores(85));
  }

  private AiReviewCompleteRequest withSnapshot(ObjectNode snapshot, String runToken,
      ObjectNode scores) {
    return new AiReviewCompleteRequest(runToken, scores, scores.path("accuracy").asDouble(85.0), "PASS", "ok",
        objectMapper.createArrayNode(), objectMapper.createArrayNode(), objectMapper.createArrayNode(),
        "prompt", snapshot.path("attempts").isArray() ? snapshot.path("attempts").get(0).get("rawResponse") : null,
        "model", 10, 1, 2, 3, snapshot);
  }

  private AiReviewCompleteRequest request(
      com.fasterxml.jackson.databind.JsonNode scores,
      Double totalScore,
      String decision) {
    return new AiReviewCompleteRequest(
        RUN_TOKEN,
        scores,
        totalScore,
        decision,
        "ok",
        objectMapper.createArrayNode(),
        objectMapper.createArrayNode(),
        objectMapper.createArrayNode(),
        "prompt",
        objectMapper.createObjectNode(),
        "model",
        10,
        1,
        2,
        3);
  }

  private ObjectNode scores(double value) {
    return objectMapper.createObjectNode().put("accuracy", value);
  }

  private static AiReviewRepository.AiReviewJobRecord job(String ruleSnapshot) {
    LocalDateTime now = LocalDateTime.of(2026, 11, 16, 10, 0);
    return new AiReviewRepository.AiReviewJobRecord(
        JOB_ID, ANNOTATION_ID, 1, 33L, "标注质量校验", 1, 5, 7L, "默认质量预审规则", ruleSnapshot,
        "running", RUN_TOKEN, 0, 0, null, null,
        now, now, null, now, now, now, null, null, null, null, null);
  }

  private static AiReviewRepository.AiReviewJobRecord jobWithContext(String contextSnapshotJson) {
    LocalDateTime now = LocalDateTime.of(2026, 11, 16, 10, 0);
    return new AiReviewRepository.AiReviewJobRecord(
        JOB_ID, ANNOTATION_ID, 1, 33L, "标注质量校验", 1, 5, 7L, "默认质量预审规则", RULE_SNAPSHOT,
        contextSnapshotJson, "running", RUN_TOKEN, 0, 0, null, null,
        now, now, null, now, now, now, null, null, null, null, null);
  }

  private static UsernamePasswordAuthenticationToken agentAuth() {
    return new UsernamePasswordAuthenticationToken(
        new AuthenticatedUser(9L, "system_agent", "System Agent", List.of("system_agent"), List.of()),
        null);
  }
}
