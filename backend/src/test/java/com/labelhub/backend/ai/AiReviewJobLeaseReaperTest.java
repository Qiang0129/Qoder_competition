package com.labelhub.backend.ai;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.labelhub.backend.workflow.StateMachineService;
import com.labelhub.backend.workflow.WorkflowEntityType;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewJobLeaseReaperTest {

  private static final long JOB_ID = 11L;
  private static final long ANNOTATION_ID = 22L;

  @Mock
  private AiReviewRepository repository;

  @Mock
  private StateMachineService stateMachineService;

  @Mock
  private TransactionTemplate transactionTemplate;

  @Mock
  private TransactionStatus transactionStatus;

  private AiReviewProperties properties;
  private AiReviewJobLeaseReaper reaper;

  @BeforeEach
  void setUp() {
    properties = new AiReviewProperties();
    reaper = new AiReviewJobLeaseReaper(repository, properties, stateMachineService, transactionTemplate);
    // 逐条独立事务：这里直接执行回调，等价于事务提交成功的路径。
    doAnswer(invocation -> {
      Consumer<TransactionStatus> callback = invocation.getArgument(0);
      callback.accept(transactionStatus);
      return null;
    }).when(transactionTemplate).executeWithoutResult(any());
  }

  @Test
  void requeuesExpiredJobWithoutConsumingRetryBudget() {
    stubExpired(job(2, 0));

    reaper.reclaimExpiredJobs();

    verify(repository).reclaim(JOB_ID);
    verify(repository, never()).markFailed(anyLong(), anyString());
    verify(repository, never()).updateAnnotationStatusIfCurrent(anyLong(), anyString(), anyString());
    verify(stateMachineService).audit(
        eq(WorkflowEntityType.AI_REVIEW_JOB), eq(JOB_ID), isNull(), eq("system_agent"),
        eq("ai_review.reclaim"), eq("running"), eq("pending"), anyString(), any(), any(), isNull());
  }

  @Test
  void skipsJobThatWasRenewedOrHandledByAnotherInstance() {
    when(repository.findExpiredLeaseJobs(anyInt())).thenReturn(List.of(job(0, 0)));
    when(repository.lockExpiredLeaseJob(JOB_ID)).thenReturn(Optional.empty());

    reaper.reclaimExpiredJobs();

    verify(repository, never()).reclaim(anyLong());
    verify(repository, never()).markFailed(anyLong(), anyString());
    verifyNoInteractions(stateMachineService);
  }

  @Test
  void failsJobAndFallsBackToHumanWhenReclaimLimitReached() {
    stubExpired(job(2, 3));
    when(repository.updateAnnotationStatusIfCurrent(ANNOTATION_ID, "ai_reviewing", "reviewing"))
        .thenReturn(1);

    reaper.reclaimExpiredJobs();

    verify(repository, never()).reclaim(anyLong());
    verify(repository).markFailed(JOB_ID, "AGENT_LEASE_EXPIRED: reclaim limit reached");
    verify(repository).updateAnnotationStatusIfCurrent(ANNOTATION_ID, "ai_reviewing", "reviewing");
    verify(stateMachineService).audit(
        eq(WorkflowEntityType.ANNOTATION), eq(ANNOTATION_ID), isNull(), eq("system_agent"),
        eq("ai_review.fallback_to_human"), eq("ai_reviewing"), eq("reviewing"),
        anyString(), any(), any(), isNull());
  }

  @Test
  void skipsAnnotationAuditWhenAnnotationIsNoLongerAiReviewing() {
    stubExpired(job(2, 3));
    when(repository.updateAnnotationStatusIfCurrent(ANNOTATION_ID, "ai_reviewing", "reviewing"))
        .thenReturn(0);

    reaper.reclaimExpiredJobs();

    verify(repository).markFailed(JOB_ID, "AGENT_LEASE_EXPIRED: reclaim limit reached");
    verify(stateMachineService, never()).audit(
        eq(WorkflowEntityType.ANNOTATION), anyLong(), any(), any(), any(), any(), any(),
        any(), any(), any(), any());
  }

  @Test
  void doesNothingWhenReaperIsDisabled() {
    properties.setReaperEnabled(false);

    reaper.reclaimExpiredJobs();

    verifyNoInteractions(repository, stateMachineService);
  }

  @Test
  void keepsProcessingBatchWhenOneJobFails() {
    long secondJobId = 12L;
    when(repository.findExpiredLeaseJobs(anyInt())).thenReturn(List.of(job(0, 0), job(0, 0, secondJobId)));
    when(repository.lockExpiredLeaseJob(JOB_ID)).thenThrow(new IllegalStateException("db gone"));
    when(repository.lockExpiredLeaseJob(secondJobId))
        .thenReturn(Optional.of(job(0, 0, secondJobId)));

    reaper.reclaimExpiredJobs();

    verify(repository).reclaim(secondJobId);
  }

  @Test
  void scansWithConfiguredBatchSize() {
    properties.setReaperBatchSize(7);
    when(repository.findExpiredLeaseJobs(7)).thenReturn(List.of());

    reaper.reclaimExpiredJobs();

    verify(repository).findExpiredLeaseJobs(7);
  }

  private void stubExpired(AiReviewRepository.AiReviewJobRecord job) {
    when(repository.findExpiredLeaseJobs(anyInt())).thenReturn(List.of(job));
    when(repository.lockExpiredLeaseJob(JOB_ID)).thenReturn(Optional.of(job));
  }

  private static AiReviewRepository.AiReviewJobRecord job(int retryCount, int reclaimCount) {
    return job(retryCount, reclaimCount, JOB_ID);
  }

  private static AiReviewRepository.AiReviewJobRecord job(int retryCount, int reclaimCount, long jobId) {
    LocalDateTime now = LocalDateTime.of(2026, 11, 11, 10, 0);
    return new AiReviewRepository.AiReviewJobRecord(
        jobId, ANNOTATION_ID, 1, 33L, "标注质量校验", 1, 5, 7L, "默认质量预审规则",
        "{\"maxRetry\":2,\"retryBackoffSec\":30}",
        "running", "run-token", retryCount, reclaimCount, null, null,
        now, now, null, now.minusMinutes(5), now, now, null, null, null, null, null);
  }
}