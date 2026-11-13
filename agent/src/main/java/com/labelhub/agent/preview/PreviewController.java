package com.labelhub.agent.preview;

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
    String expected = properties.getPreview().getInternalToken();
    if (expected == null || expected.isBlank() || !expected.equals(token)) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid internal token");
    }
    String mode = request == null ? null : request.mode();
    if (!"preview".equalsIgnoreCase(mode) && !"run".equalsIgnoreCase(mode)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "mode must be preview or run");
    }
    return orchestrator.preview(request);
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
