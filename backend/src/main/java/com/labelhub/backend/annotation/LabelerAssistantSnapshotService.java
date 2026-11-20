package com.labelhub.backend.annotation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.annotation.AnnotationRepository.AssignmentItemRecord;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.task.TaskDeadlineSettlementService;
import com.labelhub.backend.workflow.AuditLogRepository;
import com.labelhub.backend.workflow.WorkflowEntityType;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

/**
 * 为 AI 标注助手的 ReAct 链路准备作业快照并写入审计。
 *
 * 校验规则与旧实现 LabelerAssistantService 保持一致：
 * 作业归属、任务状态、助手开关、可编辑状态、问题长度与历史长度。
 * 旧实现保持不变，本类只服务于新的代理链路。
 */
@Service
public class LabelerAssistantSnapshotService {

  private static final int MAX_QUESTION_LENGTH = 500;
  private static final int MAX_HISTORY_ITEMS = 8;
  private static final int MAX_HISTORY_CONTENT_LENGTH = 1000;
  private static final int MAX_PREVIEW_LENGTH = 240;

  private final AnnotationRepository annotationRepository;
  private final AuditLogRepository auditLogRepository;
  private final TaskDeadlineSettlementService deadlineSettlementService;
  private final LabelerAssistantConversationService conversationService;
  private final ObjectMapper objectMapper;
  private final AnnotationService annotationService;

  public LabelerAssistantSnapshotService(
      AnnotationRepository annotationRepository,
      AuditLogRepository auditLogRepository,
      TaskDeadlineSettlementService deadlineSettlementService,
      LabelerAssistantConversationService conversationService,
      ObjectMapper objectMapper,
      AnnotationService annotationService) {
    this.annotationRepository = annotationRepository;
    this.auditLogRepository = auditLogRepository;
    this.deadlineSettlementService = deadlineSettlementService;
    this.conversationService = conversationService;
    this.objectMapper = objectMapper;
    this.annotationService = annotationService;
  }

