package com.labelhub.backend.ai;

import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class AiReviewRepository {

  private final JdbcTemplate jdbcTemplate;

  public AiReviewRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public long createRule(
      String name,
      Long scopeTaskId,
      String promptTemplate,
      String dimensionsJson,
      double passThreshold,
      double needHumanThreshold,
      int maxRetry,
      int retryBackoffSec,
      String status,
      long createdBy) {
    KeyHolder keyHolder = new GeneratedKeyHolder();
    jdbcTemplate.update(connection -> {
      var statement = connection.prepareStatement(
          """
          INSERT INTO ai_review_rules
            (name, scope_task_id, prompt_template, dimensions_json, pass_threshold,
             need_human_threshold, max_retry, retry_backoff_sec, status, created_by)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
          """,
          Statement.RETURN_GENERATED_KEYS);
      statement.setString(1, name);
      if (scopeTaskId == null) {
        statement.setNull(2, Types.BIGINT);
      } else {
        statement.setLong(2, scopeTaskId);
      }
      statement.setString(3, promptTemplate);
      statement.setString(4, dimensionsJson);
      statement.setDouble(5, passThreshold);
      statement.setDouble(6, needHumanThreshold);
      statement.setInt(7, maxRetry);
      statement.setInt(8, retryBackoffSec);
      statement.setString(9, status);
      statement.setLong(10, createdBy);
      return statement;
    }, keyHolder);
    Number key = keyHolder.getKey();
    if (key == null) {
      throw new IllegalStateException("failed to create ai review rule");
    }
    return key.longValue();
  }

  public int updateRule(
      long ruleId,
      String name,
      Long scopeTaskId,
      String promptTemplate,
      String dimensionsJson,
      double passThreshold,
      double needHumanThreshold,
      int maxRetry,
      int retryBackoffSec,
      String status) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_rules
        SET name = ?,
            scope_task_id = ?,
            prompt_template = ?,
            dimensions_json = ?,
            pass_threshold = ?,
            need_human_threshold = ?,
            max_retry = ?,
            retry_backoff_sec = ?,
            status = ?,
            version = version + 1,
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ? AND deleted_at IS NULL
        """,
        name,
        scopeTaskId,
        promptTemplate,
        dimensionsJson,
        passThreshold,
        needHumanThreshold,
        maxRetry,
        retryBackoffSec,
        status,
        ruleId);
  }

  public int toggleRule(long ruleId, String status) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_rules
        SET status = ?,
            version = version + 1,
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ? AND deleted_at IS NULL
        """,
        status,
        ruleId);
  }

  public int deleteRule(long ruleId) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_rules
        SET deleted_at = COALESCE(deleted_at, CURRENT_TIMESTAMP),
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ? AND deleted_at IS NULL
        """,
        ruleId);
  }

  public void insertRuleVersion(
      long ruleId,
      int version,
      String name,
      Long scopeTaskId,
      String promptTemplate,
      String dimensionsJson,
      double passThreshold,
      double needHumanThreshold,
      int maxRetry,
      int retryBackoffSec,
      String status,
      Long createdBy,
      String changeReason) {
    jdbcTemplate.update(
        """
        INSERT INTO ai_review_rule_versions
          (rule_id, version, name, scope_task_id, prompt_template, dimensions_json,
           pass_threshold, need_human_threshold, max_retry, retry_backoff_sec,
           status, created_by, change_reason)
        VALUES (?, ?, ?, ?, ?, CAST(? AS JSON), ?, ?, ?, ?, ?, ?, ?)
        """,
        ruleId,
        version,
        name,
        scopeTaskId,
        promptTemplate,
        dimensionsJson,
        passThreshold,
        needHumanThreshold,
        maxRetry,
        retryBackoffSec,
        status,
        createdBy,
        changeReason);
  }

  public void recordOptimization(long ruleId, int version, long taskId, int baselineVersion,
      String explanation, String screeningJson) {
    jdbcTemplate.update(
        """
        INSERT INTO ai_review_optimizations
          (rule_id, rule_version, task_id, baseline_version, explanation, screening_json)
        VALUES (?, ?, ?, ?, ?, CAST(? AS JSON))
        """,
        ruleId, version, taskId, baselineVersion, explanation, screeningJson);
  }

  public Optional<OptimizationRecord> findOptimization(long ruleId, int version) {
    return jdbcTemplate.query(
        """
        SELECT o.task_id, o.baseline_version, o.explanation, CAST(o.screening_json AS CHAR) AS screening_json,
               b.prompt_template AS baseline_prompt,
               (SELECT MAX(e.id) FROM ai_review_eval_runs e
                WHERE e.rule_id = o.rule_id AND e.baseline_version = o.baseline_version
                  AND e.candidate_version = o.rule_version AND e.task_id = o.task_id
                  AND JSON_UNQUOTE(JSON_EXTRACT(e.evaluation_context_json, '$.datasetVersion')) = 'gold-eval-v1'
               ) AS evaluation_run_id
        FROM ai_review_optimizations o
        JOIN ai_review_rule_versions b ON b.rule_id = o.rule_id AND b.version = o.baseline_version
        WHERE o.rule_id = ? AND o.rule_version = ?
        """,
        (rs, index) -> new OptimizationRecord(
            rs.getLong("task_id"), rs.getInt("baseline_version"), rs.getString("baseline_prompt"),
            rs.getString("explanation"), rs.getString("screening_json"), rs.getString("evaluation_run_id")),
        ruleId, version).stream().findFirst();
  }

  public record OptimizationRecord(long taskId, int baselineVersion, String baselinePrompt,
      String explanation, String screeningJson, String evaluationRunId) {}

  public void recordOptimizationSource(long ruleId, int version, long itemId, long sampleId) {
    jdbcTemplate.update(
        """
        INSERT INTO ai_review_optimization_sources (rule_id, rule_version, item_id, sample_id)
        VALUES (?, ?, ?, ?)
        """,
        ruleId, version, itemId, sampleId);
  }

  public List<Long> listOptimizationItemIds(long ruleId, int version) {
    return jdbcTemplate.queryForList(
        """
        SELECT DISTINCT item_id FROM ai_review_optimization_sources
        WHERE rule_id = ? AND rule_version <= ?
        """,
        Long.class, ruleId, version);
  }

  public boolean hasGoldForItem(long itemId) {
    return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
        "SELECT EXISTS (SELECT 1 FROM ai_review_feedback_samples WHERE item_id = ? AND dataset_role = 'gold')",
        Boolean.class, itemId));
  }

  public List<AiReviewRuleVersionRecord> listRuleVersions(long ruleId) {
    return jdbcTemplate.query(
        """
        SELECT
          v.rule_id,
          v.version,
          v.name,
          v.scope_task_id,
          v.prompt_template,
          CAST(v.dimensions_json AS CHAR) AS dimensions_json,
          v.pass_threshold,
          v.need_human_threshold,
          v.max_retry,
          v.retry_backoff_sec,
          v.status,
          u.name AS changed_by_name,
          v.change_reason,
          v.created_at
        FROM ai_review_rule_versions v
        LEFT JOIN users u ON u.id = v.created_by
        WHERE v.rule_id = ?
        ORDER BY v.version DESC
        """,
        this::mapRuleVersion,
        ruleId);
  }

  public Optional<AiReviewRuleVersionRecord> findRuleVersion(long ruleId, int version) {
    return jdbcTemplate.query(
        """
        SELECT
          v.rule_id,
          v.version,
          v.name,
          v.scope_task_id,
          v.prompt_template,
          CAST(v.dimensions_json AS CHAR) AS dimensions_json,
          v.pass_threshold,
          v.need_human_threshold,
          v.max_retry,
          v.retry_backoff_sec,
          v.status,
          u.name AS changed_by_name,
          v.change_reason,
          v.created_at
        FROM ai_review_rule_versions v
        LEFT JOIN users u ON u.id = v.created_by
        WHERE v.rule_id = ? AND v.version = ?
        """,
        this::mapRuleVersion,
        ruleId,
        version)
        .stream()
        .findFirst();
  }

  private AiReviewRuleVersionRecord mapRuleVersion(
      java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
    return new AiReviewRuleVersionRecord(
        rs.getLong("rule_id"),
        rs.getInt("version"),
        rs.getString("name"),
        toLong(rs.getObject("scope_task_id")),
        rs.getString("prompt_template"),
        rs.getString("dimensions_json"),
        toDouble(rs.getObject("pass_threshold")),
        toDouble(rs.getObject("need_human_threshold")),
        rs.getInt("max_retry"),
        rs.getInt("retry_backoff_sec"),
        rs.getString("status"),
        rs.getString("changed_by_name"),
        rs.getString("change_reason"),
        toLocalDateTime(rs.getTimestamp("created_at")));
  }

  public Optional<AiReviewRuleRecord> findRule(long ruleId) {
    return queryRules("WHERE r.id = ? AND r.deleted_at IS NULL", List.of(ruleId), "")
        .stream()
        .findFirst();
  }

  /**
   * 生产解析：已发布规则按不可变版本历史还原，避免读取仍在编辑的草稿内容。
   * 只有 published_version 指向的历史版本参与运行，草稿字段不作为生产依据。
   */
  public Optional<AiReviewRuleRecord> findEnabledRule(long ruleId) {
    return queryPublishedRules(
        "WHERE r.id = ? AND r.status = 'enabled' AND r.deleted_at IS NULL",
        List.of(ruleId),
        "")
        .stream()
        .findFirst();
  }

  public Optional<AiReviewRuleRecord> findDefaultEnabledRule(Long taskId) {
    List<Object> args = new ArrayList<>();
    String where;
    if (taskId == null) {
      where = "WHERE r.status = 'enabled' AND r.deleted_at IS NULL";
    } else {
      where = """
          WHERE r.status = 'enabled'
            AND r.deleted_at IS NULL
            AND (v.scope_task_id = ? OR v.scope_task_id IS NULL)
          """;
      args.add(taskId);
    }
    return queryPublishedRules(
        where,
        args,
        "ORDER BY CASE WHEN v.scope_task_id IS NULL THEN 1 ELSE 0 END, r.updated_at DESC, r.id DESC LIMIT 1")
        .stream()
        .findFirst();
  }

  /** 在事务内锁定规则行，避免并发的发布/编辑/切换串行化。 */
  public Optional<AiReviewRuleRecord> lockRule(long ruleId) {
    List<Long> ids = jdbcTemplate.query(
        "SELECT id FROM ai_review_rules WHERE id = ? AND deleted_at IS NULL FOR UPDATE",
        (rs, rowNum) -> rs.getLong("id"),
        ruleId);
    if (ids.isEmpty()) {
      return Optional.empty();
    }
    return findRule(ruleId);
  }

  /** 原子移动发布指针并启用；只改指针/状态，不改草稿内容。 */
  public int publishRule(long ruleId, int publishedVersion) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_rules
        SET published_version = ?,
            status = 'enabled',
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ? AND deleted_at IS NULL
        """,
        publishedVersion,
        ruleId);
  }

  public List<AiReviewRuleRecord> listRules(String status, Long taskId, int limit, int offset) {
    List<Object> args = new ArrayList<>();
    String where = "WHERE r.deleted_at IS NULL";
    if (status != null && !status.isBlank()) {
      where += " AND r.status = ?";
      args.add(status);
    }
    if (taskId != null) {
      where += " AND r.scope_task_id = ?";
      args.add(taskId);
    }
    args.add(limit);
    args.add(offset);
    return queryRules(where, args, "ORDER BY r.updated_at DESC, r.id DESC LIMIT ? OFFSET ?");
  }

  public long countRules(String status, Long taskId) {
    List<Object> args = new ArrayList<>();
    String where = "WHERE deleted_at IS NULL";
    if (status != null && !status.isBlank()) {
      where += " AND status = ?";
      args.add(status);
    }
    if (taskId != null) {
      where += " AND scope_task_id = ?";
      args.add(taskId);
    }
    Long count = jdbcTemplate.queryForObject(
        "SELECT COUNT(*) FROM ai_review_rules " + where,
        Long.class,
        args.toArray());
    return count == null ? 0L : count;
  }

  public Optional<AiReviewJobRecord> findNextPendingJob() {
    // 老 Agent 只能领取上下文尚未冻结的任务；已冻结的任务必须由声明支持上下文的 Agent 复检。
    return queryJobs(
        """
        WHERE aj.status = 'pending'
          AND aj.available_at <= CURRENT_TIMESTAMP
          AND aj.context_snapshot_json IS NULL
          AND an.status <> 'voided'
          AND a.status <> 'voided'
          AND t.deleted_at IS NULL
        """,
        List.of(),
        "ORDER BY aj.available_at ASC, aj.id ASC LIMIT 1 FOR UPDATE SKIP LOCKED")
        .stream()
        .findFirst();
  }

  /** 声明支持上下文的 Agent：无论任务是否已冻结上下文都可领取，冻结值在领取事务里复用。 */
  public Optional<AiReviewJobRecord> findNextPendingJobWithContext() {
    return queryJobs(
        """
        WHERE aj.status = 'pending'
          AND aj.available_at <= CURRENT_TIMESTAMP
          AND an.status <> 'voided'
          AND a.status <> 'voided'
          AND t.deleted_at IS NULL
        """,
        List.of(),
        "ORDER BY aj.available_at ASC, aj.id ASC LIMIT 1 FOR UPDATE SKIP LOCKED")
        .stream()
        .findFirst();
  }

  /**
   * 扫描租约已过期的 running 任务，供回收器逐条处理。
   * 这里只取候选，不加锁；真正的行锁在每条独立事务里由 lockExpiredLeaseJob 获取。
   * 只匹配显式设置过租约的任务，未开启心跳的旧持有者不受影响。
   */
  public List<AiReviewJobRecord> findExpiredLeaseJobs(int limit) {
    return queryJobs(
        """
        WHERE aj.status = 'running'
          AND aj.lease_expires_at IS NOT NULL
          AND aj.lease_expires_at < CURRENT_TIMESTAMP
        """,
        List.of(limit),
        "ORDER BY aj.lease_expires_at ASC, aj.id ASC LIMIT ?");
  }

  /** 在事务内锁定并复核租约确实过期，过期判定以数据库时钟为准。 */
  public Optional<AiReviewJobRecord> lockExpiredLeaseJob(long jobId) {
    return queryJobs(
        """
        WHERE aj.id = ?
          AND aj.status = 'running'
          AND aj.lease_expires_at IS NOT NULL
          AND aj.lease_expires_at < CURRENT_TIMESTAMP
        """,
        List.of(jobId),
        "FOR UPDATE")
        .stream()
        .findFirst();
  }

  public Optional<AiReviewJobRecord> lockJob(long jobId) {
    return queryJobs("WHERE aj.id = ?", List.of(jobId), "FOR UPDATE").stream().findFirst();
  }

  public Optional<AiReviewJobRecord> findJob(long jobId) {
    return queryJobs("WHERE aj.id = ?", List.of(jobId), "").stream().findFirst();
  }

  public int deleteJob(long jobId) {
    return jdbcTemplate.update("DELETE FROM ai_review_jobs WHERE id = ?", jobId);
  }

  public Optional<AiReviewJobPayloadRecord> findJobPayload(long jobId) {
    return jdbcTemplate.query(
        """
        SELECT
          aj.id AS job_id,
          aj.annotation_id,
          t.id AS task_id,
          a.item_id,
          t.title AS task_title,
          CAST(i.raw_payload AS CHAR) AS raw_payload_json,
          i.media_type,
          i.media_url,
          i.content_markdown,
          CAST(an.answer_json AS CHAR) AS answer_json,
          CAST(an.schema_snapshot_json AS CHAR) AS schema_snapshot_json,
          CAST(aj.rule_snapshot_json AS CHAR) AS rule_snapshot_json,
          CAST(aj.context_snapshot_json AS CHAR) AS context_snapshot_json
        FROM ai_review_jobs aj
        JOIN annotations an ON an.id = aj.annotation_id
        JOIN assignments a ON a.id = an.assignment_id
        JOIN tasks t ON t.id = a.task_id
        JOIN items i ON i.id = a.item_id
        WHERE aj.id = ?
        """,
        (rs, rowNum) -> new AiReviewJobPayloadRecord(
            rs.getLong("job_id"),
            rs.getLong("annotation_id"),
            rs.getLong("task_id"),
            rs.getLong("item_id"),
            rs.getString("task_title"),
            rs.getString("raw_payload_json"),
            rs.getString("media_type"),
            rs.getString("media_url"),
            rs.getString("content_markdown"),
            rs.getString("answer_json"),
            rs.getString("schema_snapshot_json"),
            rs.getString("rule_snapshot_json"),
            rs.getString("context_snapshot_json")),
        jobId)
        .stream()
        .findFirst();
  }

  /**
   * 置为 running 并按需设置租约。
   *
   * @param leaseSeconds 为 null 表示持有者不支持心跳，租约留空，回收器会跳过该任务
   */
  public int markRunning(long jobId, String runToken, Integer leaseSeconds) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_jobs
        SET status = 'running',
            run_token = ?,
            cancel_reason = NULL,
            error_summary = NULL,
            started_at = CURRENT_TIMESTAMP,
            finished_at = NULL,
            lease_expires_at = IF(? IS NULL, NULL, DATE_ADD(CURRENT_TIMESTAMP, INTERVAL ? SECOND)),
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ?
        """,
        runToken,
        leaseSeconds,
        leaseSeconds,
        jobId);
  }

  /** 心跳续租。只对 running 生效，避免把已回收的任务重新续上租约。 */
  public int renewLease(long jobId, int leaseSeconds) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_jobs
        SET lease_expires_at = DATE_ADD(CURRENT_TIMESTAMP, INTERVAL ? SECOND),
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ? AND status = 'running'
        """,
        leaseSeconds,
        jobId);
  }

  /** 首次领取时冻结 few-shot 上下文；重试领取复用已冻结值，不再重算。 */
  public int freezeJobContextSnapshot(long jobId, String contextSnapshotJson) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_jobs
        SET context_snapshot_json = CAST(? AS JSON),
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ?
        """,
        contextSnapshotJson,
        jobId);
  }

  public int markSucceeded(long jobId) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_jobs
        SET status = 'succeeded',
            finished_at = CURRENT_TIMESTAMP,
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ?
        """,
        jobId);
  }

  public int markFailed(long jobId, String errorSummary) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_jobs
        SET status = 'failed',
            error_summary = ?,
            finished_at = CURRENT_TIMESTAMP,
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ?
        """,
        errorSummary,
        jobId);
  }

  public int retry(long jobId, int backoffSec) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_jobs
        SET status = 'pending',
            retry_count = retry_count + 1,
            run_token = NULL,
            lease_expires_at = NULL,
            error_summary = NULL,
            cancel_reason = NULL,
            available_at = DATE_ADD(CURRENT_TIMESTAMP, INTERVAL ? SECOND),
            started_at = NULL,
            finished_at = NULL,
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ?
        """,
        backoffSec,
        jobId);
  }

  /** 批量重试给一次完整重试预算，因此重置 retry_count（单条 retry 保持原有递增语义）。 */
  public int retryFailedJob(long jobId) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_jobs
        SET status = 'pending',
            retry_count = 0,
            run_token = NULL,
            lease_expires_at = NULL,
            error_summary = NULL,
            cancel_reason = NULL,
            available_at = CURRENT_TIMESTAMP,
            started_at = NULL,
            finished_at = NULL,
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ? AND status = 'failed'
        """,
        jobId);
  }

  public Optional<BatchTaskContextRecord> findBatchTaskContext(long taskId) {
    return jdbcTemplate.query(
        """
        SELECT
          id,
          status,
          JSON_UNQUOTE(JSON_EXTRACT(reward_rule, '$.aiReviewRuleId')) AS ai_review_rule_id
        FROM tasks
        WHERE id = ? AND deleted_at IS NULL
        """,
        (rs, rowNum) -> new BatchTaskContextRecord(
            rs.getLong("id"),
            rs.getString("status"),
            toNullableLong(rs.getString("ai_review_rule_id"))),
        taskId)
        .stream()
        .findFirst();
  }

  public List<BatchCandidateRecord> listBatchCandidates(long taskId, int limit) {
    return jdbcTemplate.query(
        """
        SELECT
          an.id AS annotation_id,
          an.schema_version_id,
          an.status AS annotation_status,
          EXISTS (
            SELECT 1 FROM human_reviews hr WHERE hr.annotation_id = an.id
          ) AS has_human_review,
          aj.id AS job_id,
          aj.status AS job_status,
          COUNT(*) OVER() AS eligible_total
        FROM assignments a
        JOIN annotations an ON an.id = (
          SELECT latest.id
          FROM annotations latest
          WHERE latest.assignment_id = a.id
            AND latest.status <> 'voided'
          ORDER BY latest.revision_no DESC, latest.id DESC
          LIMIT 1
        )
        LEFT JOIN ai_review_jobs aj ON aj.id = (
          SELECT j.id
          FROM ai_review_jobs j
          WHERE j.annotation_id = an.id
          ORDER BY j.id DESC
          LIMIT 1
        )
        WHERE a.task_id = ?
          AND a.status <> 'voided'
          AND (aj.id IS NULL OR aj.status = 'failed')
        ORDER BY
          CASE WHEN aj.id IS NULL THEN 0 ELSE 1 END,
          an.id
        LIMIT ?
        """,
        (rs, rowNum) -> new BatchCandidateRecord(
            rs.getLong("annotation_id"),
            rs.getLong("schema_version_id"),
            rs.getString("annotation_status"),
            rs.getBoolean("has_human_review"),
            toLong(rs.getObject("job_id")),
            rs.getString("job_status"),
            rs.getLong("eligible_total")),
        taskId,
        limit);
  }

  public int cancelRunning(long jobId, String reason) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_jobs
        SET status = 'pending',
            run_token = NULL,
            lease_expires_at = NULL,
            cancel_reason = ?,
            error_summary = NULL,
            available_at = CURRENT_TIMESTAMP,
            started_at = NULL,
            finished_at = NULL,
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ?
        """,
        reason,
        jobId);
  }

  /**
   * 租约过期回收：任务回到 pending 重新排队，但不消耗 retry_count。
   * 进程崩溃属于基础设施故障，不应占用模型失败的重试预算，改由 reclaim_count 单独限流。
   */
  public int reclaim(long jobId) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_jobs
        SET status = 'pending',
            run_token = NULL,
            lease_expires_at = NULL,
            reclaim_count = reclaim_count + 1,
            error_summary = NULL,
            cancel_reason = NULL,
            available_at = CURRENT_TIMESTAMP,
            started_at = NULL,
            finished_at = NULL,
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ?
        """,
        jobId);
  }

  public void createResult(
      long jobId,
      String scoresJson,
      Double totalScore,
      String decision,
      String comment,
      String riskFlagsJson,
      String evidenceJson,
      String fieldIssuesJson,
      String promptSnapshot,
      String responseJson,
      String modelName,
      Integer latencyMs,
      Integer inputTokens,
      Integer outputTokens,
      Integer totalTokens,
      String executionSnapshotJson) {
    jdbcTemplate.update(
        """
        UPDATE ai_review_jobs
        SET scores_json = ?,
            total_score = ?,
            decision = ?,
            comment = ?,
            risk_flags_json = ?,
            evidence_json = ?,
            field_issues_json = ?,
            prompt_snapshot = ?,
            response_json = ?,
            model_name = ?,
            latency_ms = ?,
            input_tokens = ?,
            output_tokens = ?,
            total_tokens = ?,
            execution_snapshot_json = CAST(? AS JSON),
            result_created_at = COALESCE(result_created_at, CURRENT_TIMESTAMP),
            updated_at = CURRENT_TIMESTAMP
        WHERE id = ?
        """,
        scoresJson,
        totalScore,
        decision,
        comment,
        riskFlagsJson,
        evidenceJson,
        fieldIssuesJson,
        promptSnapshot,
        responseJson,
        modelName,
        latencyMs,
        inputTokens,
        outputTokens,
        totalTokens,
        executionSnapshotJson,
        jobId);
  }

  public int updateAnnotationStatus(long annotationId, String status) {
    return jdbcTemplate.update(
        "UPDATE annotations SET status = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ? AND status <> 'voided'",
        status,
        annotationId);
  }

  /**
   * 仅当 annotation 仍处于预期状态时才迁移，避免已人工终态被 AI 完成/失败事件拉回队列。
   */
  public int updateAnnotationStatusIfCurrent(
      long annotationId,
      String expectedStatus,
      String newStatus) {
    return jdbcTemplate.update(
        """
        UPDATE annotations
        SET status = ?, updated_at = CURRENT_TIMESTAMP
        WHERE id = ? AND status = ? AND status <> 'voided'
        """,
        newStatus,
        annotationId,
        expectedStatus);
  }

  public Optional<PreviewSampleRecord> findPreviewSample(long annotationId) {
    return jdbcTemplate.query(
        """
        SELECT
          an.id,
          t.id AS task_id,
          a.item_id,
          t.title AS task_title,
          CAST(i.raw_payload AS CHAR) AS raw_payload_json,
          CAST(an.answer_json AS CHAR) AS answer_json,
          CAST(an.schema_snapshot_json AS CHAR) AS schema_snapshot_json
        FROM annotations an
        JOIN assignments a ON a.id = an.assignment_id
        JOIN items i ON i.id = a.item_id
        JOIN tasks t ON t.id = a.task_id
        WHERE an.id = ?
          AND an.status <> 'voided'
          AND a.status <> 'voided'
          AND t.deleted_at IS NULL
        """,
        (rs, rowNum) -> new PreviewSampleRecord(
            rs.getLong("id"),
            rs.getLong("task_id"),
            rs.getLong("item_id"),
            rs.getString("task_title"),
            rs.getString("raw_payload_json"),
            rs.getString("answer_json"),
            rs.getString("schema_snapshot_json")),
        annotationId)
        .stream()
        .findFirst();
  }

  public Optional<AiReviewResultRecord> findResultByAnnotation(long annotationId) {    return jdbcTemplate.query(
        """
        SELECT
          aj.id,
          aj.annotation_id,
          CAST(aj.scores_json AS CHAR) AS scores_json,
          aj.total_score,
          aj.decision,
          aj.comment,
          CAST(aj.risk_flags_json AS CHAR) AS risk_flags_json,
          CAST(aj.evidence_json AS CHAR) AS evidence_json,
          CAST(aj.field_issues_json AS CHAR) AS field_issues_json,
          aj.prompt_snapshot,
          CAST(aj.response_json AS CHAR) AS response_json,
          CAST(aj.execution_snapshot_json AS CHAR) AS execution_snapshot_json,
          aj.model_name,
          aj.latency_ms,
          aj.input_tokens,
          aj.output_tokens,
          aj.total_tokens
        FROM ai_review_jobs aj
        WHERE aj.annotation_id = ?
          AND aj.decision IS NOT NULL
        ORDER BY aj.id DESC
        LIMIT 1
        """,
        this::mapResult,
        annotationId)
        .stream()
        .findFirst();
  }

  public List<AiReviewJobTimelineRecord> listAssignmentAiJobTimeline(long jobId) {
    return jdbcTemplate.query(
        """
        SELECT
          an.id AS annotation_id,
          an.revision_no,
          aj.id AS job_id,
          aj.status AS job_status,
          aj.retry_count,
          aj.error_summary,
          aj.cancel_reason,
          aj.created_at,
          aj.available_at,
          aj.started_at,
          aj.finished_at,
          aj.decision,
          aj.total_score,
          aj.comment
        FROM ai_review_jobs current_job
        JOIN annotations current_annotation ON current_annotation.id = current_job.annotation_id
        JOIN annotations an ON an.assignment_id = current_annotation.assignment_id
        JOIN ai_review_jobs aj ON aj.annotation_id = an.id
        WHERE current_job.id = ?
          AND an.status <> 'voided'
        ORDER BY an.revision_no ASC, an.id ASC, aj.created_at ASC, aj.id ASC
        """,
        (rs, rowNum) -> new AiReviewJobTimelineRecord(
            rs.getLong("annotation_id"),
            rs.getInt("revision_no"),
            rs.getLong("job_id"),
            rs.getString("job_status"),
            rs.getInt("retry_count"),
            rs.getString("error_summary"),
            rs.getString("cancel_reason"),
            toLocalDateTime(rs.getTimestamp("created_at")),
            toLocalDateTime(rs.getTimestamp("available_at")),
            toLocalDateTime(rs.getTimestamp("started_at")),
            toLocalDateTime(rs.getTimestamp("finished_at")),
            rs.getString("decision"),
            toDouble(rs.getObject("total_score")),
            rs.getString("comment")),
        jobId);
  }

  public List<AiReviewJobRecord> listJobs(
      String status,
      Long ruleId,
      Long taskId,
      int limit,
      int offset) {
    List<Object> args = new ArrayList<>();
    String where = "WHERE t.deleted_at IS NULL";
    if (status != null && !status.isBlank()) {
      where += " AND aj.status = ?";
      args.add(status);
    }
    if (ruleId != null) {
      where += " AND aj.rule_id = ?";
      args.add(ruleId);
    }
    if (taskId != null) {
      where += " AND t.id = ?";
      args.add(taskId);
    }
    args.add(limit);
    args.add(offset);
    return queryJobs(where, args, "ORDER BY aj.updated_at DESC, aj.id DESC LIMIT ? OFFSET ?");
  }

  public long countJobs(String status, Long ruleId, Long taskId) {
    List<Object> args = new ArrayList<>();
    String where = "WHERE t.deleted_at IS NULL";
    if (status != null && !status.isBlank()) {
      where += " AND aj.status = ?";
      args.add(status);
    }
    if (ruleId != null) {
      where += " AND aj.rule_id = ?";
      args.add(ruleId);
    }
    if (taskId != null) {
      where += " AND t.id = ?";
      args.add(taskId);
    }
    Long count = jdbcTemplate.queryForObject(
        """
        SELECT COUNT(*)
        FROM ai_review_jobs aj
        JOIN annotations an ON an.id = aj.annotation_id
        JOIN assignments a ON a.id = an.assignment_id
        JOIN tasks t ON t.id = a.task_id
        """ + where,
        Long.class,
        args.toArray());
    return count == null ? 0L : count;
  }

  public DashboardKpiRecord getDashboardKpi() {
    return jdbcTemplate.queryForObject(
        """
        SELECT
          COUNT(aj.id) AS total_jobs,
          COALESCE(SUM(CASE WHEN aj.status = 'succeeded' THEN 1 ELSE 0 END), 0) AS succeeded_jobs,
          COALESCE(SUM(CASE WHEN aj.status = 'failed' THEN 1 ELSE 0 END), 0) AS failed_jobs,
          COALESCE(SUM(CASE WHEN aj.status = 'pending' THEN 1 ELSE 0 END), 0) AS pending_jobs,
          COALESCE(SUM(CASE WHEN aj.status = 'running' THEN 1 ELSE 0 END), 0) AS running_jobs,
          COALESCE(SUM(CASE WHEN aj.decision = 'NEED_HUMAN_REVIEW' THEN 1 ELSE 0 END), 0) AS need_human_jobs,
          COALESCE(SUM(CASE WHEN aj.decision = 'PASS' THEN 1 ELSE 0 END), 0) AS pass_jobs,
          AVG(CASE
            WHEN aj.started_at IS NOT NULL AND aj.finished_at IS NOT NULL
            THEN TIMESTAMPDIFF(SECOND, aj.started_at, aj.finished_at)
            ELSE NULL
          END) AS avg_duration_sec,
          COALESCE(SUM(aj.input_tokens), 0) AS input_tokens,
          COALESCE(SUM(aj.output_tokens), 0) AS output_tokens,
          COALESCE(SUM(aj.total_tokens), 0) AS total_tokens,
          COALESCE(SUM(CASE
            WHEN aj.status = 'succeeded' AND aj.total_tokens IS NOT NULL
            THEN 1 ELSE 0 END), 0) AS token_job_count
        FROM ai_review_jobs aj
        JOIN annotations an ON an.id = aj.annotation_id
        JOIN assignments a ON a.id = an.assignment_id
        JOIN tasks t ON t.id = a.task_id
        WHERE t.deleted_at IS NULL
        """,
        (rs, rowNum) -> new DashboardKpiRecord(
            toLong(rs.getObject("total_jobs")),
            toLong(rs.getObject("succeeded_jobs")),
            toLong(rs.getObject("failed_jobs")),
            toLong(rs.getObject("pending_jobs")),
            toLong(rs.getObject("running_jobs")),
            toLong(rs.getObject("need_human_jobs")),
            toLong(rs.getObject("pass_jobs")),
            toDouble(rs.getObject("avg_duration_sec")),
            toLong(rs.getObject("input_tokens")),
            toLong(rs.getObject("output_tokens")),
            toLong(rs.getObject("total_tokens")),
            toLong(rs.getObject("token_job_count"))));
  }

  public List<DashboardDecisionCountRecord> listDashboardDecisionCounts() {
    return jdbcTemplate.query(
        """
        SELECT
          aj.decision,
          COUNT(*) AS decision_count
        FROM ai_review_jobs aj
        JOIN annotations an ON an.id = aj.annotation_id
        JOIN assignments a ON a.id = an.assignment_id
        JOIN tasks t ON t.id = a.task_id
        WHERE t.deleted_at IS NULL
          AND aj.decision IN ('PASS', 'NEED_HUMAN_REVIEW', 'REJECT')
        GROUP BY aj.decision
        """,
        (rs, rowNum) -> new DashboardDecisionCountRecord(
            rs.getString("decision"),
            toLong(rs.getObject("decision_count"))));
  }

  public List<DashboardDailyTrendRecord> listDashboardTrend(LocalDate startDate, LocalDate endExclusive) {
    return jdbcTemplate.query(
        """
        SELECT
          DATE(COALESCE(aj.finished_at, aj.result_created_at)) AS review_date,
          COUNT(*) AS total_count,
          COALESCE(SUM(CASE WHEN aj.decision = 'PASS' THEN 1 ELSE 0 END), 0) AS pass_count,
          COALESCE(SUM(CASE WHEN aj.decision = 'NEED_HUMAN_REVIEW' THEN 1 ELSE 0 END), 0) AS need_human_count,
          COALESCE(SUM(CASE WHEN aj.decision = 'REJECT' THEN 1 ELSE 0 END), 0) AS reject_count
        FROM ai_review_jobs aj
        JOIN annotations an ON an.id = aj.annotation_id
        JOIN assignments a ON a.id = an.assignment_id
        JOIN tasks t ON t.id = a.task_id
        WHERE t.deleted_at IS NULL
          AND aj.decision IN ('PASS', 'NEED_HUMAN_REVIEW', 'REJECT')
          AND COALESCE(aj.finished_at, aj.result_created_at) >= ?
          AND COALESCE(aj.finished_at, aj.result_created_at) < ?
        GROUP BY DATE(COALESCE(aj.finished_at, aj.result_created_at))
        ORDER BY review_date ASC
        """,
        (rs, rowNum) -> new DashboardDailyTrendRecord(
            rs.getDate("review_date").toLocalDate(),
            toLong(rs.getObject("total_count")),
            toLong(rs.getObject("pass_count")),
            toLong(rs.getObject("need_human_count")),
            toLong(rs.getObject("reject_count"))),
        java.sql.Date.valueOf(startDate),
        java.sql.Date.valueOf(endExclusive));
  }

  public List<DashboardTaskVolumeRecord> listDashboardTaskVolumes() {
    return jdbcTemplate.query(
        """
        SELECT
          t.id AS task_id,
          t.title AS task_title,
          COUNT(*) AS total_count,
          COALESCE(SUM(CASE WHEN aj.decision = 'PASS' THEN 1 ELSE 0 END), 0) AS pass_count,
          COALESCE(SUM(CASE WHEN aj.decision = 'NEED_HUMAN_REVIEW' THEN 1 ELSE 0 END), 0) AS need_human_count,
          COALESCE(SUM(CASE WHEN aj.decision = 'REJECT' THEN 1 ELSE 0 END), 0) AS reject_count
        FROM ai_review_jobs aj
        JOIN annotations an ON an.id = aj.annotation_id
        JOIN assignments a ON a.id = an.assignment_id
        JOIN tasks t ON t.id = a.task_id
        WHERE t.deleted_at IS NULL
          AND aj.status = 'succeeded'
          AND aj.decision IN ('PASS', 'NEED_HUMAN_REVIEW', 'REJECT')
        GROUP BY t.id, t.title
        ORDER BY total_count DESC, t.id DESC
        LIMIT 10
        """,
        (rs, rowNum) -> new DashboardTaskVolumeRecord(
            rs.getLong("task_id"),
            rs.getString("task_title"),
            toLong(rs.getObject("total_count")),
            toLong(rs.getObject("pass_count")),
            toLong(rs.getObject("need_human_count")),
            toLong(rs.getObject("reject_count"))));
  }

  private List<AiReviewRuleRecord> queryRules(String whereClause, List<Object> args, String suffix) {
    String sql = """
        SELECT
          r.id,
          r.name,
          r.scope_task_id,
          t.title AS scope_task_title,
          r.prompt_template,
          CAST(r.dimensions_json AS CHAR) AS dimensions_json,
          r.pass_threshold,
          r.need_human_threshold,
          r.max_retry,
          r.retry_backoff_sec,
          r.status,
          r.version,
          r.published_version,
          u.name AS created_by_name,
          r.created_at,
          r.updated_at
        FROM ai_review_rules r
        LEFT JOIN tasks t ON t.id = r.scope_task_id
        LEFT JOIN users u ON u.id = r.created_by
        """ + whereClause + " " + suffix;
    return jdbcTemplate.query(sql, this::mapRule, args.toArray());
  }

  private List<AiReviewRuleRecord> queryPublishedRules(String whereClause, List<Object> args, String suffix) {
    String sql = """
        SELECT
          r.id,
          v.name,
          v.scope_task_id,
          t.title AS scope_task_title,
          v.prompt_template,
          CAST(v.dimensions_json AS CHAR) AS dimensions_json,
          v.pass_threshold,
          v.need_human_threshold,
          v.max_retry,
          v.retry_backoff_sec,
          r.status,
          v.version,
          r.published_version,
          u.name AS created_by_name,
          r.created_at,
          r.updated_at
        FROM ai_review_rules r
        JOIN ai_review_rule_versions v ON v.rule_id = r.id AND v.version = r.published_version
        LEFT JOIN tasks t ON t.id = v.scope_task_id
        LEFT JOIN users u ON u.id = r.created_by
        """ + whereClause + " " + suffix;
    return jdbcTemplate.query(sql, this::mapRule, args.toArray());
  }

  private List<AiReviewJobRecord> queryJobs(String whereClause, List<Object> args, String suffix) {
    String sql = """
        SELECT
          aj.id,
          aj.annotation_id,
          an.revision_no,
          t.id AS task_id,
          t.title AS task_title,
          (
            SELECT COUNT(*)
            FROM assignments ranked
            WHERE ranked.task_id = a.task_id
              AND ranked.status <> 'voided'
              AND ranked.id <= a.id
          ) AS item_index,
          (
            SELECT COUNT(*)
            FROM assignments total_assignments
            WHERE total_assignments.task_id = a.task_id
              AND total_assignments.status <> 'voided'
          ) AS item_total,
          aj.rule_id,
          COALESCE(r.name, JSON_UNQUOTE(JSON_EXTRACT(aj.rule_snapshot_json, '$.name'))) AS rule_name,
          CAST(aj.rule_snapshot_json AS CHAR) AS rule_snapshot_json,
          CAST(aj.context_snapshot_json AS CHAR) AS context_snapshot_json,
          aj.status,
          aj.run_token,
          aj.retry_count,
          aj.reclaim_count,
          aj.error_summary,
          aj.cancel_reason,
          aj.available_at,
          aj.started_at,
          aj.finished_at,
          aj.lease_expires_at,
          aj.created_at,
          aj.updated_at,
          aj.decision,
          aj.total_score,
          aj.input_tokens,
          aj.output_tokens,
          aj.total_tokens
        FROM ai_review_jobs aj
        JOIN annotations an ON an.id = aj.annotation_id
        JOIN assignments a ON a.id = an.assignment_id
        JOIN tasks t ON t.id = a.task_id
        LEFT JOIN ai_review_rules r ON r.id = aj.rule_id
        """ + whereClause + " " + suffix;
    return jdbcTemplate.query(sql, this::mapJob, args.toArray());
  }

  private AiReviewRuleRecord mapRule(java.sql.ResultSet rs, int rowNum)
      throws java.sql.SQLException {
    return new AiReviewRuleRecord(
        rs.getLong("id"),
        rs.getString("name"),
        toLong(rs.getObject("scope_task_id")),
        rs.getString("scope_task_title"),
        rs.getString("prompt_template"),
        rs.getString("dimensions_json"),
        rs.getDouble("pass_threshold"),
        rs.getDouble("need_human_threshold"),
        rs.getInt("max_retry"),
        rs.getInt("retry_backoff_sec"),
        rs.getString("status"),
        rs.getInt("version"),
        toInteger(rs.getObject("published_version")),
        rs.getString("created_by_name"),
        toLocalDateTime(rs.getTimestamp("created_at")),
        toLocalDateTime(rs.getTimestamp("updated_at")));
  }

  private AiReviewJobRecord mapJob(java.sql.ResultSet rs, int rowNum)
      throws java.sql.SQLException {
    return new AiReviewJobRecord(
        rs.getLong("id"),
        rs.getLong("annotation_id"),
        rs.getInt("revision_no"),
        rs.getLong("task_id"),
        rs.getString("task_title"),
        toInteger(rs.getObject("item_index")),
        toInteger(rs.getObject("item_total")),
        toLong(rs.getObject("rule_id")),
        rs.getString("rule_name"),
        rs.getString("rule_snapshot_json"),
        rs.getString("context_snapshot_json"),
        rs.getString("status"),
        rs.getString("run_token"),
        rs.getInt("retry_count"),
        rs.getInt("reclaim_count"),
        rs.getString("error_summary"),
        rs.getString("cancel_reason"),
        toLocalDateTime(rs.getTimestamp("available_at")),
        toLocalDateTime(rs.getTimestamp("started_at")),
        toLocalDateTime(rs.getTimestamp("finished_at")),
        toLocalDateTime(rs.getTimestamp("lease_expires_at")),
        toLocalDateTime(rs.getTimestamp("created_at")),
        toLocalDateTime(rs.getTimestamp("updated_at")),
        rs.getString("decision"),
        toDouble(rs.getObject("total_score")),
        toInteger(rs.getObject("input_tokens")),
        toInteger(rs.getObject("output_tokens")),
        toInteger(rs.getObject("total_tokens")));
  }

  private AiReviewResultRecord mapResult(java.sql.ResultSet rs, int rowNum)
      throws java.sql.SQLException {
    return new AiReviewResultRecord(
        rs.getLong("id"),
        rs.getLong("annotation_id"),
        rs.getString("scores_json"),
        toDouble(rs.getObject("total_score")),
        rs.getString("decision"),
        rs.getString("comment"),
        rs.getString("risk_flags_json"),
        rs.getString("evidence_json"),
        rs.getString("field_issues_json"),
        rs.getString("prompt_snapshot"),
        rs.getString("response_json"),
        rs.getString("model_name"),
        toInteger(rs.getObject("latency_ms")),
        toInteger(rs.getObject("input_tokens")),
        toInteger(rs.getObject("output_tokens")),
        toInteger(rs.getObject("total_tokens")),
        rs.getString("execution_snapshot_json"));
  }

  private LocalDateTime toLocalDateTime(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toLocalDateTime();
  }

  private Long toLong(Object value) {
    return value == null ? null : ((Number) value).longValue();
  }

  /** JSON_UNQUOTE 返回字符串；空值或非法值回退 null，由调用方按全局默认规则处理。 */
  private Long toNullableLong(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Long.parseLong(value.trim());
    } catch (NumberFormatException exception) {
      return null;
    }
  }

  private Integer toInteger(Object value) {
    return value == null ? null : ((Number) value).intValue();
  }

  private Double toDouble(Object value) {
    return value == null ? null : ((Number) value).doubleValue();
  }

  public record AiReviewRuleRecord(
      long id,
      String name,
      Long scopeTaskId,
      String scopeTaskTitle,
      String promptTemplate,
      String dimensionsJson,
      double passThreshold,
      double needHumanThreshold,
      int maxRetry,
      int retryBackoffSec,
      String status,
      int version,
      Integer publishedVersion,
      String createdByName,
      LocalDateTime createdAt,
      LocalDateTime updatedAt) {

    /** 兼容旧构造调用：未迁移数据视为尚无发布指针。 */
    public AiReviewRuleRecord(
        long id,
        String name,
        Long scopeTaskId,
        String scopeTaskTitle,
        String promptTemplate,
        String dimensionsJson,
        double passThreshold,
        double needHumanThreshold,
        int maxRetry,
        int retryBackoffSec,
        String status,
        int version,
        String createdByName,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {
      this(id, name, scopeTaskId, scopeTaskTitle, promptTemplate, dimensionsJson, passThreshold,
          needHumanThreshold, maxRetry, retryBackoffSec, status, version, null, createdByName,
          createdAt, updatedAt);
    }
  }

  public record AiReviewJobRecord(
      long id,
      long annotationId,
      int revisionNo,
      long taskId,
      String taskTitle,
      Integer itemIndex,
      Integer itemTotal,
      Long ruleId,
      String ruleName,
      String ruleSnapshotJson,
      String contextSnapshotJson,
      String status,
      String runToken,
      int retryCount,
      int reclaimCount,
      String errorSummary,
      String cancelReason,
      LocalDateTime availableAt,
      LocalDateTime startedAt,
      LocalDateTime finishedAt,
      LocalDateTime leaseExpiresAt,
      LocalDateTime createdAt,
      LocalDateTime updatedAt,
      String decision,
      Double totalScore,
      Integer inputTokens,
      Integer outputTokens,
      Integer totalTokens) {

    public AiReviewJobRecord(
        long id,
        long annotationId,
        int revisionNo,
        long taskId,
        String taskTitle,
        Integer itemIndex,
        Integer itemTotal,
        Long ruleId,
        String ruleName,
        String ruleSnapshotJson,
        String status,
        String runToken,
        int retryCount,
        int reclaimCount,
        String errorSummary,
        String cancelReason,
        LocalDateTime availableAt,
        LocalDateTime startedAt,
        LocalDateTime finishedAt,
        LocalDateTime leaseExpiresAt,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        String decision,
        Double totalScore,
        Integer inputTokens,
        Integer outputTokens,
        Integer totalTokens) {
      this(id, annotationId, revisionNo, taskId, taskTitle, itemIndex, itemTotal, ruleId, ruleName,
          ruleSnapshotJson, null, status, runToken, retryCount, reclaimCount, errorSummary,
          cancelReason, availableAt, startedAt, finishedAt, leaseExpiresAt, createdAt, updatedAt,
          decision, totalScore, inputTokens, outputTokens, totalTokens);
    }
  }

  public record AiReviewJobPayloadRecord(
      long jobId,
      long annotationId,
      long taskId,
      long itemId,
      String taskTitle,
      String rawPayloadJson,
      String mediaType,
      String mediaUrl,
      String contentMarkdown,
      String answerJson,
      String schemaSnapshotJson,
      String ruleSnapshotJson,
      String contextSnapshotJson) {

    public AiReviewJobPayloadRecord(
        long jobId,
        long annotationId,
        long taskId,
        String taskTitle,
        String rawPayloadJson,
        String mediaType,
        String mediaUrl,
        String contentMarkdown,
        String answerJson,
        String schemaSnapshotJson,
        String ruleSnapshotJson) {
      this(jobId, annotationId, taskId, 0L, taskTitle, rawPayloadJson, mediaType, mediaUrl,
          contentMarkdown, answerJson, schemaSnapshotJson, ruleSnapshotJson, null);
    }
  }

  public record AiReviewResultRecord(
      long id,
      long annotationId,
      String scoresJson,
      Double totalScore,
      String decision,
      String comment,
      String riskFlagsJson,
      String evidenceJson,
      String fieldIssuesJson,
      String promptSnapshot,
      String responseJson,
      String modelName,
      Integer latencyMs,
      Integer inputTokens,
      Integer outputTokens,
      Integer totalTokens,
      String executionSnapshotJson) {}

  public record DashboardKpiRecord(
      long totalJobs,
      long succeededJobs,
      long failedJobs,
      long pendingJobs,
      long runningJobs,
      long needHumanJobs,
      long passJobs,
      Double avgDurationSec,
      long inputTokens,
      long outputTokens,
      long totalTokens,
      long tokenJobCount) {}

  public record DashboardDecisionCountRecord(
      String decision,
      long count) {}

  public record DashboardDailyTrendRecord(
      LocalDate date,
      long total,
      long pass,
      long needHuman,
      long reject) {}

  public record DashboardTaskVolumeRecord(
      long taskId,
      String taskTitle,
      long total,
      long pass,
      long needHuman,
      long reject) {}

  public record AiReviewJobTimelineRecord(
      long annotationId,
      int revisionNo,
      long jobId,
      String jobStatus,
      int retryCount,
      String errorSummary,
      String cancelReason,
      LocalDateTime createdAt,
      LocalDateTime availableAt,
      LocalDateTime startedAt,
      LocalDateTime finishedAt,
      String decision,
      Double totalScore,
      String comment) {}

  public record AiReviewRuleVersionRecord(
      long ruleId,
      int version,
      String name,
      Long scopeTaskId,
      String promptTemplate,
      String dimensionsJson,
      Double passThreshold,
      Double needHumanThreshold,
      int maxRetry,
      int retryBackoffSec,
      String status,
      String changedByName,
      String changeReason,
      LocalDateTime createdAt) {}

  public record BatchTaskContextRecord(
      long taskId,
      String status,
      Long aiReviewRuleId) {}

  public record BatchCandidateRecord(
      long annotationId,
      long schemaVersionId,
      String annotationStatus,
      boolean hasHumanReview,
      Long jobId,
      String jobStatus,
      long eligibleTotal) {}

  public record PreviewSampleRecord(
      long annotationId,
      long taskId,
      long itemId,
      String taskTitle,
      String rawPayloadJson,
      String answerJson,
      String schemaSnapshotJson) {

    public PreviewSampleRecord(
        long annotationId,
        long taskId,
        String taskTitle,
        String rawPayloadJson,
        String answerJson,
        String schemaSnapshotJson) {
      this(annotationId, taskId, 0L, taskTitle, rawPayloadJson, answerJson, schemaSnapshotJson);
    }
  }
}
