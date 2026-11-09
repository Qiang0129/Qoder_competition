package com.labelhub.agent.zfr.assistant.api;

import com.labelhub.agent.zfr.assistant.LabelerAssistantReActService;
import com.labelhub.agent.zfr.assistant.model.AssistantChatRequest;
import com.labelhub.agent.zfr.config.AgentZfrProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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

  public AssistantController(
      LabelerAssistantReActService service,
      AgentZfrProperties properties
  ) {
    this.service = service;
    this.properties = properties;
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
