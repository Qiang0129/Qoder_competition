package com.labelhub.backend.ai;

import jakarta.validation.constraints.NotBlank;

public record AiReviewBatchEnqueueRequest(
    @NotBlank(message = "taskId is required") String taskId) {}
