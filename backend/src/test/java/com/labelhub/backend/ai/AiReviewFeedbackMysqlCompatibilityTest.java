package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.DriverManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** 可选真实 MySQL 只读验证：执行完整列表 SQL，核对 JDBC 对 DECIMAL 的响应映射。 */
@EnabledIfEnvironmentVariable(named = "LABELHUB_AI_REVIEW_TEST_JDBC_URL", matches = ".+")
class AiReviewFeedbackMysqlCompatibilityTest {

  private SingleConnectionDataSource dataSource;
  private JdbcTemplate jdbc;
  private AiReviewFeedbackRepository repository;

  @BeforeEach
  void setUp() throws Exception {
    var connection = DriverManager.getConnection(
        System.getenv("LABELHUB_AI_REVIEW_TEST_JDBC_URL"),
        System.getenv().getOrDefault("LABELHUB_AI_REVIEW_TEST_DB_USER", "root"),
        System.getenv().getOrDefault("LABELHUB_AI_REVIEW_TEST_DB_PASSWORD", ""));
    connection.setReadOnly(true);
    dataSource = new SingleConnectionDataSource(connection, true);
    jdbc = new JdbcTemplate(dataSource);
    repository = new AiReviewFeedbackRepository(jdbc);
  }

  @AfterEach
  void tearDown() {
    if (dataSource != null) dataSource.destroy();
  }

  @ParameterizedTest
  @ValueSource(strings = {"all", "training", "gold", "excluded"})
  void listsFrozenScoresOnMysqlWithoutWritingBusinessData(String role) {
    String filter = "all".equals(role) ? null : role;
    var samples = repository.listSamples(null, null, filter, 20, 0);

    assertThat(samples).hasSizeLessThanOrEqualTo(20);
    if (filter != null) {
      assertThat(samples).allSatisfy(sample -> assertThat(sample.datasetRole()).isEqualTo(filter));
    }
    for (var sample : samples) {
      String frozenScore = jdbc.queryForObject("""
          SELECT JSON_UNQUOTE(JSON_EXTRACT(ai_result_snapshot_json, '$.totalScore'))
          FROM ai_review_feedback_samples WHERE id = ?
          """, String.class, sample.id());
      if (frozenScore == null) {
        assertThat(sample.aiTotalScore()).isNull();
      } else if (!"null".equals(frozenScore)) {
        double expected = new BigDecimal(frozenScore).setScale(4, RoundingMode.HALF_UP).doubleValue();
        assertThat(sample.aiTotalScore()).isEqualTo(expected);
      }
    }
  }
}
