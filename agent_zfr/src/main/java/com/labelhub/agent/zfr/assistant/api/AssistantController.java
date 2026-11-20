package com.labelhub.agent.zfr.assistant.api;

import com.labelhub.agent.zfr.assistant.LabelerAssistantReActService;
import com.labelhub.agent.zfr.assistant.model.AssistantChatRequest;
import com.labelhub.agent.zfr.assistant.steer.AssistantSteerRegistry.SteerOutcome;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog.LoadedSkill;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog.SkillSummary;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillException;
import com.labelhub.agent.zfr.config.AgentZfrProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * 供 backend 内部调用的标注助手入口。
 *
 * 该接口不面向前端：请求必须携带内部令牌，且只接受 backend 已校验过的作业快照。
 * 规范库的读写同样只接受 backend 下发的标注员标识，agent 不自行解析身份。
 */
@RestController
@RequestMapping("/api/labeler-assistant")
public class AssistantController {

  static final String INTERNAL_TOKEN_HEADER = "X-LabelHub-Agent-Token";

  private final LabelerAssistantReActService service;
  private final AgentZfrProperties properties;
  private final AssistantSkillCatalog skillCatalog;
  private final com.labelhub.agent.zfr.assistant.context.AssistantContextRefresh contextRefresh;

  public AssistantController(
      LabelerAssistantReActService service,
      AgentZfrProperties properties,
      AssistantSkillCatalog skillCatalog,
      com.labelhub.agent.zfr.assistant.context.AssistantContextRefresh contextRefresh
  ) {
    this.service = service;
    this.properties = properties;
    this.skillCatalog = skillCatalog;
    this.contextRefresh = contextRefresh;
  }

  @PostMapping("/context")
  public ResponseEntity<Void> refreshContext(
      @RequestHeader(name = INTERNAL_TOKEN_HEADER, required = false) String token,
      @RequestBody com.labelhub.agent.zfr.assistant.context.AssistantContextRefresh.Answer answer) {
    if (!tokenMatches(token)) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    return contextRefresh.answer(answer) ? ResponseEntity.noContent().build()
        : ResponseEntity.status(HttpStatus.CONFLICT).build();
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
   * 运行中补充指令。
   *
   * 不打断已经发出的模型请求：消息先入队并落盘「已排队」事件，
   * 由 ReAct 循环在下一个步骤边界领取；结果通过原 SSE 连接回传。
   * 202 表示已排队，409 表示本轮已结束或已收尾，400 表示入参不合法。
   */
  @PostMapping(path = "/steer")
  public ResponseEntity<Map<String, String>> steer(
      @RequestHeader(name = INTERNAL_TOKEN_HEADER, required = false) String token,
      @RequestBody(required = false) AssistantSteerRequest request
  ) {
    if (!tokenMatches(token)) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }

    if (request == null) {
      return ResponseEntity.badRequest().build();
    }

    SteerOutcome outcome;

    try {
      outcome = service.steer(request);
    } catch (IllegalArgumentException invalid) {
      return ResponseEntity.badRequest()
          .body(Map.of("detail", invalid.getMessage() == null ? "invalid request" : invalid.getMessage()));
    }

    HttpStatus status = switch (outcome.status()) {
      case QUEUED -> HttpStatus.ACCEPTED;
      case NOT_RUNNING, BUSY -> HttpStatus.CONFLICT;
      case INVALID -> HttpStatus.BAD_REQUEST;
    };

    if (outcome.messageId() == null) {
      return ResponseEntity.status(status).body(Map.of("detail", outcome.detail()));
    }

    return ResponseEntity.status(status)
        .body(Map.of("messageId", outcome.messageId(), "detail", outcome.detail()));
  }

