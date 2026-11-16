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
        new AiReviewProperties());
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
        eq(3));
  }

  @Test
  void computesWhenModelValuesAreMissing() throws Exception {
    service.complete(agentAuth(), JOB_ID, request(scores(85), null, null));

    verify(repository).createResult(
        eq(JOB_ID), any(), eq(85.0), eq("PASS"), any(), any(), any(), any(), any(), any(),
        any(), any(), any(), any(), any());
  }

  @Test
  void appliesNeedHumanThreshold() throws Exception {
    service.complete(agentAuth(), JOB_ID, request(scores(70), 70.0, "PASS"));

    verify(repository).createResult(
        eq(JOB_ID), any(), eq(70.0), eq("NEED_HUMAN_REVIEW"), any(), any(), any(), any(), any(),
        any(), any(), any(), any(), any(), any());
  }

  @Test
  void rejectsUnknownDimension() throws Exception {
    ObjectNode scores = scores(80).put("overall", 90);

    assertThatThrownBy(() -> service.complete(agentAuth(), JOB_ID, request(scores, 80.0, "PASS")))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_RESULT"));
    verify(repository, never()).createResult(
        anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
        any(), any(), any());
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

  private static UsernamePasswordAuthenticationToken agentAuth() {
    return new UsernamePasswordAuthenticationToken(
        new AuthenticatedUser(9L, "system_agent", "System Agent", List.of("system_agent"), List.of()),
        null);
  }
}
