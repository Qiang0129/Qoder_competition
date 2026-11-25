package com.labelhub.backend.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * 可选 MySQL 集成测试，无需新依赖或测试库。
 * 同名 TEMPORARY TABLE 仅在专用连接内遮蔽业务表；关闭连接自动释放，不修改业务数据。
 */
@EnabledIfEnvironmentVariable(named = "LABELHUB_DATASET_TEST_JDBC_URL", matches = ".+")
class DatasetRepositoryTest {

  private SingleConnectionDataSource dataSource;
  private JdbcTemplate jdbc;
  private DatasetRepository repository;

  @BeforeEach
  void setUp() throws Exception {
    var connection = DriverManager.getConnection(
        System.getenv("LABELHUB_DATASET_TEST_JDBC_URL"),
        System.getenv().getOrDefault("LABELHUB_DATASET_TEST_DB_USER", "root"),
        System.getenv().getOrDefault("LABELHUB_DATASET_TEST_DB_PASSWORD", ""));
    dataSource = new SingleConnectionDataSource(connection, true);
    jdbc = new JdbcTemplate(dataSource);
    repository = new DatasetRepository(jdbc);
    for (String ddl : List.of(
        "CREATE TEMPORARY TABLE tasks (id BIGINT PRIMARY KEY, owner_id BIGINT, title VARCHAR(100), deleted_at DATETIME NULL)",
        "CREATE TEMPORARY TABLE files (id BIGINT PRIMARY KEY, created_by BIGINT, filename VARCHAR(100), size BIGINT)",
        """
        CREATE TEMPORARY TABLE datasets (
          id BIGINT PRIMARY KEY, task_id BIGINT NULL, file_id BIGINT, dataset_type VARCHAR(30),
          import_status VARCHAR(30), total_count INT, success_count INT, error_count INT,
          error_summary TEXT NULL, created_at DATETIME, updated_at DATETIME NULL)
        """,
        "CREATE TEMPORARY TABLE items (id BIGINT PRIMARY KEY, dataset_id BIGINT, task_id BIGINT NULL)",
        "CREATE TEMPORARY TABLE task_items (task_id BIGINT, item_id BIGINT)",
        "CREATE TEMPORARY TABLE assignments (id BIGINT PRIMARY KEY, item_id BIGINT, status VARCHAR(20))",
        "CREATE TEMPORARY TABLE annotations (id BIGINT PRIMARY KEY, assignment_id BIGINT, status VARCHAR(20))")) {
      jdbc.execute(ddl);
    }
    jdbc.update("""
        INSERT INTO tasks VALUES
          (3,7,'deleted task',CURRENT_TIMESTAMP), (5,7,'live task',NULL),
          (6,7,'other task',NULL), (8,8,'other owner',NULL)
        """);
    jdbc.update("INSERT INTO files VALUES (1,7,'owned',100),(2,8,'foreign',100)");
    jdbc.update("""
        INSERT INTO datasets VALUES
          (2,3,1,'qa_quality','imported',30,30,0,NULL,CURRENT_TIMESTAMP,NULL),
          (4,5,1,'qa_quality','imported',1,1,0,NULL,CURRENT_TIMESTAMP,NULL),
          (6,NULL,1,'qa_quality','imported',1,1,0,NULL,CURRENT_TIMESTAMP,NULL),
          (7,8,2,'qa_quality','imported',1,1,0,NULL,CURRENT_TIMESTAMP,NULL)
        """);
    jdbc.update("INSERT INTO items VALUES (20,2,3),(40,4,5),(60,6,NULL),(70,7,8)");
    jdbc.update("INSERT INTO task_items VALUES (3,20),(5,40)");
    jdbc.update("INSERT INTO assignments VALUES (1,20,'voided')");
    jdbc.update("INSERT INTO annotations VALUES (1,1,'voided')");
  }

  @AfterEach
  void tearDown() {
    if (dataSource != null) dataSource.destroy();
  }

  @Test
  void deletedTaskIsNotReturnedAsCurrentBindingAndDatasetRemainsVisible() {
    var record = repository.findOwnerDataset(7, 2).orElseThrow();

    assertThat(record.taskId()).isNull();
    assertThat(record.taskTitle()).isNull();
    assertThat(record.successCount()).isEqualTo(30);
    assertThat(repository.listOwnerDatasets(7)).extracting(DatasetRecord::id)
        .containsExactlyInAnyOrder(2L, 4L, 6L);
    assertThat(repository.findOwnerDataset(8, 2)).isEmpty();
    // 展示投影不能偷偷解除原始历史关联。
    assertThat(jdbc.queryForObject("SELECT task_id FROM datasets WHERE id=2", Long.class)).isEqualTo(3L);
  }

  @Test
  void liveAndUnboundDatasetsKeepTheirExpectedBinding() {
    var live = repository.findOwnerDataset(7, 4).orElseThrow();
    assertThat(live.taskId()).isEqualTo(5L);
    assertThat(live.taskTitle()).isEqualTo("live task");
    assertThat(repository.findOwnerDataset(7, 6).orElseThrow().taskId()).isNull();
  }

  @Test
  void onlyOwnedUndeletedTasksCanBeNewBindingTargets() {
    assertThat(repository.taskBelongsToOwner(3, 7)).isFalse();
    assertThat(repository.taskBelongsToOwner(5, 7)).isTrue();
    assertThat(repository.taskBelongsToOwner(8, 7)).isFalse();
    assertThat(repository.taskBelongsToOwner(8, 8)).isTrue();
  }

  @Test
  void selectedItemsProtectDatasetEvenWhenPrimaryTaskWasDeleted() {
    assertThat(repository.countActiveTaskReferences(2)).isZero();
    jdbc.update("INSERT INTO task_items VALUES (6,20)");
    assertThat(repository.countActiveTaskReferences(2)).isEqualTo(1);
    jdbc.update("UPDATE tasks SET deleted_at=CURRENT_TIMESTAMP WHERE id=6");
    assertThat(repository.countActiveTaskReferences(2)).isZero();
  }

  @Test
  void legacyItemBindingAndDirectBindingAlsoProtectDataset() {
    assertThat(repository.countActiveTaskReferences(4)).isEqualTo(1);
    jdbc.update("UPDATE items SET task_id=5 WHERE id=20");
    assertThat(repository.countActiveTaskReferences(2)).isEqualTo(1);
    assertThat(repository.countActiveTaskReferences(6)).isZero();
  }

  @Test
  void voidedHistoryStillCountsForPhysicalDeletionProtection() {
    assertThat(repository.countAssignments(2)).isEqualTo(1);
    assertThat(repository.countAnnotations(2)).isEqualTo(1);
  }

  @Test
  void physicalDeleteStillRequiresDatasetOwnership() {
    assertThat(repository.deleteDataset(8, 6)).isZero();
    assertThat(repository.findOwnerDataset(7, 6)).isPresent();
    assertThat(repository.deleteDataset(7, 6)).isEqualTo(1);
    assertThat(repository.findOwnerDataset(7, 6)).isEmpty();
    assertThat(repository.findOwnerDataset(8, 7)).isPresent();
  }
}
