package com.labelhub.backend.ai;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 发布门禁入口：Owner 将一次已通过的 gold 评测候选移动为生产指针。 */
@RestController
@RequestMapping("/api/ai-review")
public class AiReviewReleaseController {

  private final AiReviewReleaseService releaseService;

  public AiReviewReleaseController(AiReviewReleaseService releaseService) {
    this.releaseService = releaseService;
  }

  @PostMapping("/rules/{ruleId}/publish")
  public AiReviewReleaseResponse publish(
      Authentication authentication,
      @PathVariable long ruleId,
      @RequestBody(required = false) AiReviewReleaseRequest request) {
    return releaseService.publish(authentication, ruleId, request);
  }
}
