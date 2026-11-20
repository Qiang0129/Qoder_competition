package com.labelhub.backend.annotation;

import com.fasterxml.jackson.databind.JsonNode;
import com.labelhub.backend.annotation.AnnotationRepository.AssignmentItemRecord;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.util.List;

/**
 * 一次标注助手请求在 backend 侧准备完成的数据。
 *
 * 该快照是 agent_zfr 能看到的全部作业信息，模型无法自行扩大读取范围。
 * sessionKey 由 backend 校验归属后确定，跨作业复用同一条会话。
 */
public record LabelerAssistantContext(
    AuthenticatedUser labeler,
    AssignmentItemRecord assignment,
    String question,
    List<AssistantMessageRequest> history,
    String sessionKey,
    boolean editable,
    JsonNode rawPayload,
    JsonNode fields,
    JsonNode draftAnswer,
    JsonNode latestAnswer,
    JsonNode rework) {
  /** 兼容旧调用方；返工事实只能由快照服务补充。 */
  public LabelerAssistantContext(AuthenticatedUser labeler, AssignmentItemRecord assignment,
      String question, List<AssistantMessageRequest> history, String sessionKey, boolean editable,
      JsonNode rawPayload, JsonNode fields, JsonNode draftAnswer, JsonNode latestAnswer) {
    this(labeler, assignment, question, history, sessionKey, editable, rawPayload, fields,
        draftAnswer, latestAnswer, com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode());
  }
}
