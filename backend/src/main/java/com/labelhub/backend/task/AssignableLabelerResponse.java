package com.labelhub.backend.task;

public record AssignableLabelerResponse(
    String userId,
    String username,
    String displayName,
    Double monthlyAcceptedContribution,
    Double monthlyPendingContribution) {}
