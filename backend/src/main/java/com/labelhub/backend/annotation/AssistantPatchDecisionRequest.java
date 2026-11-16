package com.labelhub.backend.annotation;

import java.util.List;

/**
 * 标注员对一组字段建议的决策。
 *
 * 应用（apply）与拒绝（reject）都要落审计：先写盘，再让前端把建议合入草稿，
 * 保证「界面上出现过什么建议、标注员选了什么」都能追溯。
 */
public record AssistantPatchDecisionRequest(
    long assignmentId,
    String sessionKey,
    String proposalId,
    String callId,
    String decision,
    List<String> fieldPaths) {}
