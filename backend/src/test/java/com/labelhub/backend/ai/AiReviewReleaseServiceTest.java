package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewReleaseServiceTest {

  private static final long RULE_ID = 7L;
  private static final long RUN_ID = 99L;
  private static final long TASK_ID = 9L;
  private static final long ANNOTATION_ID = 100L;
  private static final long ITEM_ID = 1000L;
  private static final int BASELINE_VERSION = 1;
  private static final int CANDIDATE_VERSION = 2;
  private static final String DIMENSIONS =
      "[{\"key\":\"accuracy\",\"label\":\"准确性\",\"weight\":1.0,\"maxScore\":100.0}]";
  private static final String MODEL_NAME = "claude-fable-5-1";

  @Mock
  private AiReviewRepository ruleRepository;

  @Mock
  private AiReviewEvalRepository evalRepository;

  @Mock
  private AiReviewReleaseRepository releaseRepository;

  @Mock
  private AiReviewEvaluationEnvironment evaluationEnvironment;

  private final ObjectMapper objectMapper = new ObjectMapper();
  private AiReviewReleaseService service;

  @BeforeEach
  void setUp() {
    service = new AiReviewReleaseService(
        ruleRepository, evalRepository, releaseRepository, objectMapper, evaluationEnvironment);
  }

  @Test
  void publishRejectsRunFromAnotherRule() {
    when(ruleRepository.lockRule(RULE_ID)).thenReturn(Optional.of(draft(CANDIDATE_VERSION, null)));
    when(releaseRepository.findReleaseRun(RUN_ID))
        .thenReturn(Optional.of(run(RULE_ID + 1, BASELINE_VERSION, CANDIDATE_VERSION)));

    assertThatThrownBy(() -> service.publish(ownerAuth(), RULE_ID, request(RUN_ID, CANDIDATE_VERSION)))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_EVAL_RUN_NOT_FOUND");
        });
  }

  @Test
  void publishRejectsStaleExpectedVersion() {
    when(ruleRepository.lockRule(RULE_ID)).thenReturn(Optional.of(draft(CANDIDATE_VERSION, null)));
    when(releaseRepository.findReleaseRun(RUN_ID))
        .thenReturn(Optional.of(run(RULE_ID, BASELINE_VERSION, CANDIDATE_VERSION)));

    assertThatThrownBy(() -> service.publish(ownerAuth(), RULE_ID, request(RUN_ID, CANDIDATE_VERSION + 1)))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_RELEASE_VERSION_CONFLICT");
        });
    verify(ruleRepository, never()).publishRule(eq(RULE_ID), eq(CANDIDATE_VERSION + 1));
  }

  @Test
  void publishRejectsEnvironmentMismatch() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    stubReleaseRunAndItems(draft, context, items(ANNOTATION_ID));

    ObjectNode changed = environment.deepCopy();
    ((ObjectNode) changed.get("primary")).put("model", "different-model");
    when(evaluationEnvironment.capture()).thenReturn(changed);

    assertThatThrownBy(() -> service.publish(ownerAuth(), RULE_ID, request(RUN_ID, CANDIDATE_VERSION)))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_RELEASE_GATE_FAILED");
          assertThat((List<String>) exception.getInvalidItems())
              .contains("evaluation environment no longer matches the current runtime");
        });
  }

  @Test
  void publishRejectsGateReasons() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    stubValidPublish(draft, environment, context);

    try (MockedStatic<AiReviewReleaseGate> gate =
             mockStatic(AiReviewReleaseGate.class)) {
      gate.when(() -> AiReviewReleaseGate.rejectReasons(any(JsonNode.class), anyBoolean()))
          .thenReturn(List.of("candidate false reject rate is too high"));

      assertThatThrownBy(() -> service.publish(ownerAuth(), RULE_ID, request(RUN_ID, CANDIDATE_VERSION)))
          .isInstanceOfSatisfying(ApiException.class, exception -> {
            assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(exception.getCode()).isEqualTo("AI_REVIEW_RELEASE_GATE_FAILED");
            assertThat((List<String>) exception.getInvalidItems())
                .contains("candidate false reject rate is too high");
          });
    }
  }

  @Test
  void publishSuccessMovesPointer() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    stubValidPublish(draft, environment, context);
    when(ruleRepository.publishRule(RULE_ID, CANDIDATE_VERSION)).thenReturn(1);

    try (MockedStatic<AiReviewReleaseGate> gate =
             mockStatic(AiReviewReleaseGate.class)) {
      gate.when(() -> AiReviewReleaseGate.rejectReasons(any(JsonNode.class), anyBoolean()))
          .thenReturn(List.of());

      AiReviewReleaseResponse response =
          service.publish(ownerAuth(), RULE_ID, request(RUN_ID, CANDIDATE_VERSION));

      assertThat(response.ruleId()).isEqualTo(Long.toString(RULE_ID));
      assertThat(response.publishedVersion()).isEqualTo(CANDIDATE_VERSION);
      assertThat(response.version()).isEqualTo(CANDIDATE_VERSION);
      assertThat(response.status()).isEqualTo("enabled");
      assertThat(response.hasUnpublishedChanges()).isFalse();
      verify(ruleRepository).publishRule(RULE_ID, CANDIDATE_VERSION);
    }
  }

  @Test
  void publishRejectsContextCandidateVersionMismatch() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    context.put("candidateVersion", CANDIDATE_VERSION + 1);
    sealManifest(context);
    stubValidPublish(draft, environment, context);

    assertGateRejects("evaluation manifest candidate version does not match run");
  }

  @Test
  void publishRejectsNonBooleanBootstrap() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    context.put("bootstrap", "false");
    sealManifest(context);
    stubValidPublish(draft, environment, context);

    assertGateRejects("evaluation manifest bootstrap flag is missing or not boolean");
  }

  @Test
  void publishRejectsInconsistentBootstrap() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    context.put("bootstrap", true);
    sealManifest(context);
    stubValidPublish(draft, environment, context);

    assertGateRejects("evaluation manifest bootstrap flag does not match run versions");
  }

  @Test
  void publishRejectsBaselineRuleHashMismatch() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    when(ruleRepository.lockRule(RULE_ID)).thenReturn(Optional.of(draft));
    when(releaseRepository.findReleaseRun(RUN_ID)).thenReturn(Optional.of(
        runWithContext(RULE_ID, BASELINE_VERSION, CANDIDATE_VERSION, context)));
    when(ruleRepository.findRuleVersion(RULE_ID, BASELINE_VERSION))
        .thenReturn(Optional.of(baselineVersionRecord("改动后的提示词 {{answer}}")));
    when(evaluationEnvironment.capture()).thenReturn(environment.deepCopy());
    when(evalRepository.listItems(RUN_ID)).thenReturn(items(ANNOTATION_ID));

    assertGateRejects("baseline rule content changed since evaluation");
  }

  @Test
  void publishRejectsItemAnnotationOutsideManifest() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    List<AiReviewEvalRepository.EvalItemRecord> items =
        List.of(item(ANNOTATION_ID, BASELINE_VERSION), item(ANNOTATION_ID + 1, CANDIDATE_VERSION));
    stubValidPublish(draft, environment, context, items);

    assertGateRejects("evaluation item annotation " + (ANNOTATION_ID + 1) + " is not in the manifest");
  }

  @Test
  void publishRejectsItemIrrelevantVersion() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    List<AiReviewEvalRepository.EvalItemRecord> items =
        List.of(item(ANNOTATION_ID, BASELINE_VERSION), item(ANNOTATION_ID, CANDIDATE_VERSION + 5));
    stubValidPublish(draft, environment, context, items);

    assertGateRejects("evaluation item has irrelevant rule version " + (CANDIDATE_VERSION + 5));
  }

  @Test
  void publishRejectsNonSuccessItem() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    List<AiReviewEvalRepository.EvalItemRecord> items = List.of(
        item(ANNOTATION_ID, BASELINE_VERSION),
        item(ANNOTATION_ID, CANDIDATE_VERSION, "failed", executionSnapshot(MODEL_NAME)));
    stubValidPublish(draft, environment, context, items);

    assertGateRejects("evaluation item is not success");
  }

  @Test
  void publishRejectsDuplicateItem() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    List<AiReviewEvalRepository.EvalItemRecord> items =
        List.of(item(ANNOTATION_ID, BASELINE_VERSION), item(ANNOTATION_ID, BASELINE_VERSION));
    stubValidPublish(draft, environment, context, items);

    assertGateRejects("duplicate evaluation item for annotation " + ANNOTATION_ID
        + " version " + BASELINE_VERSION);
  }

  @Test
  void publishRejectsRunTotalItemsMismatch() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    when(ruleRepository.lockRule(RULE_ID)).thenReturn(Optional.of(draft));
    when(releaseRepository.findReleaseRun(RUN_ID)).thenReturn(Optional.of(
        runWithContext(RULE_ID, BASELINE_VERSION, CANDIDATE_VERSION, context, 3, 3, 0)));
    when(ruleRepository.findRuleVersion(RULE_ID, BASELINE_VERSION))
        .thenReturn(Optional.of(baselineVersionRecord()));
    when(evaluationEnvironment.capture()).thenReturn(environment.deepCopy());
    when(evalRepository.listItems(RUN_ID)).thenReturn(items(ANNOTATION_ID));

    assertGateRejects("evaluation run total items does not match manifest");
  }

  @Test
  void publishRejectsDuplicateManifestItemId() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = objectMapper.createObjectNode();
    context.put("datasetVersion", "gold-eval-v1");
    context.put("baselineVersion", BASELINE_VERSION);
    context.put("candidateVersion", CANDIDATE_VERSION);
    context.put("bootstrap", false);
    ArrayNode samples = context.putArray("samples");
    for (long annotationId : new long[]{ANNOTATION_ID, ANNOTATION_ID + 1}) {
      ObjectNode sample = samples.addObject();
      sample.put("annotationId", Long.toString(annotationId));
      sample.put("itemId", ITEM_ID);
      sample.put("expectedDecision", "approve");
    }
    context.set("environment", environment);
    sealRuleAndEnvironmentHashes(context, draft, environment);

    when(ruleRepository.lockRule(RULE_ID)).thenReturn(Optional.of(draft));
    when(releaseRepository.findReleaseRun(RUN_ID)).thenReturn(Optional.of(
        runWithContext(RULE_ID, BASELINE_VERSION, CANDIDATE_VERSION, context, 4, 4, 0)));
    when(ruleRepository.findRuleVersion(RULE_ID, BASELINE_VERSION))
        .thenReturn(Optional.of(baselineVersionRecord()));
    when(evaluationEnvironment.capture()).thenReturn(environment.deepCopy());
    when(evalRepository.listItems(RUN_ID)).thenReturn(List.of(
        item(ANNOTATION_ID, BASELINE_VERSION),
        item(ANNOTATION_ID, CANDIDATE_VERSION),
        item(ANNOTATION_ID + 1, BASELINE_VERSION),
        item(ANNOTATION_ID + 1, CANDIDATE_VERSION)));

    assertGateRejects("duplicate evaluation sample item " + ITEM_ID);
  }

  @Test
  void publishRejectsMissingExecutionSnapshot() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    List<AiReviewEvalRepository.EvalItemRecord> items = List.of(
        item(ANNOTATION_ID, BASELINE_VERSION),
        item(ANNOTATION_ID, CANDIDATE_VERSION, "success", null));
    stubValidPublish(draft, environment, context, items);

    assertGateRejects("evaluation item execution snapshot is missing");
  }

  @Test
  void publishRejectsUnparseableExecutionSnapshot() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    List<AiReviewEvalRepository.EvalItemRecord> items = List.of(
        item(ANNOTATION_ID, BASELINE_VERSION),
        item(ANNOTATION_ID, CANDIDATE_VERSION, "success", "{not-json"));
    stubValidPublish(draft, environment, context, items);

    assertGateRejects("evaluation item execution snapshot cannot be parsed");
  }

  @Test
  void publishRejectsExecutionModelParamMismatch() {
    AiReviewRepository.AiReviewRuleRecord draft = draft(CANDIDATE_VERSION, null);
    ObjectNode environment = environment();
    ObjectNode context = validContext(draft, environment);
    List<AiReviewEvalRepository.EvalItemRecord> items = List.of(
        item(ANNOTATION_ID, BASELINE_VERSION),
        item(ANNOTATION_ID, CANDIDATE_VERSION, "success", executionSnapshot("different-model")));
    stubValidPublish(draft, environment, context, items);

    assertGateRejects("evaluation item model configuration does not match the frozen environment");
  }

  private void assertGateRejects(String reason) {
    assertThatThrownBy(() -> service.publish(ownerAuth(), RULE_ID, request(RUN_ID, CANDIDATE_VERSION)))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_RELEASE_GATE_FAILED");
          assertThat((List<String>) exception.getInvalidItems()).contains(reason);
        });
  }

  private ObjectNode validContext(AiReviewRepository.AiReviewRuleRecord draft, ObjectNode environment) {
    ObjectNode context = objectMapper.createObjectNode();
    context.put("datasetVersion", "gold-eval-v1");
    context.put("baselineVersion", BASELINE_VERSION);
    context.put("candidateVersion", CANDIDATE_VERSION);
    context.put("bootstrap", false);
    ArrayNode samples = context.putArray("samples");
    ObjectNode sample = samples.addObject();
    sample.put("annotationId", Long.toString(ANNOTATION_ID));
    sample.put("itemId", ITEM_ID);
    sample.put("expectedDecision", "approve");
    context.set("environment", environment);
    sealRuleAndEnvironmentHashes(context, draft, environment);
    return context;
  }

  private void sealRuleAndEnvironmentHashes(
      ObjectNode context,
      AiReviewRepository.AiReviewRuleRecord draft,
      ObjectNode environment) {
    AiReviewExecutionSnapshots hashes = new AiReviewExecutionSnapshots(objectMapper);
    JsonNode candidateSnapshot = readTree(AiReviewRuleSnapshots.write(objectMapper, draft));
    ((ObjectNode) candidateSnapshot).remove("scopeTaskTitle");
    context.put("candidateRuleHash", hashes.hash(candidateSnapshot));

    JsonNode baselineSnapshot = readTree(AiReviewRuleSnapshots.write(
        objectMapper, AiReviewRuleSnapshots.toRuleRecord(baselineVersionRecord(), null)));
    ((ObjectNode) baselineSnapshot).remove("scopeTaskTitle");
    context.put("baselineRuleHash", hashes.hash(baselineSnapshot));

    context.put("environmentHash", hashes.hash(environment));
    context.put("capturedAt", "2026-11-20T00:00:00Z");

    JsonNode body = context.deepCopy();
    ((ObjectNode) body).remove("manifestHash");
    ((ObjectNode) body).remove("capturedAt");
    context.put("manifestHash", hashes.hash(body));
  }

  private void sealManifest(ObjectNode context) {
    AiReviewExecutionSnapshots hashes = new AiReviewExecutionSnapshots(objectMapper);
    context.remove("manifestHash");
    context.remove("capturedAt");
    context.put("capturedAt", "2026-11-20T00:00:00Z");
    JsonNode body = context.deepCopy();
    ((ObjectNode) body).remove("manifestHash");
    ((ObjectNode) body).remove("capturedAt");
    context.put("manifestHash", hashes.hash(body));
  }

  private void stubValidPublish(
      AiReviewRepository.AiReviewRuleRecord draft,
      ObjectNode environment,
      ObjectNode context) {
    stubValidPublish(draft, environment, context, items(ANNOTATION_ID));
  }

  private void stubValidPublish(
      AiReviewRepository.AiReviewRuleRecord draft,
      ObjectNode environment,
      ObjectNode context,
      List<AiReviewEvalRepository.EvalItemRecord> items) {
    stubReleaseRunAndItems(draft, context, items);
    when(evaluationEnvironment.capture()).thenReturn(environment.deepCopy());
  }

  private void stubReleaseRunAndItems(
      AiReviewRepository.AiReviewRuleRecord draft,
      JsonNode context,
      List<AiReviewEvalRepository.EvalItemRecord> items) {
    when(ruleRepository.lockRule(RULE_ID)).thenReturn(Optional.of(draft));
    when(releaseRepository.findReleaseRun(RUN_ID)).thenReturn(Optional.of(
        runWithContext(RULE_ID, BASELINE_VERSION, CANDIDATE_VERSION, context)));
    when(ruleRepository.findRuleVersion(RULE_ID, BASELINE_VERSION))
        .thenReturn(Optional.of(baselineVersionRecord()));
    when(evalRepository.listItems(RUN_ID)).thenReturn(items);
  }

  private ObjectNode environment() {
    ObjectNode environment = objectMapper.createObjectNode();
    ObjectNode primary = environment.putObject("primary");
    primary.put("endpoint", "https://example.invalid/v1");
    primary.put("useFullUrl", false);
    primary.put("model", MODEL_NAME);
    primary.putNull("reasoningEffort");
    primary.put("wireApi", "responses");
    return environment;
  }

  private AiReviewReleaseRequest request(long runId, int expectedVersion) {
    return new AiReviewReleaseRequest(Long.toString(runId), expectedVersion);
  }

  private AiReviewRepository.AiReviewRuleRecord draft(int version, Integer publishedVersion) {
    return new AiReviewRepository.AiReviewRuleRecord(
        RULE_ID,
        "规则",
        null,
        null,
        "请审核 {{answer}}",
        DIMENSIONS,
        80,
        70,
        2,
        30,
        publishedVersion == null ? "disabled" : "enabled",
        version,
        publishedVersion,
        "owner",
        LocalDateTime.of(2026, 11, 13, 10, 0),
        LocalDateTime.of(2026, 11, 13, 10, 0));
  }

  private AiReviewRepository.AiReviewRuleVersionRecord baselineVersionRecord() {
    return baselineVersionRecord("请审核 {{answer}}");
  }

  private AiReviewRepository.AiReviewRuleVersionRecord baselineVersionRecord(String promptTemplate) {
    return new AiReviewRepository.AiReviewRuleVersionRecord(
        RULE_ID,
        BASELINE_VERSION,
        "规则",
        null,
        promptTemplate,
        DIMENSIONS,
        80.0,
        70.0,
        2,
        30,
        "enabled",
        "owner",
        "test",
        LocalDateTime.of(2026, 11, 13, 10, 0));
  }

  private AiReviewReleaseRepository.ReleaseRunRecord run(
      long ruleId, int baselineVersion, int candidateVersion) {
    return new AiReviewReleaseRepository.ReleaseRunRecord(
        RUN_ID, ruleId, baselineVersion, candidateVersion, TASK_ID,
        "completed", 2, 2, 0, null);
  }

  private AiReviewReleaseRepository.ReleaseRunRecord runWithContext(
      long ruleId, int baselineVersion, int candidateVersion, JsonNode context) {
    return runWithContext(ruleId, baselineVersion, candidateVersion, context, 2, 2, 0);
  }

  private AiReviewReleaseRepository.ReleaseRunRecord runWithContext(
      long ruleId,
      int baselineVersion,
      int candidateVersion,
      JsonNode context,
      int totalItems,
      int completedItems,
      int failedItems) {
    return new AiReviewReleaseRepository.ReleaseRunRecord(
        RUN_ID, ruleId, baselineVersion, candidateVersion, TASK_ID,
        "completed", totalItems, completedItems, failedItems, context.toString());
  }

  private List<AiReviewEvalRepository.EvalItemRecord> items(long annotationId) {
    return List.of(
        item(annotationId, BASELINE_VERSION),
        item(annotationId, CANDIDATE_VERSION));
  }

  private AiReviewEvalRepository.EvalItemRecord item(long annotationId, int ruleVersion) {
    return item(annotationId, ruleVersion, "success", executionSnapshot(MODEL_NAME));
  }

  private AiReviewEvalRepository.EvalItemRecord item(
      long annotationId, int ruleVersion, String status, String executionSnapshotJson) {
    return new AiReviewEvalRepository.EvalItemRecord(
        0L,
        annotationId,
        ruleVersion,
        status,
        "PASS",
        90.0,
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
        executionSnapshotJson);
  }

  private static String executionSnapshot(String model) {
    return "{\"model\":{"
        + "\"endpoint\":\"https://example.invalid/v1\","
        + "\"useFullUrl\":false,"
        + "\"model\":\"" + model + "\","
        + "\"reasoningEffort\":null,"
        + "\"wireApi\":\"responses\"}}";
  }

  private JsonNode readTree(String json) {
    try {
      return objectMapper.readTree(json);
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  private static UsernamePasswordAuthenticationToken ownerAuth() {
    AuthenticatedUser owner = new AuthenticatedUser(
        1L, "owner", "Owner", List.of("owner"), List.of());
    return new UsernamePasswordAuthenticationToken(owner, null, List.of());
  }
}
