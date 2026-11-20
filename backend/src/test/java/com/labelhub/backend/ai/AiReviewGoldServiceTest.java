package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
class AiReviewGoldServiceTest {

  private static final long SAMPLE_ID = 5L;
  private static final long RULE_ID = 7L;

  @Mock
  private AiReviewGoldRepository goldRepository;

  @Mock
  private AiReviewRepository aiReviewRepository;

  private AiReviewGoldService service;

  @BeforeEach
  void setUp() {
    service = new AiReviewGoldService(goldRepository, aiReviewRepository, new ObjectMapper());
  }

  @Test
  void updateGoldLabelsRejectsNonOwner() {
    assertThatThrownBy(() -> service.updateGoldLabels(reviewerAuth(), SAMPLE_ID, null))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("FORBIDDEN");
  }

  @Test
  void updateGoldLabelsRequiresGoldSample() {
    when(goldRepository.lockSampleForUpdate(SAMPLE_ID)).thenReturn(Optional.of(
        new AiReviewGoldRepository.GoldSampleRecord(SAMPLE_ID, "training", RULE_ID, 2, null)));

    assertThatThrownBy(() -> service.updateGoldLabels(ownerAuth(), SAMPLE_ID, null))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("AI_REVIEW_GOLD_REQUIRED");
  }

  @Test
  void updateGoldLabelsNormalizesScoresAndPathsAndWritesLabelsHash() {
    when(goldRepository.lockSampleForUpdate(SAMPLE_ID)).thenReturn(Optional.of(goldSample()));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(version()));
    when(goldRepository.updateGoldLabels(eq(SAMPLE_ID), anyString())).thenReturn(1);

    AiReviewGoldLabelsResponse response = service.updateGoldLabels(
        ownerAuth(),
        SAMPLE_ID,
        new AiReviewGoldLabelsRequest(Map.of("accuracy", 90.0), List.of("title", "/title")));

