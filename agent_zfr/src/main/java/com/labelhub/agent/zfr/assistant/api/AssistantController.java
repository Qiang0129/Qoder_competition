package com.labelhub.agent.zfr.assistant.api;

import com.labelhub.agent.zfr.assistant.LabelerAssistantReActService;
import com.labelhub.agent.zfr.assistant.model.AssistantChatRequest;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog;
import com.labelhub.agent.zfr.config.AgentZfrProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * 供 backend 内部调用的标注助手入口。
 *
 * 该接口不面向前端：请求必须携带内部令牌，且只接受 backend 已校验过的作业快照。
 */
@RestController
@RequestMapping("/api/labeler-assistant")
public class AssistantController {

  static final String INTERNAL_TOKEN_HEADER = "X-LabelHub-Agent-Token";

  private final LabelerAssistantReActService service;
  private final AgentZfrProperties properties;
  private final AssistantSkillCatalog skillCatalog;

  public AssistantController(
      LabelerAssistantReActService service,
      AgentZfrProperties properties,
      AssistantSkillCatalog skillCatalog
  ) {
    this.service = service;
    this.properties = properties;
    this.skillCatalog = skillCatalog;
  }

  @PostMapping(path = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public ResponseEntity<StreamingResponseBody> chat(
      @RequestHeader(name = INTERNAL_TOKEN_HEADER, required = false) String token,
      @RequestBody(required = false) AssistantChatRequest request
  ) {
    if (!tokenMatches(token)) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }

    if (request == null) {
      return ResponseEntity.badRequest().build();
    }

    return ResponseEntity.ok()
        .contentType(MediaType.TEXT_EVENT_STREAM)
        .body(service.stream(request));
  }

  /**
   * 当前可用的标注规范目录。
   *
   * 只返回名称与说明：前端据此在面板里列出规范库，并支持一键插入 /规范名；
   * 正文仍由 load_skill 按需加载，避免把全部规范塞进上下文。
   */
  @GetMapping(path = "/skills")
  public ResponseEntity<List<AssistantSkillCatalog.SkillSummary>> skills(
      @RequestHeader(name = INTERNAL_TOKEN_HEADER, required = false) String token
  ) {
    if (!tokenMatches(token)) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }

    return ResponseEntity.ok(skillCatalog.list());
  }

  /**
   * 标注员对主动提问的回答。
   *
   * 答案不是一提问就立刻到达，因此不能走 /chat 的 SSE 连接，
   * 而是单独 POST 回来唤醒正在阻塞的工具。
   */
  @PostMapping(path = "/answer")
  public ResponseEntity<Void> answer(
      @RequestHeader(name = INTERNAL_TOKEN_HEADER, required = false) String token,
      @RequestBody(required = false) AssistantAnswerRequest request
  ) {
    if (!tokenMatches(token)) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }

    if (request == null || request.requestId() == null || request.requestId().isBlank()) {
      return ResponseEntity.badRequest().build();
    }

    // 410 表示提问已超时、已结束或不属于该会话，前端据此提示重新提问。
    return service.answer(request)
        ? ResponseEntity.noContent().build()
        : ResponseEntity.status(HttpStatus.GONE).build();
  }

  private boolean tokenMatches(String token) {
    String expected = properties.getZfr().getInternalToken();

    // 本地调试允许留空关闭校验；生产部署必须配置。
    if (expected == null || expected.isBlank()) {
      return true;
    }

    if (token == null) {
      return false;
    }

    return MessageDigest.isEqual(
        token.getBytes(StandardCharsets.UTF_8),
        expected.getBytes(StandardCharsets.UTF_8)
    );
  }
}
