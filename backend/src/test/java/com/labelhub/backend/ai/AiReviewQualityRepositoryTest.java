package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.labelhub.backend.ai.AiReviewQualityRepository.QualityFilter;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * 立方体查询的 SQL 契约测试。
 *
 * <p>重点不是「SQL 能跑」，而是守住方案 B 的两条底线：
 * SQL 里不出现第二份一致判定口径；样本粒度是「最新已出结论 job + 最终人工裁决」。
 *
 * <p>每个用例用独立 mock，避免组合遍历时的调用次数累积。
 */
class AiReviewQualityRepositoryTest {

  private static final LocalDateTime START = LocalDateTime.of(2026, 10, 13, 0, 0);
  private static final LocalDateTime END = LocalDateTime.of(2026, 11, 12, 0, 0);
  private static final String OWNER_SCOPE =
      "  AND EXISTS (SELECT 1 FROM task_user_allocations tua WHERE tua.user_id = hr.reviewer_id)\n";
  private static final String OWNER_SCOPE_HR2 =
      "  AND EXISTS (SELECT 1 FROM task_user_allocations tua WHERE tua.user_id = hr2.reviewer_id)\n";

  /** 7. 最终裁决子查询按轮次取最后一条，且不是 LEFT JOIN（未复核样本不进评估窗口）。 */
  @Test
  void matrixUsesFinalVerdictSubQueryInsteadOfLeftJoin() {
    String sql = matrixSql(globalFilter());

    assertThat(sql).contains("ORDER BY hr2.round_no DESC, hr2.id DESC");
    assertThat(sql).contains("JOIN human_reviews hr ON hr.id = (");
    assertThat(sql).doesNotContain("LEFT JOIN human_reviews");
  }

  /** 8. 最新 job 子查询按出结论时间取最后一条，白名单含弃权。 */
  @Test
  void matrixUsesLatestDecidedJobAndIncludesAbstention() {
    String sql = matrixSql(globalFilter());

    assertThat(sql).contains("ORDER BY j2.finished_at DESC, j2.id DESC");
    assertThat(sql).contains("j2.decision IN ('PASS', 'NEED_HUMAN_REVIEW', 'REJECT')");
    assertThat(sql).contains("AND aj.decision IN ('PASS', 'NEED_HUMAN_REVIEW', 'REJECT')");
  }

  /** 9. 评估窗口左闭右开，避免跨天重复计数。 */
  @Test
  void evaluationWindowIsHalfOpen() {
    Fixture fixture = Fixture.create();
    stubQuery(fixture);

    fixture.repository().getQualityMatrix(globalFilter());

    Captured captured = fixture.captureQuery();
    assertThat(captured.sql()).contains("AND hr.created_at >= ? AND hr.created_at < ?");
    assertThat(captured.args()).containsExactly(Timestamp.valueOf(START), Timestamp.valueOf(END));
  }

  /** 10. 两份作用域谓词原样拼接，分别落在子查询内与外层 WHERE。 */
  @Test
  void bothScopePredicatesAreInlinedAtTheirOwnPositions() {
    QualityFilter filter = new QualityFilter(START, END, 1L, null, null, null, OWNER_SCOPE, OWNER_SCOPE_HR2);

    String sql = matrixSql(filter);

    assertThat(sql).contains(OWNER_SCOPE);
    assertThat(sql).contains(OWNER_SCOPE_HR2);
    // hr2 谓词必须在最终裁决子查询里，只套外层会改变样本集合。
    int subQueryStart = sql.indexOf("SELECT hr2.id FROM human_reviews hr2");
    int subQueryEnd = sql.indexOf("ORDER BY hr2.round_no DESC");
    assertThat(sql.indexOf(OWNER_SCOPE_HR2)).isBetween(subQueryStart, subQueryEnd);
    assertThat(sql.indexOf(OWNER_SCOPE)).isGreaterThan(subQueryEnd);
  }

  /** 10b. 空谓词不留下多余 AND 或空行，也不改变参数个数。 */
  @Test
  void emptyScopePredicatesLeaveNoDanglingAnd() {
    Fixture fixture = Fixture.create();
    stubQuery(fixture);

    fixture.repository().getQualityMatrix(globalFilter());

    Captured captured = fixture.captureQuery();
    assertThat(captured.sql()).doesNotContain("AND EXISTS");
    assertThat(captured.sql()).doesNotContain("\n\n");
    assertThat(countPlaceholders(captured.sql())).isEqualTo(2);
    assertThat(captured.args()).hasSize(2);
  }

