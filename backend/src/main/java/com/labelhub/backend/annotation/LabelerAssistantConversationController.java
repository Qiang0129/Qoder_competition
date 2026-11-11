package com.labelhub.backend.annotation;

import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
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

  public LabelerAssistantConversationController(
      LabelerAssistantConversationService conversationService) {
    this.conversationService = conversationService;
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
}
