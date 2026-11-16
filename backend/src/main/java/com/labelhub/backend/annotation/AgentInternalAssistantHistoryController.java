package com.labelhub.backend.annotation;

import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 供 agent_zfr 调用的历史检索内部接口。
 *
 * 这两个接口只读、只返回指定标注员自己的会话；调用者必须是 system_agent 角色，
 * 标注员身份由 agent 从 backend 下发的请求体里带入，模型无法自行填写。
 */
@RestController
@RequestMapping("/api/agent-internal/assistant/history")
public class AgentInternalAssistantHistoryController {

  private static final String AGENT_ROLE = "system_agent";

  private final AssistantHistoryService historyService;

  public AgentInternalAssistantHistoryController(AssistantHistoryService historyService) {
    this.historyService = historyService;
  }

  @PostMapping("/search")
  public AssistantHistorySearchResponse search(
      Authentication authentication,
      @RequestBody SearchRequest request) {
    requireAgent(authentication);

    if (request == null || request.labelerId() <= 0) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST, "INVALID_HISTORY_OWNER", "labelerId is required");
    }

    return historyService.search(
        request.labelerId(), request.excludeSessionKey(), request.query(), request.limit());
  }

  @GetMapping("/read")
  public AssistantHistoryEventResponse read(
      Authentication authentication,
      @RequestParam("labelerId") long labelerId,
      @RequestParam("sessionKey") String sessionKey,
      @RequestParam("seq") long seq) {
    requireAgent(authentication);

    if (labelerId <= 0) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST, "INVALID_HISTORY_OWNER", "labelerId is required");
    }

    return historyService.read(labelerId, sessionKey, seq);
  }

  private void requireAgent(Authentication authentication) {
    if (authentication == null
        || !(authentication.getPrincipal() instanceof AuthenticatedUser principal)) {
      throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "missing or invalid token");
    }
    if (!principal.roles().contains(AGENT_ROLE)) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "agent role is required");
    }
  }

  /** agent 的检索请求；excludeSessionKey 为空表示不排除任何会话。 */
  public record SearchRequest(
      long labelerId,
      String excludeSessionKey,
      String query,
      int limit) {}
}