  /** 11. SQL 里绝不出现一致判定，口径只在 AiQualityMetrics。 */
  @Test
  void cubeSqlContainsNoAgreementJudgement() {
    for (String sql : List.of(
        matrixSql(globalFilter()),
        groupSql("rule", globalFilter()),
        groupSql("task", globalFilter()))) {
      assertThat(sql).doesNotContain("LOWER(hr.decision) IN ('approve'");
      assertThat(sql).doesNotContain("CASE WHEN");
      assertThat(sql).doesNotContain("consistent_count");
      assertThat(sql).doesNotContain("matched");
    }
  }

  /** 12. 出结论窗口用 COALESCE，四列齐全，覆盖率分子用 EXISTS 而非 join。 */
  @Test
  void decisionWindowUsesCoalesceAndExistsWithoutReviewer() {
    Captured captured = decisionWindow(globalFilter());

    assertThat(captured.sql()).contains("COALESCE(aj.finished_at, aj.result_created_at) >= ?");
    assertThat(captured.sql()).contains("COALESCE(aj.finished_at, aj.result_created_at) < ?");
    assertThat(captured.sql()).contains("decided_total");
    assertThat(captured.sql()).contains("need_human_total");
    assertThat(captured.sql()).contains("pass_total");
    assertThat(captured.sql()).contains("pass_reviewed");
    assertThat(captured.sql()).contains("AND EXISTS (");
    assertThat(captured.sql()).doesNotContain("JOIN human_reviews");
    assertThat(captured.sql()).doesNotContain("h.reviewer_id = ?");
    assertThat(captured.args()).containsExactly(Timestamp.valueOf(START), Timestamp.valueOf(END));
  }

  /** 12b. reviewerId 非空时 EXISTS 内追加审核员条件，占位符在窗口参数之前。 */
  @Test
  void decisionWindowAddsReviewerInsideExistsBeforeWindowArgs() {
    Captured captured = decisionWindow(new QualityFilter(START, END, null, 4L, null, null, "", ""));

    assertThat(captured.sql()).contains("AND h.reviewer_id = ?");
    assertThat(captured.sql().indexOf("h.reviewer_id = ?"))
        .isLessThan(captured.sql().indexOf("COALESCE(aj.finished_at, aj.result_created_at) >= ?"));
    assertThat(captured.args()).containsExactly(4L, Timestamp.valueOf(START), Timestamp.valueOf(END));
  }

  /** 13. 排除作废与软删，但不排除 revised（人工改过的样本仍要参与口径）。 */
  @Test
  void voidedAndDeletedExcludedButRevisedKept() {
    for (String sql : List.of(matrixSql(globalFilter()), decisionWindow(globalFilter()).sql())) {
      assertThat(sql).contains("AND an.status <> 'voided'");
      assertThat(sql).contains("AND a.status <> 'voided'");
      assertThat(sql).contains("AND t.deleted_at IS NULL");
      assertThat(sql).doesNotContain("an.status <> 'revised'");
    }
  }

  /** 14. 规则分组带规则 join 与快照版本，任务分组不带；两者都不做结果级 LIMIT。 */
  @Test
  void groupQueriesJoinOnlyWhatTheyNeedAndNeverTruncateRows() {
    String ruleSql = groupSql("rule", globalFilter());
    String taskSql = groupSql("task", globalFilter());

    assertThat(ruleSql).contains("LEFT JOIN ai_review_rules r ON r.id = aj.rule_id");
    assertThat(ruleSql).contains("JSON_UNQUOTE(JSON_EXTRACT(aj.rule_snapshot_json, '$.version')) AS rule_version");
    assertThat(taskSql).doesNotContain("ai_review_rules");
    assertThat(taskSql).contains("NULL AS rule_version");

    // 子查询里的 LIMIT 1 是取「最新一条」必需的；结果级截断必须留给 Service。
    for (String sql : List.of(ruleSql, taskSql)) {
      assertThat(sql).doesNotContain("LIMIT ?");
      assertThat(countOccurrences(sql, "LIMIT")).isEqualTo(2);
      assertThat(countOccurrences(sql, "LIMIT 1")).isEqualTo(2);
    }
  }

