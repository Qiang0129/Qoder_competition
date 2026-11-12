package com.labelhub.backend.ai;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * AI×人工质量指标的计数立方体查询。
 *
 * <p>本类只负责「取数」：产出 (维度键, AI 决策, 人工裁决, 样本数) 的立方体，
 * 以及出结论窗口内的分桶计数。所有比率与一致判定都在 {@link AiQualityMetrics}，
 * SQL 里不出现第二份口径。
 *
 * <p>样本粒度：一条 annotation 的最新一条已出结论 job + 该 annotation 的最终人工裁决。
 * 多轮复核只算一次，一个 annotation 多条 job 也只算一次。
 */
@Repository
public class AiReviewQualityRepository {

  private final JdbcTemplate jdbcTemplate;

  public AiReviewQualityRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  /**
   * 质量查询的时间窗口、维度过滤与可见范围。
   *
   * <p>别名契约固定：{@code aj}=ai_review_jobs、{@code an}=annotations、{@code a}=assignments、
   * {@code t}=tasks、{@code hr}=外层最终人工裁决、{@code hr2}=最终裁决子查询。
   *
   * <p>两个 scopePredicate 必须由调用方用自己模块的私有过滤器方法生成，只含 long 与硬编码别名，
   * 占位符数恒为 0，禁止传入任何来自请求的字符串。两份都要传：owner 侧要求「最终裁决」
   * 在已分配复核员的裁决里选，只在外层套过滤器会改变样本集合。无范围限制时传 ""。
   *
   * <p>别名适用范围有区别：三个立方体查询外层有 {@code hr} 行，谓词可引用 {@code hr}；
   * {@link #getDecisionWindowCounts} 的分母必须包含未复核样本，外层没有 {@code hr} 行，
   * 其 scopePredicate 只能引用 {@code aj/an/a/t}（如 reviewer 的条目级分派过滤器）。
   *
   * <p>{@code startAt}/{@code endExclusive} 在矩阵查询里作用于 {@code hr.created_at}（评估窗口），
   * 在 {@link #getDecisionWindowCounts} 里作用于 job 出结论时间（出结论窗口）。
   */
  public record QualityFilter(
      LocalDateTime startAt,
      LocalDateTime endExclusive,
      Long ownerId,
      Long reviewerId,
      Long taskId,
      Long ruleId,
      String scopePredicate,
      String scopePredicateHr2) {}

  public record QualityMatrixRecord(String aiDecision, String humanDecision, long count) {}

  public record ReviewerQualityMatrixRecord(
      long reviewerId, String aiDecision, String humanDecision, long count) {}

  public record GroupQualityMatrixRecord(
      String groupKey,
      String groupName,
      String ruleVersion,
      String aiDecision,
      String humanDecision,
      long count) {}

  public record DecisionWindowCountsRecord(
      long decidedTotal, long needHumanTotal, long passTotal, long passReviewed) {}

  /** 评估窗口内的裁决矩阵，最多 3×4=12 行。 */
  public List<QualityMatrixRecord> getQualityMatrix(QualityFilter filter) {
    List<Object> args = new ArrayList<>();
    String sql = cubeSql(filter, "", "", "", args);
    return jdbcTemplate.query(
        sql,
        (rs, rowNum) -> new QualityMatrixRecord(
            rs.getString("ai_decision"),
            rs.getString("human_decision"),
            rs.getLong("sample_count")),
        args.toArray());
  }

  /** 评估窗口内按最终裁决人拆分的裁决矩阵，用于复核员工作量条的一致率。 */
  public List<ReviewerQualityMatrixRecord> getQualityMatrixByReviewer(QualityFilter filter) {
    List<Object> args = new ArrayList<>();
    String sql = cubeSql(
        filter,
        "  hr.reviewer_id AS reviewer_id,\n",
        "",
        "hr.reviewer_id, ",
        args);
    return jdbcTemplate.query(
        sql,
        (rs, rowNum) -> new ReviewerQualityMatrixRecord(
            rs.getLong("reviewer_id"),
            rs.getString("ai_decision"),
            rs.getString("human_decision"),
            rs.getLong("sample_count")),
        args.toArray());
  }

