package com.labelhub.backend.annotation;

import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 标注助手会话的读取、新建与删除。
 *
 * 会话按标注员归属、跨作业共享：前端打开面板时拉取当前会话，
 * 切换作业不需要换会话；点「新对话」时才显式新建一条。
 */
@RestController
@RequestMapping("/api/labeler/assistant")
public class LabelerAssistantConversationController {

  private final LabelerAssistantConversationService conversationService;
  private final LabelerAssistantAgentService agentService;
  private final LabelerAssistantPatchService patchService;
  private final LabelerAssistantSkillService skillService;

  public LabelerAssistantConversationController(
      LabelerAssistantConversationService conversationService,
      LabelerAssistantAgentService agentService,
      LabelerAssistantPatchService patchService,
      LabelerAssistantSkillService skillService) {
    this.conversationService = conversationService;
    this.agentService = agentService;
    this.patchService = patchService;
    this.skillService = skillService;
  }

  /**
   * 读取会话：不带 sessionKey 时返回当前会话，带了则打开指定会话。
   * 会话键含冒号，因此用查询参数而不是路径变量传递。
   */
  @GetMapping("/conversation")
  public AssistantConversationResponse currentConversation(
      Authentication authentication,
      @RequestParam(name = "sessionKey", required = false) String sessionKey) {
    return sessionKey == null || sessionKey.isBlank()
        ? conversationService.current(authentication)
        : conversationService.open(authentication, sessionKey);
  }

  /** 新建会话；旧会话保留在库中，只是前端换成新的 sessionKey。 */
  @PostMapping("/conversation")
  public AssistantConversationResponse createConversation(Authentication authentication) {
    return conversationService.create(authentication);
  }

  @DeleteMapping("/conversation")
  public ResponseEntity<Void> deleteConversation(
      Authentication authentication,
      @RequestParam("sessionKey") String sessionKey) {
    conversationService.delete(authentication, sessionKey);
    return ResponseEntity.noContent().build();
  }

  /** 最近的会话列表，用于在多个对话之间切换。 */
  @GetMapping("/conversations")
  public List<AssistantConversationSummary> listConversations(
      Authentication authentication) {
    return conversationService.list(authentication);
  }

  /**
   * 规范库列表：团队规范 + 当前标注员的个人规范。
   *
   * 面板据此渲染「规范库」，标注员点「在对话中使用」就把 /规范名 插进输入框；
   * agent 不可用时返回空列表，不影响正常对话。source 区分团队规范和个人规范，
   * 前端据此决定是否展示删除入口。
   */
  @GetMapping("/skills")
  public List<AssistantSkillSummary> listSkills(Authentication authentication) {
    return skillService.list(authentication);
  }

  /** 规范详情：规范库中点开时加载全文。 */
  @GetMapping("/skills/{name}")
  public AssistantSkillDetail getSkill(
      Authentication authentication,
      @PathVariable("name") String name) {
    return skillService.get(authentication, name);
  }

  /**
   * 保存个人规范。
   *
   * 只有标注员在规范草稿卡片上确认后才会走到这里：agent 只产出草稿，
   * 写盘动作统一由 backend 校验归属后发起，并留下审计。
   */
  @PostMapping("/skills")
  public AssistantSkillSummary saveSkill(
      Authentication authentication,
      @RequestBody AssistantSkillSaveRequest request) {
    return skillService.save(authentication, request);
  }

  /**
   * 删除个人规范。
   *
   * assignmentId 与 sessionKey 只用于归属校验和审计：规范按标注员隔离，
   * 但删除动作总是发生在某次作业里，保留来源便于追溯。
   */
  @DeleteMapping("/skills/{name}")
  public ResponseEntity<Void> deleteSkill(
      Authentication authentication,
      @PathVariable("name") String name,
      @RequestParam("assignmentId") long assignmentId,
      @RequestParam(name = "sessionKey", required = false) String sessionKey) {
    skillService.delete(authentication, assignmentId, sessionKey, name);
    return ResponseEntity.noContent().build();
  }

  /**
   * 记录标注员对一组字段建议的决策。
   *
   * 应用与拒绝都会先写审计再返回：前端只在拿到 204 之后才把建议合入草稿，
   * 保证「看到过什么建议、选了什么」都能在工作台审计里查到。
   */
  @PostMapping("/patches/decision")
  public ResponseEntity<Void> decidePatches(
      Authentication authentication,
      @RequestBody AssistantPatchDecisionRequest request) {
    patchService.recordDecision(authentication, request);
    return ResponseEntity.noContent().build();
  }

  /**
   * 回答 AI 的主动提问。
   *
   * 提问在 SSE 流里推送，回答必须走独立请求：本轮回答还在生成中，
   * 不能在同一个连接上再发一次请求。这里先校验会话归属，再转发给 agent。
   */
  @PostMapping("/answer")
  public ResponseEntity<Void> answer(
      Authentication authentication,
      @RequestBody AssistantAnswerRequest request) {
    conversationService.requireOwnedSession(
        authentication, request == null ? null : request.sessionKey());
    agentService.forwardAnswer(request);
    return ResponseEntity.noContent().build();
  }

  /**
   * 运行中补充指令。
   *
   * 本轮回答还在生成，补充指令必须走独立请求；先校验会话归属，
   * 再由 agent 排队到下一个步骤边界。202 表示已排队，409 表示本轮已结束。
   */
  @PostMapping("/context")
  public ResponseEntity<Void> refreshContext(Authentication authentication,
      @RequestBody AssistantContextRefreshRequest request) {
    String session = conversationService.requireOwnedSession(authentication,
        request == null ? null : request.sessionKey());
    agentService.refreshContext(authentication, session, request);
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/steer")
  public ResponseEntity<Void> steer(
      Authentication authentication,
      @RequestBody AssistantSteerRequest request) {
    String sessionKey = conversationService.requireOwnedSession(
        authentication, request == null ? null : request.sessionKey());
    agentService.forwardSteer(sessionKey, request == null ? null : request.message());
    return ResponseEntity.accepted().build();
  }
}
