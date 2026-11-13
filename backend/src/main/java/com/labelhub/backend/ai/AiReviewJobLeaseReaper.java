package com.labelhub.backend.ai;

import com.labelhub.backend.workflow.StateMachineService;
import com.labelhub.backend.workflow.WorkflowEntityType;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 回收租约过期的 AI 预审任务。
 *
 * <p>agent 进程崩溃或网络长断时，任务会永远停在 running，标注卡在 ai_reviewing。
 * 回收器把这类任务放回队列；回收次数单独计数，不占用模型失败的重试预算。
 */
@Service
public class AiReviewJobLeaseReaper {

  private static final Logger log = LoggerFactory.getLogger(AiReviewJobLeaseReaper.class);
  private static final String LEASE_EXPIRED_SUMMARY = "AGENT_LEASE_EXPIRED: reclaim limit reached";

  private final AiReviewRepository aiReviewRepository;
  private final AiReviewProperties aiReviewProperties;
  private final StateMachineService stateMachineService;
  private final TransactionTemplate transactionTemplate;

  public AiReviewJobLeaseReaper(
      AiReviewRepository aiReviewRepository,
      AiReviewProperties aiReviewProperties,
      StateMachineService stateMachineService,
      TransactionTemplate transactionTemplate) {
    this.aiReviewRepository = aiReviewRepository;
    this.aiReviewProperties = aiReviewProperties;
    this.stateMachineService = stateMachineService;
    this.transactionTemplate = transactionTemplate;
  }

  @Scheduled(fixedDelay = 60_000L, initialDelay = 20_000L)
  public void reclaimExpiredJobsOnSchedule() {
    reclaimExpiredJobs();
  }

  public void reclaimExpiredJobs() {
    if (!aiReviewProperties.isReaperEnabled()) {
      return;
    }
    List<AiReviewRepository.AiReviewJobRecord> candidates =
        aiReviewRepository.findExpiredLeaseJobs(aiReviewProperties.getReaperBatchSize());
    for (AiReviewRepository.AiReviewJobRecord candidate : candidates) {
      try {
        transactionTemplate.executeWithoutResult(status -> reclaimInTransaction(candidate.id()));
      } catch (RuntimeException exception) {
        log.warn("ai review lease reclaim failed, jobId={}", candidate.id(), exception);
      }
    }
  }

  private void reclaimInTransaction(long jobId) {
    // 复核加锁：候选取出后可能已被心跳续租或被其他实例处理，此时直接跳过。
    AiReviewRepository.AiReviewJobRecord job =
        aiReviewRepository.lockExpiredLeaseJob(jobId).orElse(null);
    if (job == null) {
      return;
    }
    if (job.reclaimCount() < aiReviewProperties.getMaxReclaim()) {
      aiReviewRepository.reclaim(job.id());
      stateMachineService.audit(
          WorkflowEntityType.AI_REVIEW_JOB,
          job.id(),
          null,
          "system_agent",
          "ai_review.reclaim",
          job.status(),
          "pending",
          "ai review lease expired, job requeued",
          Map.of("jobId", job.id(), "status", job.status(), "reclaimCount", job.reclaimCount()),
          Map.of(
              "jobId", job.id(),
              "status", "pending",
              "reclaimCount", job.reclaimCount() + 1,
              "retryCount", job.retryCount()),
          null);
      log.info(
          "ai review job requeued after lease expiry, jobId={}, reclaimCount={}",
          job.id(),
          job.reclaimCount() + 1);
      return;
    }

    // 反复崩溃说明这个任务重跑也不会成功，落 fail 转人工，避免无限占用队列。
    aiReviewRepository.markFailed(job.id(), LEASE_EXPIRED_SUMMARY);
    int annotationUpdated = aiReviewRepository.updateAnnotationStatusIfCurrent(
        job.annotationId(), "ai_reviewing", "reviewing");
    stateMachineService.audit(
        WorkflowEntityType.AI_REVIEW_JOB,
        job.id(),
        null,
        "system_agent",
        "ai_review.fail",
        job.status(),
        "failed",
        LEASE_EXPIRED_SUMMARY,
        Map.of("jobId", job.id(), "status", job.status(), "reclaimCount", job.reclaimCount()),
        Map.of("jobId", job.id(), "status", "failed", "retryable", false),
        null);
    if (annotationUpdated > 0) {
      stateMachineService.audit(
          WorkflowEntityType.ANNOTATION,
          job.annotationId(),
          null,
          "system_agent",
          "ai_review.fallback_to_human",
          "ai_reviewing",
          "reviewing",
          "ai review lease expired repeatedly, fallback to human review",
          Map.of("annotationId", job.annotationId(), "status", "ai_reviewing"),
          Map.of("annotationId", job.annotationId(), "status", "reviewing", "aiFailed", true),
          null);
    }
    log.warn(
        "ai review job failed after reclaim limit, jobId={}, reclaimCount={}",
        job.id(),
        job.reclaimCount());
  }
}