package com.labelhub.backend.annotation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.ai.AiReviewService;
import com.labelhub.backend.annotation.AnnotationRepository.TaskAssignmentProgressRecord;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.auth.GlobalExceptionHandler;
import com.labelhub.backend.task.TaskDeadlineSettlementService;
import com.labelhub.backend.task.TaskService;
import com.labelhub.backend.workflow.StateMachineService;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 通过真实服务与控制器验证完成计数，不连接数据库或外部模型。 */
class AnnotationTaskProgressTest {

  private AnnotationRepository repository;
  private TaskService taskService;
  private TaskDeadlineSettlementService settlementService;
  private AiReviewService aiReviewService;
  private AnswerValidationService answerValidationService;
  private StateMachineService stateMachineService;
  private AnnotationService service;
  private MockMvc mvc;

  @BeforeEach
  void setUp() {
    repository = mock(AnnotationRepository.class);
    taskService = mock(TaskService.class);
    settlementService = mock(TaskDeadlineSettlementService.class);
    aiReviewService = mock(AiReviewService.class);
    answerValidationService = mock(AnswerValidationService.class);
    stateMachineService = mock(StateMachineService.class);
    service = new AnnotationService(repository, taskService, settlementService, aiReviewService,
        answerValidationService, stateMachineService, new ObjectMapper());
    AnnotationController controller = new AnnotationController(service,
        mock(LabelerAssistantService.class), mock(LabelerAssistantAgentService.class),
        mock(AgentAssistantProperties.class), mock(LabelerLlmTriggerService.class));
    mvc = MockMvcBuilders.standaloneSetup(controller)
        .setControllerAdvice(new GlobalExceptionHandler()).build();
  }

  @AfterEach
  void progressNeverTriggersSettlementClaimingValidationOrWorkflowWrites() {
    // 此查询不进入旧的详情加载路径，也不允许为了计数而创建作业或审核任务。
    verifyNoInteractions(taskService, settlementService, aiReviewService,
        answerValidationService, stateMachineService);
  }

  @Test
  @DisplayName("混合状态只统计正式提交且没有待提交修改的作业")
  void countsOnlyCurrentOfficialAnswers() {
    rows(
        row(10, "submitted", null, "{\"value\":1}"),
        row(11, "claimed", "{\"value\":1}", null),
        row(12, "returned", "{\"value\":1}", "{\"value\":1}"),
        row(13, "accepted", null, "{\"value\":1}"),
        row(14, "submitted", "{\"value\":2}", "{\"value\":1}"));

    TaskAssignmentProgressResponse result = service.getTaskAssignmentProgress(labeler(), 3L);

    assertThat(result).isEqualTo(new TaskAssignmentProgressResponse("3", 5, 2, 3, "11"));
    verify(repository).listTaskAssignmentProgress(3L, 7L);
    verifyNoMoreInteractions(repository);
  }

  @ParameterizedTest(name = "正式状态 {0}")
  @ValueSource(strings = {"submitted", "accepted", " SUBMITTED "})
  @DisplayName("正式答案且没有草稿的题目计入已提交")
  void submittedOrAcceptedWithoutDraftIsComplete(String assignmentStatus) {
    rows(row(10, assignmentStatus, null, "{\"value\":1}"));

    assertThat(service.getTaskAssignmentProgress(labeler(), 3L))
        .isEqualTo(new TaskAssignmentProgressResponse("3", 1, 1, 0, null));
  }

  @ParameterizedTest(name = "待办状态 {0}")
  @ValueSource(strings = {"claimed", "returned", "unknown"})
  @DisplayName("完整草稿和历史提交不能将待办状态伪装成正式完成")
  void completeDraftDoesNotCompleteClaimedOrReturnedAssignment(String assignmentStatus) {
    rows(row(10, assignmentStatus, "{\"value\":1}", "{\"value\":1}"));

    assertThat(service.getTaskAssignmentProgress(labeler(), 3L).pendingCount()).isEqualTo(1);
  }

  @ParameterizedTest(name = "锁定可能状态 {0}")
  @ValueSource(strings = {"submitted", "accepted"})
  @DisplayName("审核通过或截止锁定也不能忽略不同的修改草稿")
  void changedDraftRemainsPendingEvenWhenAssignmentMayBeLocked(String assignmentStatus) {
    rows(row(10, assignmentStatus, "{\"value\":2}", "{\"value\":1}"));

    assertThat(service.getTaskAssignmentProgress(labeler(), 3L))
        .isEqualTo(new TaskAssignmentProgressResponse("3", 1, 0, 1, "10"));
  }

