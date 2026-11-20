package com.labelhub.backend.ai;

import com.labelhub.backend.task.PageResponse;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Owner 反馈样本库入口：分页筛选 / 只读详情 / 用途标记。 */
@RestController
@RequestMapping("/api/ai-review/feedback-samples")
public class AiReviewFeedbackController {

  private final AiReviewFeedbackService feedbackService;

  public AiReviewFeedbackController(AiReviewFeedbackService feedbackService) {
    this.feedbackService = feedbackService;
  }

  @GetMapping
  public PageResponse<AiReviewFeedbackSampleListResponse> listSamples(
      Authentication authentication,
      @RequestParam(required = false) String taskId,
      @RequestParam(required = false) String errorType,
      @RequestParam(required = false) String role,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer pageSize) {
    return feedbackService.listSamples(authentication, taskId, errorType, role, page, pageSize);
  }

  @GetMapping("/{id}")
  public AiReviewFeedbackSampleDetailResponse getSample(
      Authentication authentication,
      @PathVariable long id) {
    return feedbackService.getSample(authentication, id);
  }

  @PostMapping("/{id}/role")
  public AiReviewFeedbackSampleDetailResponse updateRole(
      Authentication authentication,
      @PathVariable long id,
      @RequestBody(required = false) AiReviewFeedbackRoleRequest request) {
    return feedbackService.updateRole(authentication, id, request);
  }
}
