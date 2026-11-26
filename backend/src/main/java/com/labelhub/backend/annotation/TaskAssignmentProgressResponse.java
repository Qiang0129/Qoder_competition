package com.labelhub.backend.annotation;

/** 当前标注员已领取作业的正式提交进度；不同的修改草稿仍视为待提交。 */
public record TaskAssignmentProgressResponse(
    String taskId,
    int total,
    int submittedCount,
    int pendingCount,
    String firstPendingAssignmentId) {}
