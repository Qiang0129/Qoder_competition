package com.labelhub.backend.ai;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AiReviewCalibrationController {

  private final AiReviewCalibrationService calibrationService;

  public AiReviewCalibrationController(AiReviewCalibrationService calibrationService) {
    this.calibrationService = calibrationService;
  }

  @PostMapping("/api/ai-review/rules/{ruleId}/calibration")
  public AiReviewCalibrationResponse calibrate(
      Authentication authentication,
      @PathVariable long ruleId,
      @RequestBody(required = false) AiReviewCalibrationRequest request) {
    return calibrationService.calibrate(authentication, ruleId, request);
  }
}
