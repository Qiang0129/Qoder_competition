package com.labelhub.backend.annotation;

import com.fasterxml.jackson.databind.node.NullNode;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.task.PageResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
@RequestMapping("/api")
public class AnnotationController {

  private final AnnotationService annotationService;
  private final LabelerAssistantService labelerAssistantService;
  private final LabelerAssistantAgentService labelerAssistantAgentService;
  private final AgentAssistantProperties agentAssistantProperties;
  private final LabelerLlmTriggerService labelerLlmTriggerService;

  public AnnotationController(
      AnnotationService annotationService,
      LabelerAssistantService labelerAssistantService,
      LabelerAssistantAgentService labelerAssistantAgentService,
      AgentAssistantProperties agentAssistantProperties,
      LabelerLlmTriggerService labelerLlmTriggerService) {
    this.annotationService = annotationService;
    this.labelerAssistantService = labelerAssistantService;
    this.labelerAssistantAgentService = labelerAssistantAgentService;
    this.agentAssistantProperties = agentAssistantProperties;
    this.labelerLlmTriggerService = labelerLlmTriggerService;
  }

  @GetMapping("/assignments/{assignmentId}/item")
  public AssignmentItemResponse getAssignmentItem(
      Authentication authentication,
      @PathVariable long assignmentId) {
    return annotationService.getAssignmentItem(authentication, assignmentId);
  }

  @GetMapping("/assignments/{assignmentId}/draft")
  public Object getDraft(
      Authentication authentication,
      @PathVariable long assignmentId) {
    DraftResponse draft = annotationService.getDraft(authentication, assignmentId);
    return draft == null ? NullNode.getInstance() : draft;
  }

  @PutMapping("/assignments/{assignmentId}/draft")
  public DraftResponse saveDraft(
      Authentication authentication,
      @PathVariable long assignmentId,
      @RequestBody(required = false) DraftRequest request) {
    return annotationService.saveDraft(authentication, assignmentId, request);
  }

  @GetMapping("/labeler/drafts")
  public PageResponse<LabelerDraftResponse> listDrafts(
      Authentication authentication,
      @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer pageSize) {
    return annotationService.listDrafts(authentication, page, pageSize);
  }

  @DeleteMapping("/assignments/{assignmentId}/draft")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteDraft(
      Authentication authentication,
      @PathVariable long assignmentId) {
    annotationService.deleteDraft(authentication, assignmentId);
  }

  @PostMapping("/assignments/{assignmentId}/submit")
  public AnnotationResponse submit(
      Authentication authentication,
      @PathVariable long assignmentId,
      @RequestBody(required = false) SubmitAnnotationRequest request) {
    return annotationService.submit(authentication, assignmentId, request);
  }

  @PostMapping("/tasks/{taskId}/assignments/submit")
  public BatchSubmitResponse submitTaskAssignments(
      Authentication authentication,
      @PathVariable long taskId) {
    return annotationService.submitTaskAssignments(authentication, taskId);
  }

  @GetMapping("/tasks/{taskId}/assignments/progress")
  public ResponseEntity<TaskAssignmentProgressResponse> getTaskAssignmentProgress(
      Authentication authentication,
      @PathVariable String taskId) {
    // 将非法路径限定为请求错误，避免通用异常处理把类型转换失败报告为服务器故障。
    if (taskId.length() > 19 || !taskId.matches("[1-9][0-9]*")) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_TASK_ID", "任务编号必须为有效的正整数");
    }
    long parsedTaskId;
    try {
      parsedTaskId = Long.parseLong(taskId);
    } catch (NumberFormatException exception) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_TASK_ID", "任务编号必须为有效的正整数");
    }
    // 完成检查必须读取当前状态，浏览器或中间网关不能复用旧的完成结果。
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(annotationService.getTaskAssignmentProgress(authentication, parsedTaskId));
  }

  @PostMapping("/assignments/{assignmentId}/issues")
  public ReportIssueResponse reportIssue(
      Authentication authentication,
      @PathVariable long assignmentId,
      @RequestBody(required = false) ReportIssueRequest request) {
    return annotationService.reportIssue(authentication, assignmentId, request);
  }

  @PostMapping("/labeler/assignments/{assignmentId}/assistant")
  public ResponseEntity<StreamingResponseBody> askAssistant(
      Authentication authentication,
      @PathVariable long assignmentId,
      @RequestBody(required = false) AssistantAskRequest request) {
    // 默认走 agent_zfr 的 ReAct 链路；关闭开关时仍使用旧实现。
    StreamingResponseBody body = agentAssistantProperties.isEnabled()
        ? labelerAssistantAgentService.stream(authentication, assignmentId, request)
        : labelerAssistantService.stream(authentication, assignmentId, request);

    return ResponseEntity.ok()
        .contentType(MediaType.TEXT_EVENT_STREAM)
        .body(body);
  }

  @PostMapping("/labeler/assignments/{assignmentId}/llm-trigger")
  public ResponseEntity<StreamingResponseBody> runLlmTrigger(
      Authentication authentication,
      @PathVariable long assignmentId,
      @RequestBody(required = false) LlmTriggerRequest request) {
    return ResponseEntity.ok()
        .contentType(MediaType.TEXT_EVENT_STREAM)
        .body(labelerLlmTriggerService.stream(authentication, assignmentId, request));
  }
}
