package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.auth.ApiException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;

/** 采集服务：分类规则、provenance、revise 冻结、时间关联与失败路径。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewFeedbackCaptureServiceTest {

  private static final long ANNOTATION_ID = 22L;
  private static final long ASSIGNMENT_ID = 8L;
  private static final long ITEM_ID = 5L;
  private static final long TASK_ID = 9L;
  private static final long REVIEWER_ID = 3L;
  private static final long HUMAN_REVIEW_ID = 77L;
  private static final long JOB_ID = 11L;
  private static final LocalDateTime REVIEWED_AT = LocalDateTime.of(2026, 11, 20, 10, 0);

  @Mock
  private AiReviewFeedbackRepository feedbackRepository;

  @Mock
  private AiReviewRepository aiReviewRepository;

  private final ObjectMapper mapper = new ObjectMapper();
  private AiReviewFeedbackCaptureService service;

  @BeforeEach
  void setUp() {
    service = new AiReviewFeedbackCaptureService(feedbackRepository, aiReviewRepository, mapper);
    when(feedbackRepository.findHumanReview(ANNOTATION_ID, REVIEWER_ID, 1))
        .thenReturn(Optional.of(review("approve", null)));
  }

  @Test
  void classifyRejectThenApproveIsFalseReject() {
    List<String> types = service.classify("approve", "REJECT", null);
    assertThat(types).containsExactly("FALSE_REJECT");
  }

  @Test
  void classifyPassThenReturnIsFalsePass() {
    List<String> types = service.classify("return", "PASS", null);
    assertThat(types).containsExactly("FALSE_PASS");
  }

  @Test
  void classifyReviseWithChangedFieldsAddsFieldCorrection() {
    List<String> types = service.classify("revise", "PASS", mapper.createArrayNode().add("city"));
    assertThat(types).containsExactly("FALSE_PASS", "FIELD_CORRECTION");
  }

  @Test
  void classifyReviseWithChangedFieldsWorksEvenWithoutAiResult() {
    // FIELD_CORRECTION 不依赖有 AI 结果；revise 且有字段修改时与 NO_AI_REFERENCE 并存。
    List<String> types = service.classify("revise", null, mapper.createArrayNode().add("city"));
    assertThat(types).containsExactly("NO_AI_REFERENCE", "FIELD_CORRECTION");
  }

  @Test
  void classifyAgreementCombinations() {
    assertThat(service.classify("approve", "PASS", null)).containsExactly("AGREEMENT");
    assertThat(service.classify("return", "REJECT", null)).containsExactly("AGREEMENT");
  }

  @Test
  void classifyWithoutAiIsNoAiReference() {
    assertThat(service.classify("approve", null, null)).containsExactly("NO_AI_REFERENCE");
  }

  @Test
  void classifyNeedHumanThenApproveIsUnclassified() {
    assertThat(service.classify("approve", "NEED_HUMAN_REVIEW", null)).containsExactly("UNCLASSIFIED");
  }

  @Test
  void captureWithoutAiFallsBackToHumanReviewCaptureInput() {
    when(feedbackRepository.findAiResultForHumanReview(ANNOTATION_ID, REVIEWED_AT)).thenReturn(Optional.empty());
    when(aiReviewRepository.findPreviewSample(ANNOTATION_ID)).thenReturn(Optional.of(sample()));

    service.capture(REVIEWER_ID, 1, ANNOTATION_ID, ASSIGNMENT_ID, ITEM_ID, TASK_ID,
        "{\"city\":\"北京\"}");

    ArgumentCaptor<String> inputCaptor = ArgumentCaptor.forClass(String.class);
    verify(feedbackRepository).insertSample(
        eq(HUMAN_REVIEW_ID), eq(ANNOTATION_ID), eq(ASSIGNMENT_ID), eq(ITEM_ID), eq(TASK_ID),
        eq(null), eq(null), eq(null), eq("approve"), any(), eq("[\"NO_AI_REFERENCE\"]"),
        eq("{\"city\":\"北京\"}"), eq(null), eq(null),
        inputCaptor.capture(), eq(null), eq("human_review_capture"));
    assertThat(inputCaptor.getValue()).contains("taskTitle", "rawPayload", "answerJson", "schemaSnapshot");
  }

  @Test
  void captureFreezesAiResultFromExecutionSnapshotInput() {
    when(feedbackRepository.findAiResultForHumanReview(ANNOTATION_ID, REVIEWED_AT))
        .thenReturn(Optional.of(aiResult("PASS", "{\"accuracy\":90}", EXECUTION_SNAPSHOT)));

    service.capture(REVIEWER_ID, 1, ANNOTATION_ID, ASSIGNMENT_ID, ITEM_ID, TASK_ID,
        "{\"city\":\"北京\"}");

    ArgumentCaptor<String> inputCaptor = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<String> aiResultCaptor = ArgumentCaptor.forClass(String.class);
    verify(feedbackRepository).insertSample(
        eq(HUMAN_REVIEW_ID), eq(ANNOTATION_ID), eq(ASSIGNMENT_ID), eq(ITEM_ID), eq(TASK_ID),
        eq(JOB_ID), eq(7L), eq(3), eq("approve"), any(), eq("[\"AGREEMENT\"]"),
        eq("{\"city\":\"北京\"}"), eq(null), eq(null),
        inputCaptor.capture(), aiResultCaptor.capture(), eq("execution_snapshot"));
    assertThat(inputCaptor.getValue()).contains("provenanceSource\":\"execution_snapshot");
    assertThat(aiResultCaptor.getValue()).contains("\"decision\":\"PASS\"", "\"totalScore\":90");
    verify(aiReviewRepository, never()).findPreviewSample(anyLong());
  }

  @Test
  void captureFreezesReadonlyExecutionProvenanceAndVerificationSummary() throws Exception {
    when(feedbackRepository.findAiResultForHumanReview(ANNOTATION_ID, REVIEWED_AT))
        .thenReturn(Optional.of(aiResult("PASS", "{}", EXECUTION_SNAPSHOT)));

    service.capture(REVIEWER_ID, 1, ANNOTATION_ID, ASSIGNMENT_ID, ITEM_ID, TASK_ID,
        "{\"city\":\"北京\"}");

    ArgumentCaptor<String> aiResultCaptor = ArgumentCaptor.forClass(String.class);
    verify(feedbackRepository).insertSample(
        eq(HUMAN_REVIEW_ID), eq(ANNOTATION_ID), eq(ASSIGNMENT_ID), eq(ITEM_ID), eq(TASK_ID),
        eq(JOB_ID), eq(7L), eq(3), eq("approve"), any(), eq("[\"AGREEMENT\"]"),
        eq("{\"city\":\"北京\"}"), eq(null), eq(null),
        any(), aiResultCaptor.capture(), eq("execution_snapshot"));
    String snapshotJson = aiResultCaptor.getValue();
    assertThat(snapshotJson).contains("\"executionProvenance\":{");
    assertThat(snapshotJson)
        .contains("\"schemaVersion\":2", "\"capturedAt\":\"2026-11-20", "\"source\":\"complete\"")
        .contains("\"hashes\"")
        .contains("\"verification\":{\"policyVersion\":\"evidence-verification-v1\"")
        .contains("\"required\":true", "\"status\":\"confirmed\"", "\"supported\":true", "\"confidence\":0.9");
    // model 只冻结白名单键：按 JSON 节点分别断言 model / wireApi / timeoutMs，避免忽略合法字段。
    JsonNode aiResult = mapper.readTree(snapshotJson);
    JsonNode provenance = aiResult.path("executionProvenance");
    JsonNode model = provenance.path("model");
    assertThat(model.path("model").asText()).isEqualTo("model");
    assertThat(model.path("wireApi").asText()).isEqualTo("responses");
    assertThat(model.path("timeoutMs").asLong()).isEqualTo(60000L);
    // 顶层 aiResult 不冻结 prompt / attempts / 原始 response。
    assertThat(aiResult.has("prompt")).isFalse();
    assertThat(aiResult.has("attempts")).isFalse();
    assertThat(aiResult.has("rawResponse")).isFalse();
    // executionProvenance 只保留白名单字段；hashes.prompt 是设计要求保存的哈希，不在禁止范围。
    assertThat(provenance.has("prompt")).isFalse();
    assertThat(provenance.has("attempts")).isFalse();
    assertThat(provenance.has("rawResponse")).isFalse();
    // verification 只冻结校准输入字段，不含 reason / evidence / prompt / attempts。
    JsonNode verification = aiResult.path("verification");
    assertThat(verification.has("reason")).isFalse();
    assertThat(verification.has("evidence")).isFalse();
    assertThat(verification.has("prompt")).isFalse();
    assertThat(verification.has("attempts")).isFalse();
    // 白名单外/可能含凭据的 model 字段不冻结。
    assertThat(snapshotJson).doesNotContain("\"endpoint\"");
  }

  @Test
  void captureLeavesProvenanceAndVerificationNullForLegacySnapshots() {
    when(feedbackRepository.findAiResultForHumanReview(ANNOTATION_ID, REVIEWED_AT))
        .thenReturn(Optional.of(aiResult("PASS", "{}", null)));
    when(aiReviewRepository.findPreviewSample(ANNOTATION_ID)).thenReturn(Optional.of(sample()));

    service.capture(REVIEWER_ID, 1, ANNOTATION_ID, ASSIGNMENT_ID, ITEM_ID, TASK_ID,
        "{\"city\":\"北京\"}");

    ArgumentCaptor<String> aiResultCaptor = ArgumentCaptor.forClass(String.class);
    verify(feedbackRepository).insertSample(
        eq(HUMAN_REVIEW_ID), eq(ANNOTATION_ID), eq(ASSIGNMENT_ID), eq(ITEM_ID), eq(TASK_ID),
        eq(JOB_ID), eq(7L), eq(3), eq("approve"), any(), eq("[\"AGREEMENT\"]"),
        eq("{\"city\":\"北京\"}"), eq(null), eq(null),
        any(), aiResultCaptor.capture(), any());
    assertThat(aiResultCaptor.getValue()).contains("\"executionProvenance\":null");
    assertThat(aiResultCaptor.getValue()).contains("\"verification\":null");
  }

  @Test
  void captureReviseFreezesBeforeAfterAndChangedFields() {
    when(feedbackRepository.findHumanReview(ANNOTATION_ID, REVIEWER_ID, 1))
        .thenReturn(Optional.of(review("revise", DIFF)));
    when(feedbackRepository.findAiResultForHumanReview(ANNOTATION_ID, REVIEWED_AT))
        .thenReturn(Optional.of(aiResult("PASS", "{}", null)));
    when(aiReviewRepository.findPreviewSample(ANNOTATION_ID)).thenReturn(Optional.of(sample()));

    service.capture(REVIEWER_ID, 1, ANNOTATION_ID, ASSIGNMENT_ID, ITEM_ID, TASK_ID,
        "{\"city\":\"北京\"}");

    verify(feedbackRepository).insertSample(
        eq(HUMAN_REVIEW_ID), eq(ANNOTATION_ID), eq(ASSIGNMENT_ID), eq(ITEM_ID), eq(TASK_ID),
        eq(JOB_ID), eq(7L), eq(3), eq("revise"), any(),
        eq("[\"FALSE_PASS\",\"FIELD_CORRECTION\"]"),
        eq("{\"city\":\"北京\"}"),
        eq("{\"city\":\"上海\"}"),
        eq("[\"city\"]"),
        any(), any(), eq("human_review_capture"));
  }

  @Test
  void captureReviseWithoutValidAfterAndChangedFieldsFails() {
    when(feedbackRepository.findHumanReview(ANNOTATION_ID, REVIEWER_ID, 1))
        .thenReturn(Optional.of(review("revise", "{\"before\":{}}")));
    when(feedbackRepository.findAiResultForHumanReview(ANNOTATION_ID, REVIEWED_AT))
        .thenReturn(Optional.empty());
    when(aiReviewRepository.findPreviewSample(ANNOTATION_ID)).thenReturn(Optional.of(sample()));

    assertThatThrownBy(() -> service.capture(REVIEWER_ID, 1, ANNOTATION_ID, ASSIGNMENT_ID, ITEM_ID,
        TASK_ID, "{\"city\":\"北京\"}"))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_FEEDBACK_REVISION_DIFF_INVALID");
        });
    verify(feedbackRepository, never()).insertSample(anyLong(), anyLong(), anyLong(), anyLong(), anyLong(),
        any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void captureAiResultWithoutSnapshotFallsBackToCaptureInput() {
    when(feedbackRepository.findAiResultForHumanReview(ANNOTATION_ID, REVIEWED_AT))
        .thenReturn(Optional.of(aiResult("PASS", "{}", null)));
    when(aiReviewRepository.findPreviewSample(ANNOTATION_ID)).thenReturn(Optional.of(sample()));

    service.capture(REVIEWER_ID, 1, ANNOTATION_ID, ASSIGNMENT_ID, ITEM_ID, TASK_ID,
        "{\"city\":\"北京\"}");

    verify(feedbackRepository).insertSample(
        eq(HUMAN_REVIEW_ID), eq(ANNOTATION_ID), eq(ASSIGNMENT_ID), eq(ITEM_ID), eq(TASK_ID),
        eq(JOB_ID), eq(7L), eq(3), eq("approve"), any(), eq("[\"AGREEMENT\"]"),
        eq("{\"city\":\"北京\"}"), eq(null), eq(null),
        any(), any(), eq("human_review_capture"));
  }

  @Test
  void missingHumanReviewRowFailsInsteadOfSilentSkip() {
    when(feedbackRepository.findHumanReview(ANNOTATION_ID, REVIEWER_ID, 1)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.capture(REVIEWER_ID, 1, ANNOTATION_ID, ASSIGNMENT_ID, ITEM_ID,
        TASK_ID, "{}"))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_FEEDBACK_REVIEW_NOT_FOUND");
        });
    verify(feedbackRepository, never()).insertSample(anyLong(), anyLong(), anyLong(), anyLong(), anyLong(),
        any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void missingHumanReviewCreatedAtFailsInsteadOfUsingClockFallback() {
    when(feedbackRepository.findHumanReview(ANNOTATION_ID, REVIEWER_ID, 1))
        .thenReturn(Optional.of(new AiReviewFeedbackRepository.HumanReviewRecord(
            HUMAN_REVIEW_ID, ANNOTATION_ID, REVIEWER_ID, 1, "approve", "理由", null, null)));

    assertThatThrownBy(() -> service.capture(REVIEWER_ID, 1, ANNOTATION_ID, ASSIGNMENT_ID, ITEM_ID,
        TASK_ID, "{}"))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_FEEDBACK_REVIEW_CREATED_AT_MISSING");
        });
    verify(feedbackRepository, never()).insertSample(anyLong(), anyLong(), anyLong(), anyLong(), anyLong(),
        any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void missingAnnotationContextFailsInsteadOfFabricatingInput() {
    when(feedbackRepository.findAiResultForHumanReview(ANNOTATION_ID, REVIEWED_AT)).thenReturn(Optional.empty());
    when(aiReviewRepository.findPreviewSample(ANNOTATION_ID)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.capture(REVIEWER_ID, 1, ANNOTATION_ID, ASSIGNMENT_ID, ITEM_ID,
        TASK_ID, "{}"))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_FEEDBACK_SAMPLE_CONTEXT_MISSING");
        });
  }

  @Test
  void escalateDecisionIsRejectedByCapture() {
    when(feedbackRepository.findHumanReview(ANNOTATION_ID, REVIEWER_ID, 1))
        .thenReturn(Optional.of(review("escalate", null)));

    assertThatThrownBy(() -> service.capture(REVIEWER_ID, 1, ANNOTATION_ID, ASSIGNMENT_ID, ITEM_ID,
        TASK_ID, "{}"))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("AI_REVIEW_FEEDBACK_DECISION_UNSUPPORTED"));
  }

  private static final String DIFF =
      "{\"before\":{\"city\":\"北京\"},\"after\":{\"city\":\"上海\"},\"changedFields\":[\"city\"]}";

  /** v2 执行快照：含白名单 model、verification、prompt 与 attempts（后两者不得被冻结）。 */
  private static final String EXECUTION_SNAPSHOT = """
      {
        "schemaVersion": 2,
        "capturedAt": "2026-11-20T09:55:00Z",
        "source": "complete",
        "identity": {"taskId": "9", "annotationId": "22", "jobId": "11"},
        "input": {"taskTitle": "任务", "answerJson": {}},
        "rule": {},
        "prompt": {"system": "秘密", "user": "秘密"},
        "model": {"endpoint": "https://internal", "model": "model", "reasoningEffort": null,
                  "wireApi": "responses", "timeoutMs": 60000},
        "hashes": {"input": "h1", "rule": "h2", "prompt": "h3", "model": "h4",
                   "scoring": "h5", "verification": "h6"},
        "verification": {"policyVersion": "evidence-verification-v1", "required": true,
                         "status": "confirmed", "supported": true, "confidence": 0.9,
                         "reason": "证据与原文一致", "evidence": ["引用"],
                         "prompt": {}, "attempts": []},
        "attempts": [{"phase": "initial", "userPrompt": "秘密", "success": true}]
      }""";

  private AiReviewFeedbackRepository.HumanReviewRecord review(String decision, String diffJson) {
    return new AiReviewFeedbackRepository.HumanReviewRecord(
        HUMAN_REVIEW_ID, ANNOTATION_ID, REVIEWER_ID, 1, decision, "理由", diffJson, REVIEWED_AT);
  }

  private AiReviewRepository.PreviewSampleRecord sample() {
    return new AiReviewRepository.PreviewSampleRecord(
        ANNOTATION_ID, TASK_ID, "任务", "{\"text\":\"题目\"}", "{\"city\":\"北京\"}",
        "{\"fields\":[]}");
  }

  private AiReviewFeedbackRepository.SampleAiResultRecord aiResult(
      String decision, String scoresJson, String executionSnapshotJson) {
    return new AiReviewFeedbackRepository.SampleAiResultRecord(
        JOB_ID, ANNOTATION_ID, 7L, "{\"version\":3}", decision, 90.0, scoresJson,
        "ok", "[]", "[]", "[]", "model", executionSnapshotJson, REVIEWED_AT.minusMinutes(5));
  }
}