  /**
   * 评估窗口内按规则或任务拆分的裁决矩阵。
   *
   * <p>不在 SQL 里 LIMIT：立方体按「组 × 12 格」展开，行级截断会切掉某些组的格子导致计数错误。
   * 排序与取前 N 由 Service 聚合后完成。
   *
   * @param groupBy 只接受 {@code rule} 或 {@code task}，由 Service 白名单校验后传入
   */
  public List<GroupQualityMatrixRecord> getQualityGroupMatrix(String groupBy, QualityFilter filter) {
    List<Object> args = new ArrayList<>();
    String sql = switch (groupBy) {
      case "rule" -> cubeSql(
          filter,
          """
            aj.rule_id AS group_key,
            r.name AS group_name,
            JSON_UNQUOTE(JSON_EXTRACT(aj.rule_snapshot_json, '$.version')) AS rule_version,
          """,
          "LEFT JOIN ai_review_rules r ON r.id = aj.rule_id\n",
          "aj.rule_id, r.name, JSON_UNQUOTE(JSON_EXTRACT(aj.rule_snapshot_json, '$.version')), ",
          args);
      case "task" -> cubeSql(
          filter,
          """
            t.id AS group_key,
            t.title AS group_name,
            NULL AS rule_version,
          """,
          "",
          "t.id, t.title, ",
          args);
      default -> throw new IllegalArgumentException("unsupported quality groupBy: " + groupBy);
    };
    return jdbcTemplate.query(
        sql,
        (rs, rowNum) -> new GroupQualityMatrixRecord(
            rs.getString("group_key"),
            rs.getString("group_name"),
            rs.getString("rule_version"),
            rs.getString("ai_decision"),
            rs.getString("human_decision"),
            rs.getLong("sample_count")),
        args.toArray());
  }

  /**
   * 出结论窗口内的分桶计数，供 AI 弃权率与 PASS 抽检覆盖率使用。
   *
   * <p>分母必须用 job 出结论时间而不是人工裁决时间，否则「窗口内出结论但还没复核」的 PASS
   * 会被漏掉，覆盖率虚高。{@code passReviewed} 用 EXISTS 而非 join，避免一对多 fan-out。
   */
  public DecisionWindowCountsRecord getDecisionWindowCounts(QualityFilter filter) {
    List<Object> args = new ArrayList<>();
    StringBuilder sql = new StringBuilder("""
        SELECT
          COUNT(*) AS decided_total,
          COALESCE(SUM(CASE WHEN aj.decision = 'NEED_HUMAN_REVIEW' THEN 1 ELSE 0 END), 0) AS need_human_total,
          COALESCE(SUM(CASE WHEN aj.decision = 'PASS' THEN 1 ELSE 0 END), 0) AS pass_total,
          COALESCE(SUM(CASE WHEN aj.decision = 'PASS' AND EXISTS (
            SELECT 1 FROM human_reviews h WHERE h.annotation_id = an.id
        """);
    if (filter.reviewerId() != null) {
      sql.append("      AND h.reviewer_id = ?\n");
    }
    sql.append("""
          ) THEN 1 ELSE 0 END), 0) AS pass_reviewed
        FROM ai_review_jobs aj
        JOIN annotations an ON an.id = aj.annotation_id
        JOIN assignments a ON a.id = an.assignment_id
        JOIN tasks t ON t.id = a.task_id
        WHERE aj.id = (
          SELECT j2.id FROM ai_review_jobs j2
          WHERE j2.annotation_id = an.id
            AND j2.decision IN ('PASS', 'NEED_HUMAN_REVIEW', 'REJECT')
          ORDER BY j2.finished_at DESC, j2.id DESC
          LIMIT 1
        )
          AND aj.decision IN ('PASS', 'NEED_HUMAN_REVIEW', 'REJECT')
          AND COALESCE(aj.finished_at, aj.result_created_at) >= ?
          AND COALESCE(aj.finished_at, aj.result_created_at) < ?
          AND an.status <> 'voided'
          AND a.status <> 'voided'
          AND t.deleted_at IS NULL
        """);
    // EXISTS 里的 reviewerId 占位符出现在窗口占位符之前，参数顺序必须与 SQL 一致。
    if (filter.reviewerId() != null) {
      args.add(filter.reviewerId());
    }
    args.add(Timestamp.valueOf(filter.startAt()));
    args.add(Timestamp.valueOf(filter.endExclusive()));
    sql.append(filter.scopePredicate());
    appendSharedFilters(sql, filter, args);
    return jdbcTemplate.queryForObject(
        sql.toString(),
        (rs, rowNum) -> new DecisionWindowCountsRecord(
            rs.getLong("decided_total"),
            rs.getLong("need_human_total"),
            rs.getLong("pass_total"),
            rs.getLong("pass_reviewed")),
        args.toArray());
  }

