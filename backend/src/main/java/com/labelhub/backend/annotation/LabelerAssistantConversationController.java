package com.labelhub.backend.annotation;

import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 标注助手会话的读取与新建。
 *
 * 会话按标注员归属、跨作业共享：前端打开面板时拉取当前会话，
 * 切换作业不需要换会话；点「新对话」时才显式新建一条。
 */
@RestController
@RequestMapping("/api/labeler/assistant")
public class LabelerAssistantConversationController {

  private final LabelerAssistantConversationService conversationService;
  private final LabelerAssistantAgentService agentService;

  public LabelerAssistantConversationController(
      LabelerAssistantConversationService conversationService,
      LabelerAssistantAgentService agentService) {
    this.conversationService = conversationService;
    this.agentService = agentService;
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

  /** 最近的会话列表，用于在多个对话之间切换。 */
  @GetMapping("/conversations")
  public List<AssistantConversationSummary> listConversations(
      Authentication authentication) {
    return conversationService.list(authentication);
  }

  /**
   * 可用的标注规范目录。
   *
   * 面板据此渲染「规范库」，标注员点一下就把 /规范名 插进输入框；
   * agent 不可用时返回空列表，不影响正常对话。
   */
  @GetMapping("/skills")
  public List<AssistantSkillSummary> listSkills() {
    return agentService.listSkills();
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
}
