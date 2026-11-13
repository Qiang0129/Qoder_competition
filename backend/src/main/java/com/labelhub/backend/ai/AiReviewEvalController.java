package com.labelhub.backend.ai;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 离线 A/B 评估入口；与生产 job 队列完全隔离。 */
@RestController
@RequestMapping("/api/ai-review")
public class AiReviewEvalController {

  private final AiReviewEvalService evalService;

  public AiReviewEvalController(AiReviewEvalService evalService) {
    this.evalService = evalService;
  }

  @PostMapping("/rules/{ruleId}/evaluations")
  public AiReviewEvalRunResponse createEvaluation(
      Authentication authentication,
      @PathVariable long ruleId,
      @RequestBody(required = false) AiReviewEvalCreateRequest request) {
    return evalService.createEvaluation(authentication, ruleId, request);
  }

  @GetMapping("/rules/{ruleId}/evaluations/{runId}")
  public AiReviewEvalDetailResponse getEvaluation(
      Authentication authentication,
      @PathVariable long ruleId,
      @PathVariable long runId) {
    return evalService.getEvaluation(authentication, ruleId, runId);
  }
}
