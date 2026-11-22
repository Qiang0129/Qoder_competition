package com.labelhub.agent.preview;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import com.labelhub.agent.config.AgentProperties;
import com.labelhub.agent.review.AiReviewOrchestrator;
import com.labelhub.agent.runtime.AgentRuntimeException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 单样本规则预览/试运行入口，仅供后端内部调用。
 *
 * <p>不创建 job、不写数据库；复用生产 Prompt 拼装、输出 Schema 和解析器。
 */
@RestController
@RequestMapping("/internal/ai-review")
public class PreviewController {

  private static final String INTERNAL_TOKEN_HEADER = "X-LabelHub-Internal-Token";

  private final AiReviewOrchestrator orchestrator;
  private final AgentProperties properties;

  public PreviewController(AiReviewOrchestrator orchestrator, AgentProperties properties) {
    this.orchestrator = orchestrator;
    this.properties = properties;
  }

  @PostMapping("/preview")
  public AiReviewPreviewResponse preview(
      @RequestHeader(value = INTERNAL_TOKEN_HEADER, required = false) String token,
      @RequestBody AiReviewPreviewRequest request) {
    requireInternalToken(token);
    String mode = request == null ? null : request.mode();
    if (!"preview".equalsIgnoreCase(mode) && !"run".equalsIgnoreCase(mode)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "mode must be preview or run");
    }
    return orchestrator.preview(request);
  }

  @PostMapping(value = "/optimization", produces = "application/x-ndjson")
  public void optimize(
      @RequestHeader(value = INTERNAL_TOKEN_HEADER, required = false) String token,
      @RequestBody JsonNode request,
      HttpServletResponse response) {
    requireInternalToken(token);
    response.setContentType("application/x-ndjson");
    try {
      JsonNode result = orchestrator.optimize(request, progress -> writeEvent(response, "progress", progress));
      writeEvent(response, "result", result);
    } catch (AgentRuntimeException failure) {
      writeEvent(response, "error", JsonNodeFactory.instance.objectNode().put("code", failure.errorCode()));
    }
  }

  private void writeEvent(HttpServletResponse response, String type, JsonNode data) {
    try {
      var event = JsonNodeFactory.instance.objectNode().put("type", type);
      event.set("data", data);
      var output = response.getOutputStream();
      output.write((event.toString() + "\n").getBytes(StandardCharsets.UTF_8));
      output.flush();
    } catch (IOException exception) {
      throw new UncheckedIOException("optimization response disconnected", exception);
    }
  }

  private void requireInternalToken(String token) {
    String expected = properties.getPreview().getInternalToken();
    if (expected == null || expected.isBlank() || !expected.equals(token)) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid internal token");
    }
  }

  @ExceptionHandler(AgentRuntimeException.class)
  public ResponseEntity<Map<String, String>> handleAgentRuntimeException(AgentRuntimeException exception) {
    HttpStatus status = switch (exception.errorCode()) {
      case AgentRuntimeException.INPUT_TOO_LARGE,
          AgentRuntimeException.CONFIG_INVALID,
          AgentRuntimeException.AUTH_FAILED -> HttpStatus.BAD_REQUEST;
      default -> HttpStatus.BAD_GATEWAY;
    };
    return ResponseEntity.status(status).body(Map.of(
        "code", exception.errorCode(),
        "message", exception.getMessage() == null ? "agent call failed" : exception.getMessage()));
  }
}
