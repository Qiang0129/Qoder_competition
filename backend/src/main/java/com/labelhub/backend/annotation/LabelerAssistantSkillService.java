package com.labelhub.backend.annotation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.workflow.AuditLogRepository;
import com.labelhub.backend.workflow.WorkflowEntityType;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

/**
 * 标注员个人规范库。
 *
 * 规范文件在 agent 的磁盘上，backend 只负责三件事：确认身份、校验会话与作业归属、
 * 写审计。个人规范按标注员目录隔离，删除也只落在自己的目录里；
 * 团队规范对标注员只读，避免个人误改影响所有人。
 */
@Service
public class LabelerAssistantSkillService {

  private static final System.Logger LOG =
      System.getLogger(LabelerAssistantSkillService.class.getName());

  private final LabelerAssistantAgentService agentService;
  private final LabelerAssistantConversationService conversationService;
  private final AnnotationRepository annotationRepository;
  private final AuditLogRepository auditLogRepository;
  private final ObjectMapper objectMapper;

  public LabelerAssistantSkillService(
      LabelerAssistantAgentService agentService,
      LabelerAssistantConversationService conversationService,
      AnnotationRepository annotationRepository,
      AuditLogRepository auditLogRepository,
      ObjectMapper objectMapper) {
    this.agentService = agentService;
    this.conversationService = conversationService;
    this.annotationRepository = annotationRepository;
    this.auditLogRepository = auditLogRepository;
    this.objectMapper = objectMapper;
  }

  /** 团队规范 + 当前标注员的个人规范。 */
  public List<AssistantSkillSummary> list(Authentication authentication) {
    return agentService.listSkills(requireLabeler(authentication).id());
  }

  /** 规范详情；只能读取团队规范和自己的规范（agent 侧按目录隔离）。 */
  public AssistantSkillDetail get(Authentication authentication, String name) {
    return agentService.getSkill(requireLabeler(authentication).id(), name);
  }

  /**
   * 保存一条个人规范。
   *
   * 写盘发生在 agent；这里先校验会话与作业都属于当前标注员，再调用 agent，
   * 最后写审计。审计失败只记录日志，不回滚已经保存的文件：规范已经落盘的
   * 事实比一条审计记录更重要，缺失会在日志里留下痕迹。
   */
  public AssistantSkillSummary save(
      Authentication authentication,
      AssistantSkillSaveRequest request) {
    AuthenticatedUser labeler = requireLabeler(authentication);

    if (request == null) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST, "INVALID_SKILL", "skill save request is required");
    }

    String sessionKey = conversationService.requireOwnedSession(
        authentication, request.sessionKey());
    annotationRepository.findAssignmentForLabeler(request.assignmentId(), labeler.id())
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND, "ASSIGNMENT_NOT_FOUND", "assignment not found"));

    AssistantSkillSummary saved = agentService.saveSkill(labeler.id(), request);
    audit(
        labeler.id(),
        request.assignmentId(),
        "labeler_assistant.skill_save",
        saved.name(),
        sessionKey,
        saved.source());
    return saved;
  }

  /** 删除一条个人规范；团队规范会被 agent 以 409 拒绝。 */
  public void delete(
      Authentication authentication,
      long assignmentId,
      String sessionKey,
      String name) {
    AuthenticatedUser labeler = requireLabeler(authentication);
    String ownedSessionKey = conversationService.requireOwnedSession(authentication, sessionKey);
    annotationRepository.findAssignmentForLabeler(assignmentId, labeler.id())
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND, "ASSIGNMENT_NOT_FOUND", "assignment not found"));

    agentService.deleteSkill(labeler.id(), name);
    audit(
        labeler.id(),
        assignmentId,
        "labeler_assistant.skill_delete",
        name,
        ownedSessionKey,
        "mine");
  }

  private void audit(
      long labelerId,
      long assignmentId,
      String action,
      String skillName,
      String sessionKey,
      String source) {
    try {
      auditLogRepository.insert(
          WorkflowEntityType.ASSIGNMENT,
          assignmentId,
          labelerId,
          "labeler",
          action,
          null,
          null,
          "assistant skill " + (action.endsWith("delete") ? "deleted: " : "saved: ") + skillName,
          null,
          null,
          snapshot(action, skillName, sessionKey, source));
    } catch (DataAccessException failure) {
      // 规范已经写完；审计缺失属于可观测性问题，不应让用户以为保存失败。
      LOG.log(System.Logger.Level.WARNING,
          "assistant skill audit failed: " + failure.getMessage());
    }
  }

  private String snapshot(String action, String skillName, String sessionKey, String source) {
    ObjectNode root = objectMapper.createObjectNode();
    root.put("entityType", WorkflowEntityType.ASSIGNMENT.value());
    root.put("action", action);
    root.put("operatorRole", "labeler");
    root.put("skillName", skillName);
    root.put("skillSource", source);
    root.put("sessionKey", sessionKey);

    try {
      return objectMapper.writeValueAsString(root);
    } catch (Exception serialization) {
      return "{}";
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