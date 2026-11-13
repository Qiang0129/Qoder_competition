package com.labelhub.backend.ai;

public record AiReviewBatchEnqueueResponse(
    String taskId,
    int eligibleTotal,
    int created,
    int retried,
    int skipped,
    int failed,
    int remaining) {}
