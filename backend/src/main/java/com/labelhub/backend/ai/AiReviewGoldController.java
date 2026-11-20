package com.labelhub.backend.ai;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** gold 标签入口；与不可变监督正文隔离。 */
@RestController
@RequestMapping("/api/ai-review/feedback-samples")
public class AiReviewGoldController {

  private final AiReviewGoldService goldService;

  public AiReviewGoldController(AiReviewGoldService goldService) {
    this.goldService = goldService;
  }

  @PostMapping("/{id}/gold-labels")
  public AiReviewGoldLabelsResponse updateGoldLabels(
      Authentication authentication,
      @PathVariable long id,
      @RequestBody(required = false) AiReviewGoldLabelsRequest request) {
    return goldService.updateGoldLabels(authentication, id, request);
  }

  @GetMapping("/{id}/gold-labels")
  public AiReviewGoldLabelsResponse getGoldLabels(
      Authentication authentication,
      @PathVariable long id) {
    return goldService.getGoldLabels(authentication, id);
  }
}
