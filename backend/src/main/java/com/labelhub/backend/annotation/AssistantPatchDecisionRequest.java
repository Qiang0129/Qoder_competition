package com.labelhub.backend.annotation;

import java.util.List;

/**
 * 标注员对一组字段建议的决策。
 *
 * apply / reject / undo / conflict 记录决策意图；返回成功后，前端仍须校验当前表单版本。
 * 实际草稿写入沿用原有保存接口，本审计不代表字段已经成功落库。
 */
public record AssistantPatchDecisionRequest(
    long assignmentId,
    String sessionKey,
    String proposalId,
    String callId,
    String decision,
    List<String> fieldPaths) {}
