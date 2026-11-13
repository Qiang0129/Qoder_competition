package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.annotation.AnnotationRepository;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.workflow.StateMachineService;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewServicePreviewTest {

  private static final long ANNOTATION_ID = 123L;
  private static final ObjectMapper MAPPER = new ObjectMapper();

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

  private AiReviewService service;

  @BeforeEach
  void setUp() {
    service = new AiReviewService(
        repository,
        qualityRepository,
        annotationRepository,
        previewClient,
        stateMachineService,
        MAPPER,
        new AiReviewProperties());
  }

  @Test
  void previewReturnsPromptWithoutBusinessWrites() throws Exception {
    when(repository.findPreviewSample(ANNOTATION_ID)).thenReturn(Optional.of(sample()));
    when(previewClient.preview(any(JsonNode.class))).thenReturn(previewOnlyResponse());

    AiReviewRulePreviewResponse response = service.previewRule(ownerAuth(), request("preview"));

    assertThat(response.systemPrompt()).isEqualTo("system");
    assertThat(response.userPrompt()).isEqualTo("user");
    assertThat(response.promptChars()).isEqualTo(12);
    assertThat(response.estimatedTokens()).isEqualTo(3);
    assertThat(response.modelName()).isNull();
    assertThat(response.parsed()).isNull();
    verifyNoInteractions(annotationRepository);
  }

  @Test
  void runReturnsParsedResultAndUsage() {
    when(repository.findPreviewSample(ANNOTATION_ID)).thenReturn(Optional.of(sample()));
    when(previewClient.preview(any(JsonNode.class))).thenReturn(previewResponse());

    AiReviewRulePreviewResponse response = service.previewRule(ownerAuth(), request("run"));

    assertThat(response.modelName()).isEqualTo("gpt-preview");
    assertThat(response.parsed()).isNotNull();
    assertThat(response.parsed().path("decision").asText()).isEqualTo("PASS");
    assertThat(response.usage().path("totalTokens").asInt()).isEqualTo(30);
  }

  @Test
  void missingSampleReturns404() {
    when(repository.findPreviewSample(ANNOTATION_ID)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.previewRule(ownerAuth(), request("preview")))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
          assertThat(exception.getCode()).isEqualTo("AI_PREVIEW_SAMPLE_NOT_FOUND");
        });
    verifyNoInteractions(previewClient);
  }

  @Test
  void invalidModeReturns400BeforeAgentCall() {
    assertThatThrownBy(() -> service.previewRule(ownerAuth(), request("compare")))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
          assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_PREVIEW_MODE");
        });
    verifyNoInteractions(previewClient);
  }

  @Test
  void nonOwnerCannotPreview() {
    assertThatThrownBy(() -> service.previewRule(labelerAuth(), request("preview")))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
    verifyNoInteractions(repository, previewClient);
  }

  private static AiReviewRulePreviewRequest request(String mode) {
    return new AiReviewRulePreviewRequest(
        "QA 默认规则",
        null,
        "请审核 {{answer}}",
        List.of(new AiReviewDimension("accuracy", "准确性", 1.0, 100)),
        80,
        70,
        2,
        30,
        "enabled",
        Long.toString(ANNOTATION_ID),
        mode);
  }

  private static AiReviewRepository.PreviewSampleRecord sample() {
    return new AiReviewRepository.PreviewSampleRecord(
        ANNOTATION_ID,
        2041L,
        "任务 A",
        "{\"q\":\"question\"}",
        "{\"a\":\"answer\"}",
        "{\"fields\":[]}");
  }

  private static ObjectNode previewOnlyResponse() {
    ObjectNode response = MAPPER.createObjectNode();
    response.put("systemPrompt", "system");
    response.put("userPrompt", "user");
    response.put("promptChars", 12);
    response.put("estimatedTokens", 3);
    return response;
  }

  private static ObjectNode previewResponse() {
    ObjectNode response = MAPPER.createObjectNode();
    response.put("systemPrompt", "system");
    response.put("userPrompt", "user");
    response.put("promptChars", 12);
    response.put("estimatedTokens", 3);
    response.put("modelName", "gpt-preview");
    response.put("latencyMs", 42);
    ObjectNode parsed = response.putObject("parsed");
    parsed.put("decision", "PASS");
    parsed.put("totalScore", 90);
    ObjectNode usage = response.putObject("usage");
    usage.put("inputTokens", 20);
    usage.put("outputTokens", 10);
    usage.put("totalTokens", 30);
    return response;
  }

  private static UsernamePasswordAuthenticationToken ownerAuth() {
    return auth(1L, "owner");
  }

  private static UsernamePasswordAuthenticationToken labelerAuth() {
    return auth(2L, "labeler");
  }

  private static UsernamePasswordAuthenticationToken auth(long id, String role) {
    return new UsernamePasswordAuthenticationToken(
        new AuthenticatedUser(id, role, role, List.of(role), List.of()), null);
  }
}
