package com.labelhub.backend.annotation;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.annotation.AnnotationRepository.AssignmentItemRecord;
import com.labelhub.backend.auth.ApiException;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * AI 标注助手的 ReAct 链路代理。
 *
 * backend 完成权限校验与作业快照组装后，把请求转发给 agent_zfr 的
 * /api/labeler-assistant/chat；agent 侧按 runTurn → runSteps 的 ReAct
 * 循环调用模型和工具，并以 SSE 返回答案。
 *
 * 旧实现 LabelerAssistantService 保持不变：当代理在向前端输出任何事件
 * 之前失败且允许回退时，仍由旧链路接管本次请求。
 */
@Service
public class LabelerAssistantAgentService {

  private static final System.Logger LOG =
      System.getLogger(LabelerAssistantAgentService.class.getName());

  private static final String CHAT_PATH = "/api/labeler-assistant/chat";
  private static final String ANSWER_PATH = "/api/labeler-assistant/answer";
  private static final String STEER_PATH = "/api/labeler-assistant/steer";
  private static final String SKILLS_PATH = "/api/labeler-assistant/skills";
  private static final String INTERNAL_TOKEN_HEADER = "X-LabelHub-Agent-Token";
  private static final int MAX_ERROR_BODY_LENGTH = 4096;

  /** 补充指令的长度上限；与首轮的提问保持同一口径。 */
  private static final int MAX_STEER_LENGTH = 500;

  private final LabelerAssistantSnapshotService snapshotService;
  private final LabelerAssistantService legacyService;
  private final AgentAssistantProperties properties;
  private final ObjectMapper objectMapper;
  private final HttpClient httpClient;