  @Test
  @DisplayName("对象键顺序和排版变化不制造待提交修改")
  void comparesJsonStructureInsteadOfSerialization() {
    rows(row(10, "submitted", "{\"b\":{\"y\":2,\"x\":1},\"a\":[1,2]}",
        "{ \"a\": [1, 2], \"b\": { \"x\": 1, \"y\": 2 } }"));

    assertThat(service.getTaskAssignmentProgress(labeler(), 3L).submittedCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("数组中嵌套对象的键顺序也不制造待提交修改")
  void ignoresNestedObjectKeyOrderWithinArrays() {
    rows(row(10, "accepted", "{\"items\":[{\"text\":\"答案\",\"value\":1},{\"value\":2}]}",
        "{\"items\":[{\"value\":1,\"text\":\"答案\"},{\"value\":2}]}"));

    assertThat(service.getTaskAssignmentProgress(labeler(), 3L))
        .isEqualTo(new TaskAssignmentProgressResponse("3", 1, 1, 0, null));
  }

  @ParameterizedTest(name = "不同草稿值 {0}")
  @ValueSource(strings = {"{\"value\":\"1\"}", "{\"value\":true}", "{\"value\":null}",
      "{}", "{\"value\":[1]}"})
  @DisplayName("值类型变化与字段删除均保留为待提交修改")
  void preservesValueTypeAndMissingFieldDifferences(String draftAnswer) {
    rows(row(10, "submitted", draftAnswer, "{\"value\":1}"));

    assertThat(service.getTaskAssignmentProgress(labeler(), 3L))
        .isEqualTo(new TaskAssignmentProgressResponse("3", 1, 0, 1, "10"));
  }

  @Test
  @DisplayName("数组顺序改变仍然属于真实修改")
  void arrayOrderChangesRemainPending() {
    rows(row(10, "submitted", "{\"value\":[2,1]}", "{\"value\":[1,2]}"));

    assertThat(service.getTaskAssignmentProgress(labeler(), 3L).pendingCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("修改恢复为正式答案后不要求无意义重提")
  void restoredOriginalAnswerIsComplete() {
    rows(row(10, "submitted", "{\"value\":1}", "{\"value\":1}"));

    assertThat(service.getTaskAssignmentProgress(labeler(), 3L).pendingCount()).isZero();
  }

  @Test
  @DisplayName("比较保存的原始答案而不是按当前模板过滤差异")
  void removedOrHiddenFieldChangesRemainPending() {
    rows(row(10, "submitted", "{\"value\":1}", "{\"value\":1,\"oldField\":2}"));

    assertThat(service.getTaskAssignmentProgress(labeler(), 3L).pendingCount()).isEqualTo(1);
  }

  @ParameterizedTest(name = "无效正式答案 {0}")
  @NullAndEmptySource
  @ValueSource(strings = {" ", "null", "[]", "42"})
  @DisplayName("缺少有效正式答案时不能只凭作业状态显示完成")
  void missingOfficialAnswerIsNotComplete(String officialAnswer) {
    rows(row(10, "submitted", null, officialAnswer));

    assertThat(service.getTaskAssignmentProgress(labeler(), 3L).pendingCount()).isEqualTo(1);
  }

  @Test
  @DisplayName("作业编号以字符串保留大整数精度")
  void preservesAssignmentIdPrecision() {
    rows(row(9_007_199_254_740_993L, "returned", null, "{}"));

    assertThat(service.getTaskAssignmentProgress(labeler(), 3L).firstPendingAssignmentId())
        .isEqualTo("9007199254740993");
  }

  @Test
  @DisplayName("没有本人有效作业统一返回不可见而不是零题完成")
  void emptyVisibleAssignmentSetIsNotFound() {
    rows();

    assertThatThrownBy(() -> service.getTaskAssignmentProgress(labeler(), 3L))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
          assertThat(exception.getCode()).isEqualTo("ASSIGNMENT_NOT_FOUND");
        });
  }

  @Test
  @DisplayName("未登录不能查询作业进度")
  void unauthenticatedRequestCannotReadProgress() {
    assertThatThrownBy(() -> service.getTaskAssignmentProgress(null, 3L))
        .isInstanceOfSatisfying(ApiException.class,
            exception -> assertThat(exception.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
    verifyNoInteractions(repository);
  }

  @Test
  @DisplayName("非系统身份的认证对象不能查询作业进度")
  void invalidPrincipalCannotReadProgress() {
    Authentication invalidPrincipal = new TestingAuthenticationToken("anonymousUser", null);

    assertThatThrownBy(() -> service.getTaskAssignmentProgress(invalidPrincipal, 3L))
        .isInstanceOfSatisfying(ApiException.class,
            exception -> assertThat(exception.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
    verifyNoInteractions(repository);
  }

  @Test
  @DisplayName("非标注员不能查询作业进度")
  void ownerRoleDoesNotImplyLabelerAccess() {
    assertThatThrownBy(() -> service.getTaskAssignmentProgress(auth("owner"), 3L))
        .isInstanceOfSatisfying(ApiException.class,
            exception -> assertThat(exception.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
    verifyNoInteractions(repository);
  }

  @Test
  @DisplayName("HTTP进度接口只返回约定字段并禁止缓存")
  void controllerReturnsProgressContractWithNoStore() throws Exception {
    rows(row(10, "submitted", null, "{}"));

    mvc.perform(get("/api/tasks/3/assignments/progress").principal(labeler()))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.length()").value(5))
        .andExpect(jsonPath("$.taskId").value("3"))
        .andExpect(jsonPath("$.total").value(1))
        .andExpect(jsonPath("$.submittedCount").value(1))
        .andExpect(jsonPath("$.pendingCount").value(0))
        .andExpect(jsonPath("$.firstPendingAssignmentId").isEmpty());
  }

  @ParameterizedTest(name = "有效大整数任务编号 {0}")
  @ValueSource(longs = {9_007_199_254_740_993L, Long.MAX_VALUE})
  @DisplayName("HTTP任务与作业编号均以字符串保留大整数精度")
  void controllerPreservesLargeTaskAndAssignmentIds(long largeId) throws Exception {
    when(repository.listTaskAssignmentProgress(largeId, 7L))
        .thenReturn(List.of(row(largeId, "claimed", null, null)));

    mvc.perform(get("/api/tasks/{taskId}/assignments/progress", largeId).principal(labeler()))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.taskId").value(Long.toString(largeId)))
        .andExpect(jsonPath("$.firstPendingAssignmentId").value(Long.toString(largeId)));
    verify(repository).listTaskAssignmentProgress(largeId, 7L);
    verifyNoMoreInteractions(repository);
  }

  @ParameterizedTest(name = "非法任务编号 {0}")
  @ValueSource(strings = {"abc", "1.5", "-1", "0", "01", "9223372036854775808",
      "999999999999999999999999999999"})
  @DisplayName("HTTP非法任务编号返回400且不进入数据查询")
  void controllerRejectsInvalidTaskIdsBeforeQuery(String taskId) throws Exception {
    mvc.perform(get("/api/tasks/{taskId}/assignments/progress", taskId).principal(labeler()))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("INVALID_TASK_ID"));
    verifyNoInteractions(repository);
  }

  @Test
  @DisplayName("查询账号只取当前身份且不能被请求参数替换")
  void controllerUsesCurrentPrincipalDespiteForeignLabelerParameter() throws Exception {
    Authentication anotherLabeler = new TestingAuthenticationToken(
        new AuthenticatedUser(8L, "另一测试账号", "另一标注员", List.of("labeler"), List.of()), null);
    when(repository.listTaskAssignmentProgress(3L, 8L))
        .thenReturn(List.of(row(99, "returned", null, "{}")));

    mvc.perform(get("/api/tasks/3/assignments/progress")
            .queryParam("labelerId", "7").principal(anotherLabeler))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(1))
        .andExpect(jsonPath("$.submittedCount").value(0))
        .andExpect(jsonPath("$.firstPendingAssignmentId").value("99"));
    verify(repository).listTaskAssignmentProgress(3L, 8L);
    verifyNoMoreInteractions(repository);
  }

  @Test
  @DisplayName("HTTP未登录请求返回401")
  void controllerRejectsUnauthenticatedRequest() throws Exception {
    mvc.perform(get("/api/tasks/3/assignments/progress"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    verifyNoInteractions(repository);
  }

  @Test
  @DisplayName("HTTP非标注员请求返回403")
  void controllerRejectsNonLabeler() throws Exception {
    mvc.perform(get("/api/tasks/3/assignments/progress").principal(auth("owner")))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    verifyNoInteractions(repository);
  }

  @Test
  @DisplayName("HTTP无本人作业请求返回统一404")
  void controllerDoesNotRevealForeignOrMissingTask() throws Exception {
    rows();

    mvc.perform(get("/api/tasks/3/assignments/progress").principal(labeler()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("ASSIGNMENT_NOT_FOUND"));
  }

  private void rows(TaskAssignmentProgressRecord... records) {
    when(repository.listTaskAssignmentProgress(3L, 7L)).thenReturn(List.of(records));
  }

  private static TaskAssignmentProgressRecord row(
      long id, String assignmentStatus, String draft, String officialAnswer) {
    return new TaskAssignmentProgressRecord(id, assignmentStatus, draft, officialAnswer);
  }

  private static Authentication labeler() {
    return auth("labeler");
  }

  private static Authentication auth(String role) {
    return new TestingAuthenticationToken(
        new AuthenticatedUser(7L, "进度测试账号", "测试标注员", List.of(role), List.of()), null);
  }
}