    assertThat(response.sampleId()).isEqualTo("5");
    assertThat(response.expectedScores()).containsEntry("accuracy", 90.0);
    assertThat(response.expectedFieldPaths()).containsExactly("/title");
    assertThat(response.labelsHash()).isNotBlank();
    verify(goldRepository).updateGoldLabels(eq(SAMPLE_ID), anyString());
  }

  @Test
  void updateGoldLabelsRejectsUnknownDimension() {
    when(goldRepository.lockSampleForUpdate(SAMPLE_ID)).thenReturn(Optional.of(goldSample()));
    when(aiReviewRepository.findRuleVersion(RULE_ID, 2)).thenReturn(Optional.of(version()));

    assertThatThrownBy(() -> service.updateGoldLabels(
        ownerAuth(),
        SAMPLE_ID,
        new AiReviewGoldLabelsRequest(Map.of("unknown", 90.0), null)))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("INVALID_AI_REVIEW_GOLD_SCORES");
  }

  @Test
  void updateGoldLabelsRejectsUnknownFieldPath() {
    when(goldRepository.lockSampleForUpdate(SAMPLE_ID)).thenReturn(Optional.of(goldSample()));

    assertThatThrownBy(() -> service.updateGoldLabels(
        ownerAuth(),
        SAMPLE_ID,
        new AiReviewGoldLabelsRequest(null, List.of("missing"))))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("INVALID_AI_REVIEW_GOLD_FIELD_PATH");
  }

  @Test
  void updateGoldLabelsCanonicalizesFieldNamesWithSlashAndTilde() {
    when(goldRepository.lockSampleForUpdate(SAMPLE_ID)).thenReturn(Optional.of(specialCharGoldSample()));
    when(goldRepository.updateGoldLabels(eq(SAMPLE_ID), anyString())).thenReturn(1);

    AiReviewGoldLabelsResponse response = service.updateGoldLabels(
        ownerAuth(),
        SAMPLE_ID,
        new AiReviewGoldLabelsRequest(null, List.of("a/b", "a~b")));

    assertThat(response.expectedFieldPaths()).containsExactly("/a~0b", "/a~1b");
  }

  @Test
  void updateGoldLabelsCanonicalizesJsonPointers() {
    when(goldRepository.lockSampleForUpdate(SAMPLE_ID)).thenReturn(Optional.of(specialCharGoldSample()));
    when(goldRepository.updateGoldLabels(eq(SAMPLE_ID), anyString())).thenReturn(1);

    AiReviewGoldLabelsResponse response = service.updateGoldLabels(
        ownerAuth(),
        SAMPLE_ID,
        new AiReviewGoldLabelsRequest(null, List.of("/a~1b", "/a~0b")));

    assertThat(response.expectedFieldPaths()).containsExactly("/a~0b", "/a~1b");
  }

  @Test
  void updateGoldLabelsRejectsIllegalPointerEscape() {
    when(goldRepository.lockSampleForUpdate(SAMPLE_ID)).thenReturn(Optional.of(specialCharGoldSample()));

    assertThatThrownBy(() -> service.updateGoldLabels(
        ownerAuth(),
        SAMPLE_ID,
        new AiReviewGoldLabelsRequest(null, List.of("/a~2b"))))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("INVALID_AI_REVIEW_GOLD_FIELD_PATH");
  }

  @Test
  void updateGoldLabelsRejectsMultiTokenPointer() {
    when(goldRepository.lockSampleForUpdate(SAMPLE_ID)).thenReturn(Optional.of(specialCharGoldSample()));

    assertThatThrownBy(() -> service.updateGoldLabels(
        ownerAuth(),
        SAMPLE_ID,
        new AiReviewGoldLabelsRequest(null, List.of("/a/b"))))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("INVALID_AI_REVIEW_GOLD_FIELD_PATH");
  }

  @Test
  void updateGoldLabelsRejectsNullFieldPathElement() {
    when(goldRepository.lockSampleForUpdate(SAMPLE_ID)).thenReturn(Optional.of(goldSample()));
    List<String> paths = new ArrayList<>();
    paths.add(null);

    assertThatThrownBy(() -> service.updateGoldLabels(
        ownerAuth(),
        SAMPLE_ID,
        new AiReviewGoldLabelsRequest(null, paths)))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("INVALID_AI_REVIEW_GOLD_FIELD_PATH");
  }

  @Test
  void getGoldLabelsRejectsNonOwner() {
    assertThatThrownBy(() -> service.getGoldLabels(reviewerAuth(), SAMPLE_ID))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("FORBIDDEN");
  }

  @Test
  void getGoldLabelsRequiresGoldSample() {
    when(goldRepository.readSample(SAMPLE_ID)).thenReturn(Optional.of(
        new AiReviewGoldRepository.GoldLabelReadRecord(SAMPLE_ID, "training", null, null, null)));

    assertThatThrownBy(() -> service.getGoldLabels(ownerAuth(), SAMPLE_ID))
        .isInstanceOf(ApiException.class)
        .extracting("code")
        .isEqualTo("AI_REVIEW_GOLD_REQUIRED");
  }

  @Test
  void getGoldLabelsReturnsSavedLabels() {
    when(goldRepository.readSample(SAMPLE_ID)).thenReturn(Optional.of(goldReadSample(
        null,
        "{\"expectedScores\":{\"accuracy\":90.0},\"expectedFieldPaths\":[\"/title\"],\"labelsHash\":\"abc\"}")));

    AiReviewGoldLabelsResponse response = service.getGoldLabels(ownerAuth(), SAMPLE_ID);

    assertThat(response.sampleId()).isEqualTo("5");
    assertThat(response.expectedScores()).containsEntry("accuracy", 90.0);
    assertThat(response.expectedFieldPaths()).containsExactly("/title");
    assertThat(response.labelsHash()).isEqualTo("abc");
  }

  @Test
  void getGoldLabelsDoesNotRestoreExplicitNull() {
    when(goldRepository.readSample(SAMPLE_ID)).thenReturn(Optional.of(goldReadSample(
        "[\"title\"]",
        "{\"expectedScores\":null,\"expectedFieldPaths\":null,\"labelsHash\":\"abc\"}")));

    AiReviewGoldLabelsResponse response = service.getGoldLabels(ownerAuth(), SAMPLE_ID);

    assertThat(response.expectedScores()).isNull();
    assertThat(response.expectedFieldPaths()).isNull();
    assertThat(response.labelsHash()).isEqualTo("abc");
  }

  @Test
  void getGoldLabelsPreservesExplicitEmptyFieldPaths() {
    when(goldRepository.readSample(SAMPLE_ID)).thenReturn(Optional.of(goldReadSample(
        "[\"title\"]",
        "{\"expectedScores\":null,\"expectedFieldPaths\":[],\"labelsHash\":\"abc\"}")));

    AiReviewGoldLabelsResponse response = service.getGoldLabels(ownerAuth(), SAMPLE_ID);

    assertThat(response.expectedScores()).isNull();
    assertThat(response.expectedFieldPaths()).isNotNull().isEmpty();
    assertThat(response.labelsHash()).isEqualTo("abc");
  }

  @Test
  void getGoldLabelsDerivesFieldPathsFromChangedFields() {
    when(goldRepository.readSample(SAMPLE_ID)).thenReturn(Optional.of(goldReadSample(
        "[\"a/b\",\"a~b\"]",
        null)));

    AiReviewGoldLabelsResponse response = service.getGoldLabels(ownerAuth(), SAMPLE_ID);

    assertThat(response.expectedScores()).isNull();
    assertThat(response.expectedFieldPaths()).containsExactly("/a~0b", "/a~1b");
    assertThat(response.labelsHash()).isNull();
  }

  @Test
  void getGoldLabelsPreservesEmptyChangedFields() {
    when(goldRepository.readSample(SAMPLE_ID)).thenReturn(Optional.of(goldReadSample("[]", null)));

    AiReviewGoldLabelsResponse response = service.getGoldLabels(ownerAuth(), SAMPLE_ID);

    assertThat(response.expectedFieldPaths()).isNotNull().isEmpty();
  }

  @Test
  void getGoldLabelsReturnsNullForUnknownChangedFields() {
    when(goldRepository.readSample(SAMPLE_ID)).thenReturn(Optional.of(goldReadSample("garbage", null)));

    AiReviewGoldLabelsResponse response = service.getGoldLabels(ownerAuth(), SAMPLE_ID);

    assertThat(response.expectedFieldPaths()).isNull();
  }

  private static AiReviewGoldRepository.GoldSampleRecord goldSample() {
    return new AiReviewGoldRepository.GoldSampleRecord(
        SAMPLE_ID,
        "gold",
        RULE_ID,
        2,
        "{\"input\":{\"schemaSnapshot\":{\"fields\":[{\"fieldName\":\"title\"}]}}}");
  }

  private static AiReviewGoldRepository.GoldSampleRecord specialCharGoldSample() {
    return new AiReviewGoldRepository.GoldSampleRecord(
        SAMPLE_ID,
        "gold",
        RULE_ID,
        2,
        "{\"input\":{\"schemaSnapshot\":{\"fields\":[{\"fieldName\":\"a/b\"},{\"fieldName\":\"a~b\"}]}}}");
  }

  private static AiReviewGoldRepository.GoldLabelReadRecord goldReadSample(
      String fieldChangesJson, String goldLabelsJson) {
    return new AiReviewGoldRepository.GoldLabelReadRecord(
        SAMPLE_ID,
        "gold",
        "{\"input\":{\"schemaSnapshot\":{\"fields\":["
            + "{\"fieldName\":\"title\"},{\"fieldName\":\"a/b\"},{\"fieldName\":\"a~b\"}]}}}",
        fieldChangesJson,
        goldLabelsJson);
  }

  private static AiReviewRepository.AiReviewRuleVersionRecord version() {
    return new AiReviewRepository.AiReviewRuleVersionRecord(
        RULE_ID,
        2,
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

  private static UsernamePasswordAuthenticationToken ownerAuth() {
    AuthenticatedUser owner = new AuthenticatedUser(
        1L, "owner", "Owner", List.of("owner"), List.of());
    return new UsernamePasswordAuthenticationToken(owner, null, List.of());
  }

  private static UsernamePasswordAuthenticationToken reviewerAuth() {
    AuthenticatedUser reviewer = new AuthenticatedUser(
        2L, "reviewer", "Reviewer", List.of("reviewer"), List.of());
    return new UsernamePasswordAuthenticationToken(reviewer, null, List.of());
  }
}
