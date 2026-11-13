package com.labelhub.backend.ai;

import com.labelhub.backend.task.PageResponse;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ai-review")
public class AiReviewController {

  private final AiReviewService aiReviewService;

  public AiReviewController(AiReviewService aiReviewService) {
    this.aiReviewService = aiReviewService;
  }

  @GetMapping("/rules")
  public PageResponse<AiReviewRuleResponse> listRules(
      Authentication authentication,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String taskId,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer pageSize) {
    return aiReviewService.listRules(authentication, status, taskId, page, pageSize);
  }

  @PostMapping("/rules")
  public AiReviewRuleResponse createRule(
      Authentication authentication,
      @Valid @RequestBody AiReviewRuleRequest request) {
    return aiReviewService.createRule(authentication, request);
  }

  @GetMapping("/rules/{ruleId}")
  public AiReviewRuleResponse getRule(Authentication authentication, @PathVariable long ruleId) {
    return aiReviewService.getRule(authentication, ruleId);
  }

  @PutMapping("/rules/{ruleId}")
  public AiReviewRuleResponse updateRule(
      Authentication authentication,
      @PathVariable long ruleId,
      @Valid @RequestBody AiReviewRuleRequest request) {
    return aiReviewService.updateRule(authentication, ruleId, request);
  }

  @DeleteMapping("/rules/{ruleId}")
  public void deleteRule(Authentication authentication, @PathVariable long ruleId) {
    aiReviewService.deleteRule(authentication, ruleId);
  }

  @PostMapping("/rules/{ruleId}/toggle")
  public AiReviewRuleResponse toggleRule(
      Authentication authentication,
      @PathVariable long ruleId,
      @RequestBody(required = false) ToggleAiReviewRuleRequest request) {
    return aiReviewService.toggleRule(authentication, ruleId, request);
  }

  @GetMapping("/rules/{ruleId}/versions")
  public List<AiReviewRuleVersionSummaryResponse> listRuleVersions(
      Authentication authentication,
      @PathVariable long ruleId) {
    return aiReviewService.listRuleVersions(authentication, ruleId);
  }

  @GetMapping("/rules/{ruleId}/versions/{version}")
  public AiReviewRuleVersionDetailResponse getRuleVersion(
      Authentication authentication,
      @PathVariable long ruleId,
      @PathVariable int version) {
    return aiReviewService.getRuleVersion(authentication, ruleId, version);
  }

  @PostMapping("/rules/{ruleId}/rollback")
  public AiReviewRuleResponse rollbackRule(
      Authentication authentication,
      @PathVariable long ruleId,
      @RequestBody(required = false) AiReviewRuleRollbackRequest request) {
    return aiReviewService.rollbackRule(authentication, ruleId, request);
  }

  @PostMapping("/rules/preview")
  public AiReviewRulePreviewResponse previewRule(
      Authentication authentication,
      @Valid @RequestBody AiReviewRulePreviewRequest request) {
    return aiReviewService.previewRule(authentication, request);
  }

  @GetMapping("/jobs")
  public PageResponse<AiReviewJobResponse> listJobs(
      Authentication authentication,
      @RequestParam(required = false) String status,
      @RequestParam(required = false) String ruleId,
      @RequestParam(required = false) String taskId,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer pageSize) {
    return aiReviewService.listJobs(authentication, status, ruleId, taskId, page, pageSize);
  }

  @GetMapping("/dashboard/kpi")
  public AiDashboardKpiResponse getDashboardKpi(Authentication authentication) {
    return aiReviewService.getDashboardKpi(authentication);
  }

  @GetMapping("/dashboard/decisions")
  public List<AiDecisionDistributionResponse> getDashboardDecisionDistribution(Authentication authentication) {
    return aiReviewService.getDashboardDecisionDistribution(authentication);
  }

