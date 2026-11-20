package com.labelhub.backend.ai;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ai-review/model-routing")
public class AiReviewModelRoutingController {

  private final AiReviewModelRoutingService service;

  public AiReviewModelRoutingController(AiReviewModelRoutingService service) {
    this.service = service;
  }

  @GetMapping
  public AiReviewModelRoutingResponse getRouting(Authentication authentication) {
    return service.getRouting(authentication);
  }

  @PutMapping
  public AiReviewModelRoutingResponse updateRouting(
      Authentication authentication,
      @RequestBody AiReviewModelRoutingRequest request) {
    return service.updateRouting(authentication, request);
  }

  @GetMapping("/runtime")
  public AiReviewModelRoutingRuntimeResponse getRuntimeConfig(Authentication authentication) {
    return service.getRuntimeConfig(authentication);
  }
}