  /** 三个立方体查询共用的 FROM / JOIN / WHERE 核心，避免近重复 SQL。 */
  private String cubeSql(
      QualityFilter filter,
      String dimensionSelect,
      String dimensionJoin,
      String dimensionGroupBy,
      List<Object> args) {
    StringBuilder sql = new StringBuilder("SELECT\n")
        .append(dimensionSelect)
        .append("""
              aj.decision AS ai_decision,
              LOWER(hr.decision) AS human_decision,
              COUNT(*) AS sample_count
            FROM ai_review_jobs aj
            JOIN annotations an ON an.id = aj.annotation_id
            JOIN assignments a ON a.id = an.assignment_id
            JOIN tasks t ON t.id = a.task_id
            """)
        .append(dimensionJoin)
        .append("""
            JOIN human_reviews hr ON hr.id = (
              SELECT hr2.id FROM human_reviews hr2
              WHERE hr2.annotation_id = an.id
            """)
        .append(filter.scopePredicateHr2())
        .append("""
              ORDER BY hr2.round_no DESC, hr2.id DESC
              LIMIT 1
            )
            WHERE aj.id = (
              SELECT j2.id FROM ai_review_jobs j2
              WHERE j2.annotation_id = an.id
                AND j2.decision IN ('PASS', 'NEED_HUMAN_REVIEW', 'REJECT')
              ORDER BY j2.finished_at DESC, j2.id DESC
              LIMIT 1
            )
              AND aj.decision IN ('PASS', 'NEED_HUMAN_REVIEW', 'REJECT')
              AND hr.created_at >= ? AND hr.created_at < ?
              AND an.status <> 'voided'
              AND a.status <> 'voided'
              AND t.deleted_at IS NULL
            """);
    args.add(Timestamp.valueOf(filter.startAt()));
    args.add(Timestamp.valueOf(filter.endExclusive()));
    sql.append(filter.scopePredicate());
    if (filter.reviewerId() != null) {
      sql.append("  AND hr.reviewer_id = ?\n");
      args.add(filter.reviewerId());
    }
    appendSharedFilters(sql, filter, args);
    sql.append("GROUP BY ").append(dimensionGroupBy).append("aj.decision, LOWER(hr.decision)\n");
    return sql.toString();
  }

  /** owner / task / rule 三个过滤在两类查询里位置与顺序一致，可共用。 */
  private void appendSharedFilters(StringBuilder sql, QualityFilter filter, List<Object> args) {
    if (filter.ownerId() != null) {
      sql.append("  AND t.owner_id = ?\n");
      args.add(filter.ownerId());
    }
    if (filter.taskId() != null) {
      sql.append("  AND t.id = ?\n");
      args.add(filter.taskId());
    }
    if (filter.ruleId() != null) {
      sql.append("  AND aj.rule_id = ?\n");
      args.add(filter.ruleId());
    }
  }
}