  @GetMapping("/dashboard/trend")
  public List<AiDailyTrendResponse> getDashboardTrend(
      Authentication authentication,
      @RequestParam(required = false) Integer days) {
    return aiReviewService.getDashboardTrend(authentication, days);
  }

  @GetMapping("/dashboard/tasks")
  public List<AiTaskVolumeResponse> getDashboardTaskVolumes(Authentication authentication) {
    return aiReviewService.getDashboardTaskVolumes(authentication);
  }

  @GetMapping("/dashboard/quality")
  public AiQualityOverviewResponse getDashboardQuality(
      Authentication authentication,
      @RequestParam(required = false) Integer days,
      @RequestParam(required = false) String taskId,
      @RequestParam(required = false) String ruleId) {
    return aiReviewService.getQualityOverview(authentication, days, taskId, ruleId);
  }

  @GetMapping("/dashboard/quality/groups")
  public List<AiQualityGroupResponse> getDashboardQualityGroups(
      Authentication authentication,
      @RequestParam(required = false) String groupBy,
      @RequestParam(required = false) Integer days,
      @RequestParam(required = false) String taskId) {
    return aiReviewService.getQualityGroups(authentication, groupBy, days, taskId);
  }

  @PostMapping("/jobs/claim-next")
  public AiReviewJobClaimResponse claimNext(
      Authentication authentication,
      @RequestBody(required = false) AiReviewJobClaimRequest request) {
    return aiReviewService.claimNext(authentication, request);
  }

  @PostMapping("/jobs/{jobId}/heartbeat")
  public AiReviewJobResponse heartbeat(
      Authentication authentication,
      @PathVariable long jobId,
      @RequestBody(required = false) AiReviewHeartbeatRequest request) {
    return aiReviewService.heartbeat(authentication, jobId, request);
  }

  @PostMapping("/jobs/{jobId}/complete")
  public AiReviewJobResponse complete(
      Authentication authentication,
      @PathVariable long jobId,
      @RequestBody(required = false) AiReviewCompleteRequest request) {
    return aiReviewService.complete(authentication, jobId, request);
  }

  @PostMapping("/jobs/{jobId}/fail")
  public AiReviewJobResponse fail(
      Authentication authentication,
      @PathVariable long jobId,
      @RequestBody(required = false) AiReviewFailRequest request) {
    return aiReviewService.fail(authentication, jobId, request);
  }

  @PostMapping("/jobs/{jobId}/cancel")
  public AiReviewJobResponse cancel(
      Authentication authentication,
      @PathVariable long jobId,
      @RequestBody(required = false) AiReviewCancelRequest request) {
    return aiReviewService.cancel(authentication, jobId, request);
  }

  @PostMapping("/jobs/{jobId}/retry")
  public AiReviewJobResponse retry(Authentication authentication, @PathVariable long jobId) {
    return aiReviewService.retry(authentication, jobId);
  }

  @PostMapping("/jobs/batch-delete")
  public AiReviewBatchDeleteResponse batchDeleteJobs(
      Authentication authentication,
      @RequestBody AiReviewBatchDeleteRequest request) {
    return aiReviewService.batchDeleteJobs(authentication, request);
  }

  @PostMapping("/jobs/batch-enqueue")
  public AiReviewBatchEnqueueResponse batchEnqueueJobs(
      Authentication authentication,
      @Valid @RequestBody AiReviewBatchEnqueueRequest request) {
    return aiReviewService.batchEnqueueForTask(authentication, request);
  }

  @GetMapping("/jobs/{jobId}/timeline")
  public List<AiReviewJobTimelineItem> getJobTimeline(
      Authentication authentication,
      @PathVariable long jobId) {
    return aiReviewService.getJobTimeline(authentication, jobId);
  }

  @GetMapping("/results/{annotationId}")
  public AiReviewResultResponse getResult(
      Authentication authentication,
      @PathVariable long annotationId) {
    return aiReviewService.getResult(authentication, annotationId);
  }
}
