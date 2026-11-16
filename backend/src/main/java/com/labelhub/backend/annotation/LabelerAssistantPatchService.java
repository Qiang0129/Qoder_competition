package com.labelhub.backend.annotation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.workflow.AuditLogRepository;
import com.labelhub.backend.workflow.WorkflowEntityType;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

/**
 * 字段建议的决策审计。
 *
 * agent 只产出建议、没有写权限；标注员点「应用到草稿」或「忽略」时先写审计再放行，
 * 与 gode harness 的「先写盘、后执行」一致：界面上的建议与最终选择都可追溯。
 */
@Service
public class LabelerAssistantPatchService {

  private static final String DECISION_APPLY = "apply";
  private static final String DECISION_REJECT = "reject";

  private static final int MAX_ID_LENGTH = 128;
  private static final int MAX_FIELD_PATHS = 8;
  private static final int MAX_FIELD_PATH_LENGTH = 160;

  private final AnnotationRepository annotationRepository;
  private final AuditLogRepository auditLogRepository;
  private final LabelerAssistantConversationService conversationService;
  private final ObjectMapper objectMapper;

  public LabelerAssistantPatchService(
      AnnotationRepository annotationRepository,
      AuditLogRepository auditLogRepository,
      LabelerAssistantConversationService conversationService,
      ObjectMapper objectMapper) {
    this.annotationRepository = annotationRepository;
    this.auditLogRepository = auditLogRepository;
    this.conversationService = conversationService;
    this.objectMapper = objectMapper;
  }

  /** 记录标注员的决策；返回前审计已落盘，前端随后才可合入草稿。 */
  public void recordDecision(
      Authentication authentication,
      AssistantPatchDecisionRequest request) {
    AuthenticatedUser labeler = requireLabeler(authentication);

    if (request == null) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST, "INVALID_PATCH_DECISION", "patch decision is required");
    }

    String decision = normalizeDecision(request.decision());
    // 会话归属与作业归属都要校验：建议绑定在某一次提问上，不能跨标注员使用。
    String sessionKey = conversationService.requireOwnedSession(
        authentication, request.sessionKey());
    annotationRepository.findAssignmentForLabeler(request.assignmentId(), labeler.id())
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND, "ASSIGNMENT_NOT_FOUND", "assignment not found"));

    String proposalId = requireText(request.proposalId(), "proposalId");
    List<String> fieldPaths = normalizeFieldPaths(request.fieldPaths());

    auditLogRepository.insert(
        WorkflowEntityType.ASSIGNMENT,
        request.assignmentId(),
        labeler.id(),
        "labeler",
        DECISION_APPLY.equals(decision)
            ? "labeler_assistant.patch_apply"
            : "labeler_assistant.patch_reject",
        null,
        null,
        summarize(decision, fieldPaths),
        null,
        null,
        snapshot(decision, sessionKey, proposalId, request.callId(), fieldPaths));
  }

  private String normalizeDecision(String decision) {
    String normalized = decision == null ? "" : decision.trim().toLowerCase(Locale.ROOT);

    if (!List.of(DECISION_APPLY, DECISION_REJECT).contains(normalized)) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_PATCH_DECISION",
          "decision must be apply or reject");
    }

    return normalized;
  }

  private String requireText(String value, String field) {
    String normalized = value == null ? "" : value.trim();

    if (normalized.isEmpty() || normalized.length() > MAX_ID_LENGTH) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_PATCH_DECISION",
          field + " is required and must be at most " + MAX_ID_LENGTH + " characters");
    }

    return normalized;
  }

  /** 字段名只用于审计，不参与写入；超量或超长时截断而不是拒绝整次决策。 */
  private List<String> normalizeFieldPaths(List<String> fieldPaths) {
    if (fieldPaths == null || fieldPaths.isEmpty()) {
      return List.of();
    }

    List<String> normalized = new ArrayList<>();

    for (String fieldPath : fieldPaths) {
      if (normalized.size() == MAX_FIELD_PATHS) {
        break;
      }
      String value = fieldPath == null ? "" : fieldPath.trim();
      if (value.isEmpty()) {
        continue;
      }
      normalized.add(value.length() <= MAX_FIELD_PATH_LENGTH
          ? value
          : value.substring(0, MAX_FIELD_PATH_LENGTH) + "…");
    }

    return List.copyOf(normalized);
  }

  private String summarize(String decision, List<String> fieldPaths) {
    if (fieldPaths.isEmpty()) {
      return "assistant field suggestions " + decision;
    }
    return "assistant field suggestions " + decision + ": " + fieldPaths.size() + " field(s)";
  }

  private String snapshot(
      String decision,
      String sessionKey,
      String proposalId,
      String callId,
      List<String> fieldPaths) {
    ObjectNode root = objectMapper.createObjectNode();
    root.put("entityType", WorkflowEntityType.ASSIGNMENT.value());
    root.put("action", "labeler_assistant.patch_" + decision);
    root.put("operatorRole", "labeler");
    root.put("sessionKey", sessionKey);
    root.put("proposalId", proposalId);
    if (callId != null && !callId.isBlank()) {
      root.put("callId", callId.trim());
    }

    ArrayNode paths = root.putArray("fieldPaths");
    fieldPaths.forEach(paths::add);

    try {
      return objectMapper.writeValueAsString(root);
    } catch (JsonProcessingException exception) {
      throw new IllegalStateException("failed to serialize patch decision", exception);
    }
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
}