  /**
   * 完成权限校验并组装转发给 agent_zfr 的作业快照。
   *
   * 校验失败直接抛 ApiException，与旧实现的错误码保持一致。
   */
  public LabelerAssistantContext prepare(
      Authentication authentication,
      long assignmentId,
      AssistantAskRequest request) {
    AuthenticatedUser labeler = requireLabeler(authentication);
    deadlineSettlementService.settleExpiredTasks();
    AssignmentItemRecord assignment = annotationRepository
        .findAssignmentForLabeler(assignmentId, labeler.id())
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "ASSIGNMENT_NOT_FOUND",
            "assignment not found"));
    ensureAssistantAllowed(assignment);

    String question = normalizeQuestion(request == null ? null : request.question());
    List<AssistantMessageRequest> history =
        normalizeHistory(request == null ? null : request.history());

    // 会话只按标注员归属：同一个标注员在不同作业上的提问共用一条会话，
    // 前端切换作业后继续使用同一个 sessionKey。
    String sessionKey = conversationService.resolveSessionKey(
        labeler.id(), request == null ? null : request.sessionKey());

    return new LabelerAssistantContext(
        labeler,
        assignment,
        question,
        history,
        sessionKey,
        isEditableAssignment(assignment),
        buildRawPayload(assignment),
        loadFields(assignment),
        loadDraftAnswer(assignment),
        loadLatestAnswer(assignment),
        loadRework(assignment));
  }

  /** 未保存草稿必须属于页面加载的模板版本，防止旧表单套用新字段。 */
  public void requireCurrentSchema(LabelerAssistantContext context, String expectedDigest) {
    annotationService.requireAssistantSchemaDigest(context.assignment(), expectedDigest);
  }

  /** 记录一次标注助手调用；失败不影响已经开始的 SSE 响应。 */
  public void safeAudit(
      LabelerAssistantContext context,
      String modelName,
      String answer,
      String status,
      String error) {
    try {
      audit(context, modelName, answer, status, error);
    } catch (RuntimeException exception) {
      // 审计失败不能影响 SSE 响应，否则会触发 response committed 错误页。
    }
  }

  private void audit(
      LabelerAssistantContext context,
      String modelName,
      String answer,
      String status,
      String error) {
    AssignmentItemRecord assignment = context.assignment();
    ObjectNode snapshot = objectMapper.createObjectNode();
    snapshot.put("taskId", assignment.taskId());
    snapshot.put("itemId", assignment.itemId());
    snapshot.put("questionPreview", truncate(context.question(), MAX_PREVIEW_LENGTH));
    if (answer != null) {
      snapshot.put("answerPreview", truncate(answer, MAX_PREVIEW_LENGTH));
    }
    snapshot.put("modelName", blankToDefault(modelName, ""));
    snapshot.put("status", status);
    if (error != null && !error.isBlank()) {
      snapshot.put("errorPreview", truncate(error, MAX_PREVIEW_LENGTH));
    }
    auditLogRepository.insert(
        WorkflowEntityType.ASSIGNMENT,
        assignment.assignmentId(),
        context.labeler().id(),
        "labeler",
        "labeler_assistant.ask",
        null,
        null,
        "llm assistant " + status,
        null,
        null,
        writeAuditSnapshot(assignment.assignmentId(), snapshot));
  }

  private void ensureAssistantAllowed(AssignmentItemRecord assignment) {
    if (assignment.taskDeletedAt() != null) {
      throw new ApiException(HttpStatus.CONFLICT, "TASK_DELETED", "task has been deleted");
    }
    if ("voided".equals(normalize(assignment.assignmentStatus()))) {
      throw new ApiException(HttpStatus.CONFLICT, "ASSIGNMENT_VOIDED", "assignment has been voided");
    }
    if (!readMetadataLlmAssistEnabled(assignment.rewardRuleJson())) {
      throw new ApiException(
          HttpStatus.FORBIDDEN,
          "LLM_ASSIST_DISABLED",
          "llm assistant is disabled for this task");
    }
    if (!isEditableAssignment(assignment)) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "ASSIGNMENT_NOT_EDITABLE",
          "assignment is not editable");
    }
  }

  private boolean isEditableAssignment(AssignmentItemRecord assignment) {
    String status = normalize(assignment.assignmentStatus());
    if ("returned".equals(status)) {
      return "published".equals(normalize(assignment.taskStatus()))
          && !isDeadlineExpired(assignment.taskDeadline())
          && assignment.resubmitDeadline() != null
          && assignment.resubmitDeadline().isAfter(LocalDateTime.now());
    }
    return List.of("claimed", "submitted").contains(status)
        && "published".equals(normalize(assignment.taskStatus()))
        && !isDeadlineExpired(assignment.taskDeadline());
  }

  private boolean isDeadlineExpired(LocalDateTime deadline) {
    return deadline != null && deadline.isBefore(LocalDateTime.now());
  }

  private String normalizeQuestion(String value) {
    String question = value == null ? "" : value.trim();
    if (question.isBlank() || question.length() > MAX_QUESTION_LENGTH) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_ASSISTANT_QUESTION",
          "assistant question must be 1-500 characters");
    }
    return question;
  }

  private List<AssistantMessageRequest> normalizeHistory(List<AssistantMessageRequest> history) {
    if (history == null || history.isEmpty()) {
      return List.of();
    }
    int from = Math.max(0, history.size() - MAX_HISTORY_ITEMS);
    List<AssistantMessageRequest> normalized = new ArrayList<>();
    for (AssistantMessageRequest item : history.subList(from, history.size())) {
      if (item == null) {
        continue;
      }
      String role = normalizeRole(item.role());
      String content = truncate(trimToNull(item.content()), MAX_HISTORY_CONTENT_LENGTH);
      if (role != null && content != null) {
        normalized.add(new AssistantMessageRequest(role, content));
      }
    }
    return normalized;
  }

  /** 原题数据：媒体地址只保留占位符，避免把可访问地址带进模型上下文。 */
  private JsonNode buildRawPayload(AssignmentItemRecord assignment) {
    JsonNode raw = readJson(assignment.rawPayloadJson());
    ObjectNode node = raw.isObject()
        ? ((ObjectNode) raw).deepCopy()
        : objectMapper.createObjectNode();
    if (!node.has("media_type")) {
      node.put("media_type", blankToDefault(assignment.mediaType(), "text"));
    }
    if (assignment.contentMarkdown() != null && !assignment.contentMarkdown().isBlank()) {
      node.put("content_markdown", assignment.contentMarkdown());
    }
    if (assignment.mediaUrl() != null && !assignment.mediaUrl().isBlank()) {
      node.put("media_url", "[masked media url]");
    }
    return LabelerRawPayloadSanitizer.sanitize(node);
  }

  /** 读取当前作业绑定的表单字段定义；缺失时返回空数组。 */
  private JsonNode loadFields(AssignmentItemRecord assignment) {
    Long schemaId = readMetadataSchemaVersionId(assignment.rewardRuleJson());
    if (schemaId == null) {
      schemaId = assignment.fallbackSchemaVersionId();
    }
    if (schemaId == null) {
      return objectMapper.createArrayNode();
    }
    return annotationRepository.findSchema(schemaId)
        .map(schema -> {
          JsonNode fields = readJson(schema.schemaJson()).path("fields");
          return fields.isArray() ? (JsonNode) fields : objectMapper.createArrayNode();
        })
        .orElseGet(objectMapper::createArrayNode);
  }

  private JsonNode loadDraftAnswer(AssignmentItemRecord assignment) {
    return annotationRepository.findDraft(assignment.assignmentId())
        .map(draft -> readJson(draft.answerJson()))
        .orElseGet(objectMapper::nullNode);
  }

  private JsonNode loadRework(AssignmentItemRecord assignment) {
    ObjectNode result = objectMapper.createObjectNode();
    if (!"returned".equals(normalize(assignment.assignmentStatus()))) return result;
    result.put("returned", true);
    if (assignment.resubmitDeadline() != null)
      result.put("resubmitDeadline", assignment.resubmitDeadline().toString());
    annotationRepository.findCurrentAssistantRework(assignment.assignmentId()).ifPresent(feedback -> {
      result.put("annotationId", Long.toString(feedback.annotationId()));
      result.put("revision", feedback.revision());
      result.put("reason", truncate(blankToDefault(feedback.reason(), "未填写具体打回意见"), 4000));
      result.set("previousAnswer", readJson(feedback.answerJson()));
    });
    return result;
  }

  private JsonNode loadLatestAnswer(AssignmentItemRecord assignment) {
    return annotationRepository.findLatestAnnotation(assignment.assignmentId())
        .map(annotation -> readJson(annotation.answerJson()))
        .orElseGet(objectMapper::nullNode);
  }

  private String writeAuditSnapshot(long assignmentId, JsonNode snapshot) {
    ObjectNode root = objectMapper.createObjectNode();
    root.put("entityType", WorkflowEntityType.ASSIGNMENT.value());
    root.put("entityId", assignmentId);
    root.put("action", "labeler_assistant.ask");
    root.put("operatorRole", "labeler");
    root.set("snapshot", snapshot);
    return writeJson(root);
  }

  private boolean readMetadataLlmAssistEnabled(String rewardRuleJson) {
    if (rewardRuleJson == null || rewardRuleJson.isBlank()) {
      return false;
    }
    JsonNode value = readJson(rewardRuleJson).path("llmAssistEnabled");
    return !value.isMissingNode() && !value.isNull() && value.asBoolean(false);
  }

  private Long readMetadataSchemaVersionId(String rewardRuleJson) {
    if (rewardRuleJson == null || rewardRuleJson.isBlank()) {
      return null;
    }
    JsonNode value = readJson(rewardRuleJson).path("schemaVersionId");
    if (value.isNumber()) {
      return value.longValue();
    }
    if (value.isTextual() && !value.asText().isBlank()) {
      try {
        return Long.parseLong(value.asText());
      } catch (NumberFormatException exception) {
        return null;
      }
    }
    return null;
  }

  private AuthenticatedUser requireLabeler(Authentication authentication) {
    if (authentication == null
        || !(authentication.getPrincipal() instanceof AuthenticatedUser principal)) {
      throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "missing or invalid token");
    }
    if (!principal.roles().contains("labeler")) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "labeler role is required");
    }
    return principal;
  }

  private String normalizeRole(String role) {
    String normalized = role == null ? "" : role.trim().toLowerCase(Locale.ROOT);
    return List.of("user", "assistant").contains(normalized) ? normalized : null;
  }

  private String normalize(String value) {
    return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
  }

  private JsonNode readJson(String json) {
    if (json == null || json.isBlank()) {
      return objectMapper.createObjectNode();
    }
    try {
      return objectMapper.readTree(json);
    } catch (JsonProcessingException exception) {
      return objectMapper.createObjectNode();
    }
  }

  private String writeJson(JsonNode node) {
    try {
      return objectMapper.writeValueAsString(node);
    } catch (JsonProcessingException exception) {
      throw new IllegalStateException("failed to serialize assistant json", exception);
    }
  }

  private String truncate(String value, int maxLength) {
    if (value == null) {
      return null;
    }
    return value.length() <= maxLength ? value : value.substring(0, maxLength) + "...";
  }

  private String trimToNull(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isBlank() ? null : trimmed;
  }

  private String blankToDefault(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value;
  }
}
