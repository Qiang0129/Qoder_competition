package com.labelhub.backend.annotation;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.DriverManager;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** 所有夹具只存在于显式隔离数据库的连接临时表中，不接触业务表或正式凭据。 */
@EnabledIfEnvironmentVariable(named = "LABELHUB_ANNOTATION_PROGRESS_TEST_JDBC_URL", matches = ".+")
class AnnotationTaskProgressRepositoryTest {

  private SingleConnectionDataSource dataSource;
  private JdbcTemplate jdbc;
  private AnnotationRepository repository;
  private final ObjectMapper mapper = new ObjectMapper();

  @BeforeEach
  void setUp() throws Exception {
    var connection = DriverManager.getConnection(
        System.getenv("LABELHUB_ANNOTATION_PROGRESS_TEST_JDBC_URL"),
        System.getenv().getOrDefault("LABELHUB_ANNOTATION_PROGRESS_TEST_USERNAME", "root"),
        System.getenv().getOrDefault("LABELHUB_ANNOTATION_PROGRESS_TEST_PASSWORD", ""));
    // 二次核实连接目标，避免误把正式连接串用于即使仅创建临时表的测试。
    assertThat(connection.getCatalog()).isEqualTo("labelhub_progress_test");
    dataSource = new SingleConnectionDataSource(connection, true);
    jdbc = new JdbcTemplate(dataSource);
    repository = new AnnotationRepository(jdbc);
    for (String ddl : List.of(
        "CREATE TEMPORARY TABLE tasks (id BIGINT PRIMARY KEY, deleted_at DATETIME NULL)",
        """
        CREATE TEMPORARY TABLE assignments (
          id BIGINT PRIMARY KEY, task_id BIGINT, labeler_id BIGINT, status VARCHAR(32))
        """,
        "CREATE TEMPORARY TABLE drafts (assignment_id BIGINT PRIMARY KEY, answer_json JSON)",
        """
        CREATE TEMPORARY TABLE annotations (
          id BIGINT PRIMARY KEY, assignment_id BIGINT, revision_no INT,
          status VARCHAR(32), answer_json JSON)
        """)) {
      jdbc.execute(ddl);
    }
    jdbc.update("INSERT INTO tasks(id, deleted_at) VALUES (3,NULL),(4,NOW()),(5,NULL)");
  }

  @AfterEach
  void close() {
    if (dataSource != null) dataSource.destroy();
  }

  @Test
  @DisplayName("查询隔离本人任务并排除作废作业和已删除任务")
  void filtersTaskOwnershipDeletedTasksAndVoidedAssignments() {
    assignment(10, 3, 7, "claimed");
    assignment(11, 3, 8, "claimed");
    assignment(12, 3, 7, "voided");
    assignment(13, 4, 7, "claimed");
    assignment(14, 5, 7, "claimed");

    assertThat(repository.listTaskAssignmentProgress(3, 7))
        .extracting(AnnotationRepository.TaskAssignmentProgressRecord::assignmentId)
        .containsExactly(10L);
    assertThat(repository.listTaskAssignmentProgress(4, 7)).isEmpty();
    assertThat(repository.listTaskAssignmentProgress(99, 7)).isEmpty();
    assertThat(repository.listTaskAssignmentProgress(3, 9)).isEmpty();
  }

  @Test
  @DisplayName("多次修订只取最新有效答案且不重复计算作业")
  void selectsLatestValidRevisionWithoutMultiplyingAssignments() throws Exception {
    assignment(10, 3, 7, "submitted");
    annotation(1, 10, 1, "submitted", "{\"value\":1}");
    annotation(2, 10, 2, "reviewing", "{\"value\":2}");
    annotation(3, 10, 3, "voided", "{\"value\":3}");
    jdbc.update("INSERT INTO drafts(assignment_id,answer_json) VALUES (?,?)", 10, "{\"value\":4}");

    var rows = repository.listTaskAssignmentProgress(3, 7);

    assertThat(rows).hasSize(1);
    assertThat(mapper.readTree(rows.get(0).latestAnswerJson())).isEqualTo(mapper.readTree("{\"value\":2}"));
    assertThat(mapper.readTree(rows.get(0).draftAnswerJson())).isEqualTo(mapper.readTree("{\"value\":4}"));
  }

  @Test
  @DisplayName("修订号优先于记录ID并用ID处理同修订号的历史异常")
  void ordersOfficialAnswersByRevisionThenId() throws Exception {
    assignment(10, 3, 7, "submitted");
    annotation(30, 10, 1, "submitted", "{\"value\":1}");
    annotation(10, 10, 2, "submitted", "{\"value\":2}");
    annotation(11, 10, 2, "submitted", "{\"value\":3}");

    var rows = repository.listTaskAssignmentProgress(3, 7);

    assertThat(rows).hasSize(1);
    assertThat(mapper.readTree(rows.get(0).latestAnswerJson())).isEqualTo(mapper.readTree("{\"value\":3}"));
  }

  @Test
  @DisplayName("没有正式答案的作业仍被保留并按作业ID稳定排序")
  void includesUnsubmittedAssignmentsInStableOrder() {
    assignment(12, 3, 7, "claimed");
    assignment(10, 3, 7, "claimed");
    assignment(11, 3, 7, "accepted");
    annotation(1, 11, 1, "voided", "{}");

    var rows = repository.listTaskAssignmentProgress(3, 7);

    assertThat(rows).extracting(AnnotationRepository.TaskAssignmentProgressRecord::assignmentId)
        .containsExactly(10L, 11L, 12L);
    assertThat(rows).allSatisfy(row -> {
      assertThat(row.latestAnswerJson()).isNull();
      assertThat(row.draftAnswerJson()).isNull();
    });
  }

  @Test
  @DisplayName("读取进度不改变任何作业草稿或正式答案")
  void progressReadDoesNotChangeRows() {
    assignment(10, 3, 7, "returned");
    annotation(1, 10, 1, "returned", "{\"value\":1}");
    jdbc.update("INSERT INTO drafts(assignment_id,answer_json) VALUES (?,?)", 10, "{\"value\":2}");
    var assignmentsBefore = jdbc.queryForList("SELECT * FROM assignments ORDER BY id");
    var draftsBefore = jdbc.queryForList("SELECT * FROM drafts ORDER BY assignment_id");
    var annotationsBefore = jdbc.queryForList("SELECT * FROM annotations ORDER BY id");

    repository.listTaskAssignmentProgress(3, 7);

    assertThat(jdbc.queryForList("SELECT * FROM assignments ORDER BY id")).isEqualTo(assignmentsBefore);
    assertThat(jdbc.queryForList("SELECT * FROM drafts ORDER BY assignment_id")).isEqualTo(draftsBefore);
    assertThat(jdbc.queryForList("SELECT * FROM annotations ORDER BY id")).isEqualTo(annotationsBefore);
  }

  private void assignment(long id, long taskId, long labelerId, String status) {
    jdbc.update("INSERT INTO assignments(id,task_id,labeler_id,status) VALUES (?,?,?,?)",
        id, taskId, labelerId, status);
  }

  private void annotation(long id, long assignmentId, int revision, String status, String answer) {
    jdbc.update("INSERT INTO annotations(id,assignment_id,revision_no,status,answer_json) VALUES (?,?,?,?,?)",
        id, assignmentId, revision, status, answer);
  }
}