  /** 14b. 非法 groupBy 直接抛错，不静默回落成某种分组。 */
  @Test
  void unsupportedGroupByFailsFast() {
    assertThatThrownBy(() -> Fixture.create().repository().getQualityGroupMatrix("reviewer", globalFilter()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("reviewer");
  }

  /** 15. 四个维度过滤各自 null 时不追加片段，且任意组合下占位符与参数个数一致。 */
  @Test
  void everyFilterCombinationKeepsPlaceholdersAndArgsAligned() {
    Long[] ids = {null, 7L};
    for (Long ownerId : ids) {
      for (Long reviewerId : ids) {
        for (Long taskId : ids) {
          for (Long ruleId : ids) {
            QualityFilter filter = new QualityFilter(START, END, ownerId, reviewerId, taskId, ruleId, "", "");
            Fixture fixture = Fixture.create();
            stubQuery(fixture);
            fixture.repository().getQualityMatrix(filter);
            Captured captured = fixture.captureQuery();
            String sql = captured.sql();

            assertThat(sql.contains("AND t.owner_id = ?")).isEqualTo(ownerId != null);
            assertThat(sql.contains("AND hr.reviewer_id = ?")).isEqualTo(reviewerId != null);
            assertThat(sql.contains("AND t.id = ?")).isEqualTo(taskId != null);
            assertThat(sql.contains("AND aj.rule_id = ?")).isEqualTo(ruleId != null);
            assertThat(countPlaceholders(sql))
                .as("owner=%s reviewer=%s task=%s rule=%s", ownerId, reviewerId, taskId, ruleId)
                .isEqualTo(captured.args().length);
          }
        }
      }
    }
  }

  /** 15b. 出结论窗口在同样组合下也必须对齐，且 reviewerId 只影响 EXISTS。 */
  @Test
  void decisionWindowFilterCombinationsStayAligned() {
    Long[] ids = {null, 7L};
    for (Long ownerId : ids) {
      for (Long reviewerId : ids) {
        for (Long taskId : ids) {
          for (Long ruleId : ids) {
            QualityFilter filter = new QualityFilter(START, END, ownerId, reviewerId, taskId, ruleId, "", "");
            Captured captured = decisionWindow(filter);

            assertThat(captured.sql().contains("AND h.reviewer_id = ?")).isEqualTo(reviewerId != null);
            assertThat(captured.sql()).doesNotContain("AND hr.reviewer_id = ?");
            assertThat(countPlaceholders(captured.sql())).isEqualTo(captured.args().length);
          }
        }
      }
    }
  }

  /** 按最终裁决人拆分时，维度列与 GROUP BY 都要带上 reviewer_id。 */
  @Test
  void reviewerMatrixGroupsByFinalVerdictReviewer() {
    Fixture fixture = Fixture.create();
    stubQuery(fixture);

    fixture.repository().getQualityMatrixByReviewer(globalFilter());

    String sql = fixture.captureQuery().sql();
    assertThat(sql).contains("hr.reviewer_id AS reviewer_id");
    assertThat(sql).contains("GROUP BY hr.reviewer_id, aj.decision, LOWER(hr.decision)");
  }

  private static QualityFilter globalFilter() {
    return new QualityFilter(START, END, null, null, null, null, "", "");
  }

  private static String matrixSql(QualityFilter filter) {
    Fixture fixture = Fixture.create();
    stubQuery(fixture);
    fixture.repository().getQualityMatrix(filter);
    return fixture.captureQuery().sql();
  }

  private static String groupSql(String groupBy, QualityFilter filter) {
    Fixture fixture = Fixture.create();
    stubQuery(fixture);
    fixture.repository().getQualityGroupMatrix(groupBy, filter);
    return fixture.captureQuery().sql();
  }

  private static Captured decisionWindow(QualityFilter filter) {
    Fixture fixture = Fixture.create();
    when(fixture.jdbc().queryForObject(any(String.class), anyRowMapper(), any(Object[].class)))
        .thenReturn(new AiReviewQualityRepository.DecisionWindowCountsRecord(0, 0, 0, 0));
    fixture.repository().getDecisionWindowCounts(filter);
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
    verify(fixture.jdbc()).queryForObject(sql.capture(), anyRowMapper(), args.capture());
    return new Captured(sql.getValue(), args.getValue());
  }

  private static void stubQuery(Fixture fixture) {
    when(fixture.jdbc().query(any(String.class), anyRowMapper(), any(Object[].class)))
        .thenReturn(List.of());
  }

  /** 显式泛型见证，避免 any(RowMapper.class) 产生 unchecked 警告。 */
  private static <T> RowMapper<T> anyRowMapper() {
    return ArgumentMatchers.any();
  }

  private static int countPlaceholders(String sql) {
    return countOccurrences(sql, "?");
  }

  private static int countOccurrences(String text, String token) {
    int count = 0;
    int index = text.indexOf(token);
    while (index >= 0) {
      count++;
      index = text.indexOf(token, index + token.length());
    }
    return count;
  }

  /** 每个用例独立的 mock + repository，避免 verify 次数累积。 */
  private record Fixture(JdbcTemplate jdbc, AiReviewQualityRepository repository) {

    static Fixture create() {
      JdbcTemplate jdbc = mock(JdbcTemplate.class);
      return new Fixture(jdbc, new AiReviewQualityRepository(jdbc));
    }

    Captured captureQuery() {
      ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
      ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
      verify(jdbc).query(sql.capture(), anyRowMapper(), args.capture());
      return new Captured(sql.getValue(), args.getValue());
    }
  }

  private record Captured(String sql, Object[] args) {}
}
