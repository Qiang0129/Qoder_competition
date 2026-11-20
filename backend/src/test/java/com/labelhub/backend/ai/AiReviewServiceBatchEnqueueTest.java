package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.annotation.AnnotationRepository;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.workflow.StateMachineService;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewServiceBatchEnqueueTest {

  private static final long TASK_ID = 2041L;
  private static final long RULE_ID = 7L;
  private static final String DIMENSIONS =
      "[{\"key\":\"accuracy\",\"label\":\"准确性\",\"weight\":1.0,\"maxScore\":100}]";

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

  private AiReviewService service;

  @BeforeEach
  void setUp() {
    service = new AiReviewService(
        repository,
        qualityRepository,
        annotationRepository,
        previewClient,
        stateMachineService,
        new ObjectMapper(),
        new AiReviewProperties(),
        fewShotRetriever);
  }

  @Test
  void missingTaskReturns404() {
    when(repository.findBatchTaskContext(TASK_ID)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.batchEnqueueForTask(ownerAuth(), request()))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
          assertThat(exception.getCode()).isEqualTo("TASK_NOT_FOUND");
        });
    verifyNoInteractions(annotationRepository);
  }

  @Test
  void emptyCandidatesReturnsZerosWithoutRuleLookup() {
    when(repository.findBatchTaskContext(TASK_ID)).thenReturn(Optional.of(context(null)));
    when(repository.listBatchCandidates(TASK_ID, 100)).thenReturn(List.of());

    AiReviewBatchEnqueueResponse response = service.batchEnqueueForTask(ownerAuth(), request());

    assertThat(response.eligibleTotal()).isZero();
    assertThat(response.remaining()).isZero();
    verify(repository, never()).findDefaultEnabledRule(any());
    verify(repository, never()).findEnabledRule(anyLong());
    verifyNoInteractions(annotationRepository);
  }

  @Test
  void missingRuleReturns409WithoutWrites() {
    when(repository.findBatchTaskContext(TASK_ID)).thenReturn(Optional.of(context(null)));
    when(repository.listBatchCandidates(TASK_ID, 100))
        .thenReturn(List.of(candidate(1L, "reviewing", false, null, null, 1)));
    when(repository.findDefaultEnabledRule(TASK_ID)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.batchEnqueueForTask(ownerAuth(), request()))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_RULE_REQUIRED");
        });
    verifyNoInteractions(annotationRepository);
  }

  @Test
  void disabledBoundRuleReturns409WithoutFallback() {
    when(repository.findBatchTaskContext(TASK_ID)).thenReturn(Optional.of(context(RULE_ID)));
    when(repository.listBatchCandidates(TASK_ID, 100))
        .thenReturn(List.of(candidate(1L, "reviewing", false, null, null, 1)));
    when(repository.findEnabledRule(RULE_ID)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.batchEnqueueForTask(ownerAuth(), request()))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("AI_REVIEW_RULE_NOT_AVAILABLE"));
    verify(repository, never()).findDefaultEnabledRule(any());
    verifyNoInteractions(annotationRepository);
  }

  @Test
  void createsJobAndMovesReviewingAnnotationToAiReviewing() {
    stubRule();
    when(repository.listBatchCandidates(TASK_ID, 100))
        .thenReturn(List.of(candidate(1L, "reviewing", false, null, null, 1)));

    AiReviewBatchEnqueueResponse response = service.batchEnqueueForTask(ownerAuth(), request());

    verify(annotationRepository).createAiReviewJob(eq(1L), eq(11L), eq(RULE_ID), anyString());
    verify(repository).updateAnnotationStatusIfCurrent(1L, "reviewing", "ai_reviewing");
    assertThat(response.created()).isEqualTo(1);
    assertThat(response.remaining()).isZero();
  }

  @Test
  void createsJobWithoutChangingFinalAnnotationStatus() {
    stubRule();
    when(repository.listBatchCandidates(TASK_ID, 100))
        .thenReturn(List.of(candidate(1L, "accepted", true, null, null, 1)));

    service.batchEnqueueForTask(ownerAuth(), request());

    verify(annotationRepository).createAiReviewJob(eq(1L), eq(11L), eq(RULE_ID), anyString());
    verify(repository, never()).updateAnnotationStatusIfCurrent(anyLong(), anyString(), anyString());
  }

  @Test
  void retriesFailedJobWithoutChangingAnnotationStatus() {
    stubRule();
    when(repository.listBatchCandidates(TASK_ID, 100))
        .thenReturn(List.of(candidate(1L, "reviewing", false, 99L, "failed", 1)));
    when(repository.retryFailedJob(99L)).thenReturn(1);

    AiReviewBatchEnqueueResponse response = service.batchEnqueueForTask(ownerAuth(), request());

    verify(repository).retryFailedJob(99L);
    verify(annotationRepository, never()).createAiReviewJob(anyLong(), anyLong(), anyLong(), anyString());
    verify(repository, never()).updateAnnotationStatusIfCurrent(anyLong(), anyString(), anyString());
    assertThat(response.retried()).isEqualTo(1);
  }

  @Test
  void duplicateKeyCountsSkippedAndContinues() {
    stubRule();
    when(repository.listBatchCandidates(TASK_ID, 100)).thenReturn(List.of(
        candidate(1L, "reviewing", false, null, null, 2),
        candidate(2L, "reviewing", false, null, null, 2)));
    when(annotationRepository.createAiReviewJob(eq(1L), anyLong(), eq(RULE_ID), anyString()))
        .thenThrow(new DuplicateKeyException("duplicate"));

    AiReviewBatchEnqueueResponse response = service.batchEnqueueForTask(ownerAuth(), request());

    assertThat(response.skipped()).isEqualTo(1);
    assertThat(response.created()).isEqualTo(1);
    verify(annotationRepository).createAiReviewJob(eq(2L), anyLong(), eq(RULE_ID), anyString());
  }

  @Test
  void dataAccessFailureCountsFailedAndContinues() {
    stubRule();
    when(repository.listBatchCandidates(TASK_ID, 100)).thenReturn(List.of(
        candidate(1L, "reviewing", false, null, null, 2),
        candidate(2L, "reviewing", false, null, null, 2)));
    when(annotationRepository.createAiReviewJob(eq(1L), anyLong(), eq(RULE_ID), anyString()))
        .thenThrow(new DataAccessResourceFailureException("db down"));

    AiReviewBatchEnqueueResponse response = service.batchEnqueueForTask(ownerAuth(), request());

    assertThat(response.failed()).isEqualTo(1);
    assertThat(response.created()).isEqualTo(1);
  }

  @Test
  void capsAt100AndReportsRemaining() {
    stubRule();
    List<AiReviewRepository.BatchCandidateRecord> candidates = new ArrayList<>();
    for (long index = 1; index <= 100; index++) {
      candidates.add(candidate(index, "reviewing", false, null, null, 101));
    }
    when(repository.listBatchCandidates(TASK_ID, 100)).thenReturn(candidates);

    AiReviewBatchEnqueueResponse response = service.batchEnqueueForTask(ownerAuth(), request());

    verify(repository).listBatchCandidates(TASK_ID, 100);
    assertThat(response.eligibleTotal()).isEqualTo(101);
    assertThat(response.created()).isEqualTo(100);
    assertThat(response.remaining()).isEqualTo(1);
  }

  @Test
  void rejectsNonManagerRole() {
    assertThatThrownBy(() -> service.batchEnqueueForTask(labelerAuth(), request()))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
    verifyNoInteractions(repository, annotationRepository);
  }

  private void stubRule() {
    when(repository.findBatchTaskContext(TASK_ID)).thenReturn(Optional.of(context(RULE_ID)));
    when(repository.findEnabledRule(RULE_ID)).thenReturn(Optional.of(rule()));
  }

  private static AiReviewBatchEnqueueRequest request() {
    return new AiReviewBatchEnqueueRequest(Long.toString(TASK_ID));
  }

  private static AiReviewRepository.BatchTaskContextRecord context(Long ruleId) {
    return new AiReviewRepository.BatchTaskContextRecord(TASK_ID, "published", ruleId);
  }

  private static AiReviewRepository.AiReviewRuleRecord rule() {
    return new AiReviewRepository.AiReviewRuleRecord(
        RULE_ID,
        "默认规则",
        null,
        null,
        "请审核 {{answer}}",
        DIMENSIONS,
        80,
        70,
        2,
        30,
        "enabled",
        1,
        "owner",
        LocalDateTime.now(),
        LocalDateTime.now());
  }

  private static AiReviewRepository.BatchCandidateRecord candidate(
      long annotationId,
      String annotationStatus,
      boolean hasHumanReview,
      Long jobId,
      String jobStatus,
      long eligibleTotal) {
    return new AiReviewRepository.BatchCandidateRecord(
        annotationId,
        11L,
        annotationStatus,
        hasHumanReview,
        jobId,
        jobStatus,
        eligibleTotal);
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