  /**
   * 当前可用的标注规范目录：团队规范 + 该标注员的个人规范。
   *
   * 只返回名称与说明：前端据此在面板里列出规范库，并支持一键插入 /规范名；
   * 正文仍由 load_skill 按需加载，避免把全部规范塞进上下文。
   */
  @GetMapping(path = "/skills")
  public ResponseEntity<List<SkillSummary>> skills(
      @RequestHeader(name = INTERNAL_TOKEN_HEADER, required = false) String token,
      @RequestParam(name = "labelerId", required = false) String labelerId
  ) {
    if (!tokenMatches(token)) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }

    return ResponseEntity.ok(skillCatalog.list(labelerId));
  }

  /** 规范全文：规范库详情页按需读取，预览不会写入模型上下文。 */
  @GetMapping(path = "/skills/{name}")
  public ResponseEntity<SkillDetail> skill(
      @RequestHeader(name = INTERNAL_TOKEN_HEADER, required = false) String token,
      @RequestParam(name = "labelerId", required = false) String labelerId,
      @PathVariable("name") String name
  ) {
    if (!tokenMatches(token)) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }

    return skillCatalog.load(name, labelerId)
        .map(AssistantController::toDetail)
        .map(ResponseEntity::ok)
        .orElseGet(() -> ResponseEntity.notFound().build());
  }

  /**
   * 保存一条个人规范。
   *
   * 只有标注员在前端确认草稿后，backend 才会调用这里；agent 的模型侧工具
   * 只能提交 proposal，无法直接走到这个入口。
   */
  @PostMapping(path = "/skills")
  public ResponseEntity<SkillSummary> saveSkill(
      @RequestHeader(name = INTERNAL_TOKEN_HEADER, required = false) String token,
      @RequestBody(required = false) SkillSaveRequest request
  ) {
    if (!tokenMatches(token)) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }

    if (request == null) {
      return ResponseEntity.badRequest().build();
    }

    SkillSummary saved = skillCatalog.save(
        request.labelerId(),
        request.name(),
        request.description(),
        request.whenToUse(),
        request.content(), request.baseVersion());
    return ResponseEntity.ok(saved);
  }

  /** 删除一条个人规范；团队规范不通过这里改动。 */
  @DeleteMapping(path = "/skills/{name}")
  public ResponseEntity<Void> deleteSkill(
      @RequestHeader(name = INTERNAL_TOKEN_HEADER, required = false) String token,
      @RequestParam(name = "labelerId", required = false) String labelerId,
      @PathVariable("name") String name
  ) {
    if (!tokenMatches(token)) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
    }

    skillCatalog.delete(labelerId, name);
    return ResponseEntity.noContent().build();
  }

  /** 规范写入失败：把可操作的原因原样带回 backend，前端据此提示。 */
  @ExceptionHandler(AssistantSkillException.class)
  public ResponseEntity<Map<String, String>> skillFailure(AssistantSkillException failure) {
    HttpStatus status = switch (failure.kind()) {
      case INVALID -> HttpStatus.BAD_REQUEST;
      case CONFLICT -> HttpStatus.CONFLICT;
      case FAILED -> HttpStatus.INTERNAL_SERVER_ERROR;
    };
    return ResponseEntity.status(status)
        .body(Map.of("message", failure.getMessage() == null ? "skill operation failed"
            : failure.getMessage()));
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

  private static SkillDetail toDetail(LoadedSkill skill) {
    SkillSummary summary = skill.summary();
    return new SkillDetail(
        summary.name(),
        summary.description(),
        summary.whenToUse(),
        skill.body(),
        summary.source(), skill.version());
  }

  /** 规范详情，字段与 backend 的 AssistantSkillDetail 对齐。 */
  public record SkillDetail(
      String name,
      String description,
      String whenToUse,
      String content,
      String source,
      String version
  ) {}

  /** backend 确认标注员身份后转发的保存请求。 */
  public record SkillSaveRequest(
      String labelerId,
      String name,
      String description,
      String whenToUse,
      String content,
      String baseVersion
  ) {}
}