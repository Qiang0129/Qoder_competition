package com.labelhub.backend.ai;

import java.util.List;

public record AiReviewEvalDetailResponse(
    AiReviewEvalRunResponse run,
    List<AiReviewEvalItemResponse> items) {}