  public LabelerAssistantAgentService(
      LabelerAssistantSnapshotService snapshotService,
      LabelerAssistantService legacyService,
      AgentAssistantProperties properties,
      ObjectMapper objectMapper) {
    this.snapshotService = snapshotService;
    this.legacyService = legacyService;
    this.properties = properties;
    this.objectMapper = objectMapper;
    this.httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(Math.max(1000, properties.getConnectTimeoutMs())))
        .build();
  }

  public StreamingResponseBody stream(
      Authentication authentication,
      long assignmentId,
      AssistantAskRequest request) {
    // 校验与快照组装发生在返回响应体之前，错误仍走统一的 ApiException 处理。
    LabelerAssistantContext context = snapshotService.prepare(authentication, assignmentId, request);

    return outputStream -> proxy(outputStream, context, authentication, assignmentId, request);
  }

  private void proxy(
      OutputStream outputStream,
      LabelerAssistantContext context,
      Authentication authentication,
      long assignmentId,
      AssistantAskRequest request) {
    if (properties.getBaseUrl() == null || properties.getBaseUrl().isBlank()) {
      handleUnavailable(outputStream, context, authentication, assignmentId, request,
          "agent base url is not configured");
      return;
    }

    HttpResponse<InputStream> response;

    try {
      response = httpClient.send(
          buildHttpRequest(context),
          HttpResponse.BodyHandlers.ofInputStream());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      handleUnavailable(outputStream, context, authentication, assignmentId, request,
          "agent call interrupted");
      return;
    } catch (IOException failure) {
      handleUnavailable(outputStream, context, authentication, assignmentId, request,
          "agent call failed: " + failure.getMessage());
      return;
    }

    if (response.statusCode() < 200 || response.statusCode() >= 300) {
      String errorBody = readLimited(response.body());
      handleUnavailable(outputStream, context, authentication, assignmentId, request,
          "agent returned " + response.statusCode() + ": " + errorBody);
      return;
    }

    relay(outputStream, context, response.body());
  }

  /**
   * 把标注员的回答转给 agent_zfr，唤醒正在等待的问卷工具。
   *
   * 这是一次普通 JSON 请求：提问本身已经在 SSE 流里推送过，
   * 回答走独立通道才能让同一轮对话继续往下走。
   */
  public void forwardAnswer(AssistantAnswerRequest request) {
    if (request == null || request.requestId() == null || request.requestId().isBlank()) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST, "INVALID_ANSWER", "assistant answer requestId is required");
    }

    if (properties.getBaseUrl() == null || properties.getBaseUrl().isBlank()) {
      throw new ApiException(
          HttpStatus.SERVICE_UNAVAILABLE, "ASSISTANT_UNAVAILABLE", "agent base url is not configured");
    }

    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create(trimTrailingSlash(properties.getBaseUrl()) + ANSWER_PATH))
        .timeout(Duration.ofMillis(Math.max(1000, properties.getConnectTimeoutMs())))
        .header(HttpHeaders.CONTENT_TYPE, "application/json");

    if (properties.getInternalToken() != null && !properties.getInternalToken().isBlank()) {
      builder.header(INTERNAL_TOKEN_HEADER, properties.getInternalToken());
    }

    HttpResponse<String> response;

    try {
      response = httpClient.send(
          builder.POST(HttpRequest.BodyPublishers.ofString(
              objectMapper.writeValueAsString(request), StandardCharsets.UTF_8))
              .build(),
          HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new ApiException(
          HttpStatus.SERVICE_UNAVAILABLE, "ASSISTANT_UNAVAILABLE", "agent call interrupted");
    } catch (IOException failure) {
      throw new ApiException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "ASSISTANT_UNAVAILABLE",
          "agent call failed: " + failure.getMessage());
    }

    if (response.statusCode() == 410) {
      // 提问已经超时或被上一轮结束掉，前端应提示重新提问而不是重试。
      throw new ApiException(
          HttpStatus.CONFLICT, "ANSWER_EXPIRED", "this question is no longer waiting for an answer");
    }

    if (response.statusCode() < 200 || response.statusCode() >= 300) {
      throw new ApiException(
          HttpStatus.BAD_GATEWAY,
          "ASSISTANT_ANSWER_FAILED",
          "agent returned " + response.statusCode());
    }
  }

  /**
   * 把运行中的补充指令转给 agent_zfr 排队。
   *
   * 不透传作业快照：本轮已经在跑，补充指令只插进当前上下文，
   * 不应把这一轮换成另一个作业。
   * 202 表示已排队，409 表示本轮已结束或已收尾，400 表示入参不合法。
   */
  public void forwardSteer(String sessionKey, String message) {
    if (sessionKey == null || sessionKey.isBlank()) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST, "INVALID_STEER", "assistant sessionKey is required");
    }

    String text = message == null ? "" : message.trim();

    if (text.isBlank() || text.length() > MAX_STEER_LENGTH) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST, "INVALID_STEER", "assistant steer must be 1-500 characters");
    }

    if (properties.getBaseUrl() == null || properties.getBaseUrl().isBlank()) {
      throw new ApiException(
          HttpStatus.SERVICE_UNAVAILABLE, "ASSISTANT_UNAVAILABLE", "agent base url is not configured");
    }

    ObjectNode body = objectMapper.createObjectNode();
    body.put("sessionKey", sessionKey);
    body.put("message", text);

    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create(trimTrailingSlash(properties.getBaseUrl()) + STEER_PATH))
        .timeout(Duration.ofMillis(Math.max(1000, properties.getConnectTimeoutMs())))
        .header(HttpHeaders.CONTENT_TYPE, "application/json");

    if (properties.getInternalToken() != null && !properties.getInternalToken().isBlank()) {
      builder.header(INTERNAL_TOKEN_HEADER, properties.getInternalToken());
    }

    HttpResponse<String> response;

    try {
      response = httpClient.send(
          builder.POST(HttpRequest.BodyPublishers.ofString(
              objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
              .build(),
          HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new ApiException(
          HttpStatus.SERVICE_UNAVAILABLE, "ASSISTANT_UNAVAILABLE", "agent call interrupted");
    } catch (IOException failure) {
      throw new ApiException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "ASSISTANT_UNAVAILABLE",
          "agent call failed: " + failure.getMessage());
    }

    if (response.statusCode() == 409) {
      // 本轮已结束或已进入收尾：前端只能新开一轮，重试不会成功。
      throw new ApiException(
          HttpStatus.CONFLICT, "ASSISTANT_NOT_RUNNING", steerDetail(response.body()));
    }

    if (response.statusCode() == 400) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_STEER", steerDetail(response.body()));
    }

    if (response.statusCode() < 200 || response.statusCode() >= 300) {
      throw new ApiException(
          HttpStatus.BAD_GATEWAY,
          "ASSISTANT_STEER_FAILED",
          "agent returned " + response.statusCode());
    }
  }

  /** agent 的错误详情放在 detail 字段；拿不到时回退到通用提示。 */
  private String steerDetail(String body) {
    if (body == null || body.isBlank()) {
      return "assistant is not accepting steering right now";
    }

    try {
      String detail = objectMapper.readTree(body).path("detail").asText("");
      return detail.isBlank() ? "assistant is not accepting steering right now" : detail;
    } catch (IOException ignored) {
      return "assistant is not accepting steering right now";
    }
  }

  /**
   * 读取 agent 的规范目录，供面板展示规范库。
   *
   * 目录只是辅助信息：agent 未启动、令牌不匹配或目录为空时返回空列表，
   * 前端据此隐藏该区域，不阻断对话。labelerId 决定能看到哪些个人规范。
   */
  public List<AssistantSkillSummary> listSkills(long labelerId) {
    if (properties.getBaseUrl() == null || properties.getBaseUrl().isBlank()) {
      return List.of();
    }

    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create(trimTrailingSlash(properties.getBaseUrl())
            + SKILLS_PATH + "?labelerId=" + labelerId))
        .timeout(Duration.ofMillis(Math.max(1000, properties.getConnectTimeoutMs())))
        .header(HttpHeaders.ACCEPT, "application/json");

    if (properties.getInternalToken() != null && !properties.getInternalToken().isBlank()) {
      builder.header(INTERNAL_TOKEN_HEADER, properties.getInternalToken());
    }

    HttpResponse<String> response;

    try {
      response = httpClient.send(
          builder.GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return List.of();
    } catch (IOException failure) {
      LOG.log(
          System.Logger.Level.DEBUG, "assistant skills unavailable: " + failure.getMessage());
      return List.of();
    }

    if (response.statusCode() < 200 || response.statusCode() >= 300) {
      return List.of();
    }

    try {
      return objectMapper.readValue(
          response.body(), new TypeReference<List<AssistantSkillSummary>>() {});
    } catch (IOException malformed) {
      LOG.log(System.Logger.Level.WARNING, "assistant skills payload malformed", malformed);
      return List.of();
    }
  }

  /** 规范全文；不存在时返回 404，前端提示刷新规范库。 */
  public AssistantSkillDetail getSkill(long labelerId, String name) {
    HttpResponse<String> response = sendSkillRequest(
        skillUri(name, labelerId), "GET", null);

    if (response.statusCode() == 404) {
      throw new ApiException(
          HttpStatus.NOT_FOUND, "SKILL_NOT_FOUND", "assistant skill not found");
    }
    if (!isSuccess(response)) {
      throw skillFailure(response);
    }

    try {
      return objectMapper.readValue(response.body(), AssistantSkillDetail.class);
    } catch (IOException malformed) {
      throw new ApiException(
          HttpStatus.BAD_GATEWAY, "ASSISTANT_SKILL_FAILED", "assistant skill payload malformed");
    }
  }

  /**
   * 保存个人规范。
   *
   * 内容由 agent 侧再校验一次（名称规则、长度、团队规范占名），
   * 因此这里的错误信息必须原样带回前端，不能统一换成「保存失败」。
   */
  public AssistantSkillSummary saveSkill(long labelerId, AssistantSkillSaveRequest request) {
    ObjectNode body = objectMapper.createObjectNode();
    body.put("labelerId", Long.toString(labelerId));
    body.put("name", request.name());
    body.put("description", request.description());
    body.put("whenToUse", request.whenToUse());
    body.put("content", request.content());
    body.put("baseVersion", request.baseVersion());

    HttpResponse<String> response = sendSkillRequest(
        URI.create(trimTrailingSlash(properties.getBaseUrl()) + SKILLS_PATH),
        "POST",
        body.toString());

    if (!isSuccess(response)) {
      throw skillFailure(response);
    }

    try {
      return objectMapper.readValue(response.body(), AssistantSkillSummary.class);
    } catch (IOException malformed) {
      throw new ApiException(
          HttpStatus.BAD_GATEWAY, "ASSISTANT_SKILL_FAILED", "assistant skill payload malformed");
    }
  }

  /** 删除个人规范；agent 侧只允许删自己的目录，团队规范会返回 409。 */
  public void deleteSkill(long labelerId, String name) {
    HttpResponse<String> response = sendSkillRequest(
        skillUri(name, labelerId), "DELETE", null);

    if (response.statusCode() == 404) {
      throw new ApiException(
          HttpStatus.NOT_FOUND, "SKILL_NOT_FOUND", "assistant skill not found");
    }
    if (!isSuccess(response)) {
      throw skillFailure(response);
    }
  }

  /** 每次模型请求前重新校验作业权限；不接收浏览器提供的题目或工具权限。 */
  public void refreshContext(org.springframework.security.core.Authentication authentication,
      String session, AssistantContextRefreshRequest request) {
    if (request == null || request.requestId() == null || request.requestId().isBlank()
        || request.requestId().length() > 64 || request.draftAnswer() == null
        || !request.draftAnswer().isObject()
        || request.draftAnswer().toString().getBytes(StandardCharsets.UTF_8).length > 100000) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CONTEXT", "草稿上下文无效或过长");
    }
    var context = snapshotService.prepare(authentication, request.assignmentId(),
        new AssistantAskRequest("刷新上下文", List.of(), session));
    snapshotService.requireCurrentSchema(context, request.schemaDigest());
    try {
      ObjectNode snapshot = (ObjectNode) objectMapper.readTree(buildRequestBody(context));
      snapshot.set("draftAnswer", request.draftAnswer());
      ObjectNode body = objectMapper.createObjectNode().put("requestId", request.requestId());
      body.set("snapshot", snapshot);
      var response = sendSkillRequest(URI.create(trimTrailingSlash(properties.getBaseUrl())
          + "/api/labeler-assistant/context"), "POST", body.toString());
      if (!isSuccess(response)) throw new ApiException(HttpStatus.valueOf(response.statusCode()),
          "CONTEXT_REFRESH_REJECTED", "上下文刷新已过期或作业不匹配，请重新提问");
    } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
      throw new IllegalStateException("failed to serialize assistant context", failure);
    }
  }

  private URI skillUri(String name, long labelerId) {
    return URI.create(trimTrailingSlash(properties.getBaseUrl())
        + SKILLS_PATH + "/" + encode(name) + "?labelerId=" + labelerId);
  }

  private HttpResponse<String> sendSkillRequest(URI uri, String method, String body) {
    if (properties.getBaseUrl() == null || properties.getBaseUrl().isBlank()) {
      throw new ApiException(
          HttpStatus.SERVICE_UNAVAILABLE, "ASSISTANT_UNAVAILABLE", "agent base url is not configured");
    }

    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(uri)
        .timeout(Duration.ofMillis(Math.max(1000, properties.getConnectTimeoutMs())))
        .header(HttpHeaders.ACCEPT, "application/json");

    if (properties.getInternalToken() != null && !properties.getInternalToken().isBlank()) {
      builder.header(INTERNAL_TOKEN_HEADER, properties.getInternalToken());
    }

    if (body != null) {
      builder.header(HttpHeaders.CONTENT_TYPE, "application/json");
    }

    builder.method(method, body == null
        ? HttpRequest.BodyPublishers.noBody()
        : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));

    try {
      return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new ApiException(
          HttpStatus.SERVICE_UNAVAILABLE, "ASSISTANT_UNAVAILABLE", "agent call interrupted");
    } catch (IOException failure) {
      throw new ApiException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "ASSISTANT_UNAVAILABLE",
          "agent call failed: " + failure.getMessage());
    }
  }

  private boolean isSuccess(HttpResponse<String> response) {
    return response.statusCode() >= 200 && response.statusCode() < 300;
  }

  /** 把 agent 的错误分类映射成前端可读的 ApiException。 */
  private ApiException skillFailure(HttpResponse<String> response) {
    String message = skillErrorMessage(response.body());

    if (response.statusCode() == 409) {
      return new ApiException(HttpStatus.CONFLICT, "SKILL_CONFLICT", message);
    }
    if (response.statusCode() == 400) {
      return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_SKILL", message);
    }
    return new ApiException(
        HttpStatus.BAD_GATEWAY,
        "ASSISTANT_SKILL_FAILED",
        message.isBlank() ? "agent returned " + response.statusCode() : message);
  }

  private String skillErrorMessage(String body) {
    if (body == null || body.isBlank()) {
      return "";
    }

    try {
      JsonNode node = objectMapper.readTree(body);
      return node.path("message").asText("");
    } catch (IOException ignored) {
      return body.length() <= MAX_ERROR_BODY_LENGTH
          ? body
          : body.substring(0, MAX_ERROR_BODY_LENGTH);
    }
  }

  private String encode(String value) {
    return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8)
        .replace("+", "%20");
  }

  /** 逐行转发 agent 的 SSE 事件，同时收集答案用于审计。 */
  private void relay(
      OutputStream outputStream,
      LabelerAssistantContext context,
      InputStream responseBody) {
    SseRelay relay = new SseRelay(outputStream);

    try (InputStream body = responseBody;
        BufferedReader reader =
            new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        relay.accept(line);
      }
      relay.completePending();
    } catch (IOException failure) {
      if (isClientDisconnect(failure)) {
        // 前端提前关闭：只记录取消，不再写任何事件。
        snapshotService.safeAudit(
            context, relay.modelName(), relay.answerOrNull(), "cancelled", failure.getMessage());
        return;
      }
      relay.writeError("ASSISTANT_STREAM_FAILED");
      snapshotService.safeAudit(
          context, relay.modelName(), relay.answerOrNull(), "failed", failure.getMessage());
      return;
    }

    if (relay.errorCode() != null) {
      snapshotService.safeAudit(
          context, relay.modelName(), relay.answerOrNull(), "failed", relay.errorCode());
      return;
    }

    if (!relay.completed()) {
      relay.writeError("ASSISTANT_STREAM_INCOMPLETE");
      snapshotService.safeAudit(
          context,
          relay.modelName(),
          relay.answerOrNull(),
          "failed",
          "assistant stream ended unexpectedly");
      return;
    }

    snapshotService.safeAudit(
        context, relay.modelName(), relay.answerOrNull(), "success", null);
  }

  /**
   * 代理尚未向前端写出任何事件时的失败处理：
   * 允许回退则由旧链路接管，否则返回错误事件。
   */
  private void handleUnavailable(
      OutputStream outputStream,
      LabelerAssistantContext context,
      Authentication authentication,
      long assignmentId,
      AssistantAskRequest request,
      String reason) {
    LOG.log(System.Logger.Level.WARNING, "agent assistant unavailable: " + reason);

    if (properties.isFallbackToLegacy()) {
      LOG.log(System.Logger.Level.INFO, "falling back to legacy labeler assistant");
      try {
        // 旧链路会自行校验并写入 labeler_assistant.ask 审计。
        legacyService.stream(authentication, assignmentId, request).writeTo(outputStream);
        return;
      } catch (IOException | RuntimeException fallbackFailure) {
        LOG.log(System.Logger.Level.WARNING, "legacy assistant fallback failed", fallbackFailure);
      }
    }

    snapshotService.safeAudit(context, "", null, "failed", reason);
    writeErrorEvent(outputStream, "ASSISTANT_UNAVAILABLE");
  }

  private HttpRequest buildHttpRequest(LabelerAssistantContext context) {
    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create(trimTrailingSlash(properties.getBaseUrl()) + CHAT_PATH))
        .timeout(Duration.ofMillis(Math.max(1000, properties.getRequestTimeoutMs())))
        .header(HttpHeaders.CONTENT_TYPE, "application/json")
        .header(HttpHeaders.ACCEPT, "text/event-stream");

    if (properties.getInternalToken() != null && !properties.getInternalToken().isBlank()) {
      builder.header(INTERNAL_TOKEN_HEADER, properties.getInternalToken());
    }

    return builder
        .POST(HttpRequest.BodyPublishers.ofString(
            buildRequestBody(context), StandardCharsets.UTF_8))
        .build();
  }

  /** 组装 agent_zfr 的请求体：作业快照是模型可见信息的唯一来源。 */
  private String buildRequestBody(LabelerAssistantContext context) {
    AssignmentItemRecord assignment = context.assignment();

    ObjectNode root = objectMapper.createObjectNode();
    root.put("assignmentId", Long.toString(assignment.assignmentId()));
    root.put("taskId", Long.toString(assignment.taskId()));
    root.put("taskTitle", blankToDefault(assignment.taskTitle(), "标注任务"));
    root.put("itemId", Long.toString(assignment.itemId()));
    root.put("mediaType", blankToDefault(assignment.mediaType(), "text"));
    root.put("status", assignment.assignmentStatus());
    root.put("editable", context.editable());
    root.put("labelerId", Long.toString(context.labeler().id()));
    // 会话键由 backend 校验归属后给出：一个标注员一条会话，跨作业共享；
    // 前端刷新或切换作业后继续使用同一个键即可接上历史，客户端也无法指定他人的会话。
    root.put("sessionKey", context.sessionKey());
    root.put("question", context.question());

    ArrayNode permissions = root.putArray("permissions");
    JsonNode metadata;
    try { metadata = objectMapper.readTree(assignment.rewardRuleJson() == null ? "{}" : assignment.rewardRuleJson()); }
    catch (IOException invalidMetadata) { metadata = objectMapper.createObjectNode(); }
    String assistantMode = AssistantTaskCapabilities.resolve(
        metadata == null ? objectMapper.createObjectNode() : metadata, context.fields());
    root.put("assistantMode", assistantMode);
    AssistantTaskCapabilities.permissions(assistantMode).forEach(permissions::add);

    ArrayNode history = root.putArray("history");
    for (AssistantMessageRequest item : context.history()) {
      history.addObject()
          .put("role", item.role())
          .put("content", item.content());
    }

    root.set("rawPayload", context.rawPayload());
    root.set("fields", context.fields());
    root.set("draftAnswer", context.draftAnswer());
    root.set("latestAnswer", context.latestAnswer());
    root.set("rework", context.rework());

    try {
      return objectMapper.writeValueAsString(root);
    } catch (IOException exception) {
      throw new IllegalStateException("failed to serialize assistant request", exception);
    }
  }

  private String readLimited(InputStream body) {
    try (InputStream stream = body) {
      byte[] bytes = stream.readNBytes(MAX_ERROR_BODY_LENGTH);
      return new String(bytes, StandardCharsets.UTF_8);
    } catch (IOException exception) {
      return "";
    }
  }

  private void writeErrorEvent(OutputStream outputStream, String code) {
    try {
      Writer writer = new OutputStreamWriter(outputStream, StandardCharsets.UTF_8);
      writer.write("event: error\n");
      writer.write("data: ");
      writer.write(code);
      writer.write("\n\n");
      writer.flush();
    } catch (IOException ignored) {
      // 客户端已断开，没有可恢复的动作。
    }
  }

  private boolean isClientDisconnect(Throwable exception) {
    Throwable current = exception;
    while (current != null) {
      String message = current.getMessage();
      if (message != null) {
        String normalized = message.toLowerCase(Locale.ROOT);
        if (normalized.contains("broken pipe")
            || normalized.contains("connection reset")
            || normalized.contains("clientabortexception")
            || normalized.contains("abort")) {
          return true;
        }
      }
      current = current.getCause();
    }
    return false;
  }

  private String trimTrailingSlash(String value) {
    if (value == null) {
      return "";
    }
    String result = value.trim();
    while (result.endsWith("/") && result.length() > "https://".length()) {
      result = result.substring(0, result.length() - 1);
    }
    return result;
  }

  private String blankToDefault(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value;
  }

  /**
   * 原样转发上游事件行，并按事件类型收集答案、模型名与终态。
   * 空行表示一个事件结束，此时才 flush，保证前端拿到完整事件。
   */
  private static final class SseRelay {

    private final Writer writer;
    private final StringBuilder answer = new StringBuilder();

    private String modelName = "";
    private String errorCode;
    private boolean completed;

    private String eventName;
    private final StringBuilder data = new StringBuilder();

    private SseRelay(OutputStream outputStream) {
      this.writer = new OutputStreamWriter(outputStream, StandardCharsets.UTF_8);
    }

    private void accept(String line) throws IOException {
      if (line.isEmpty()) {
        // 空行是 SSE 事件分隔符，必须原样写出，否则前端按 \n\n 切分会拿到零个事件。
        writer.write("\n");
        writer.flush();
        finishEvent();
        return;
      }

      writer.write(line);
      writer.write("\n");

      if (line.startsWith("event:")) {
        eventName = line.substring("event:".length()).trim();
      } else if (line.startsWith("data:")) {
        String value = line.substring("data:".length());
        if (value.startsWith(" ")) {
          value = value.substring(1);
        }
        if (data.length() > 0) {
          data.append('\n');
        }
        data.append(value);
      }
    }

    /** 上游最后一个事件可能没有空行结尾，这里补一次收尾。 */
    private void completePending() throws IOException {
      if (eventName != null || data.length() > 0) {
        writer.write("\n");
        writer.flush();
        finishEvent();
      }
    }

    private void finishEvent() {
      String event = eventName == null ? "" : eventName;
      String value = data.toString();

      if ("delta".equals(event)) {
        answer.append(value);
      } else if ("meta".equals(event)) {
        modelName = value.trim();
      } else if ("done".equals(event)) {
        completed = true;
      } else if ("error".equals(event)) {
        errorCode = value.isBlank() ? "ASSISTANT_FAILED" : value.trim();
        completed = true;
      }

      eventName = null;
      data.setLength(0);
    }

    private void writeError(String code) {
      try {
        writer.write("event: error\n");
        writer.write("data: ");
        writer.write(code);
        writer.write("\n\n");
        writer.flush();
      } catch (IOException ignored) {
        // 客户端已断开，没有可恢复的动作。
      }
    }

    private String modelName() {
      return modelName;
    }

    private String errorCode() {
      return errorCode;
    }

    private boolean completed() {
      return completed;
    }

    private String answerOrNull() {
      return answer.length() == 0 ? null : answer.toString();
    }
  }
}
