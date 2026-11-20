-- 金标评测冻结上下文、规则发布指针与反馈 gold 标签。
-- 逐列检测，兼容首次 DDL 成功、后续失败后重跑；数据初始化仅处理首次新增列前的既有记录。
-- 部署时先执行本迁移，再更新后端；旧后端可忽略新增列。

SET @published_version_missing := (
  SELECT COUNT(*) = 0
  FROM information_schema.columns
  WHERE table_schema = DATABASE()
    AND table_name = 'ai_review_rules'
    AND column_name = 'published_version'
);

SET @published_add_sql := IF(
  @published_version_missing = 1,
  'ALTER TABLE ai_review_rules ADD COLUMN published_version INT NULL',
  'SELECT 1'
);
PREPARE published_add_stmt FROM @published_add_sql;
EXECUTE published_add_stmt;
DEALLOCATE PREPARE published_add_stmt;

-- 仅在首次新增该列时回填既有 enabled 规则的当前版本；后续重跑不自动发布新草稿。
SET @published_backfill_sql := IF(
  @published_version_missing = 1,
  'UPDATE ai_review_rules SET published_version = version WHERE status = ''enabled'' AND deleted_at IS NULL',
  'SELECT 1'
);
PREPARE published_backfill_stmt FROM @published_backfill_sql;
EXECUTE published_backfill_stmt;
DEALLOCATE PREPARE published_backfill_stmt;

SET @eval_context_missing := (
  SELECT COUNT(*) = 0
  FROM information_schema.columns
  WHERE table_schema = DATABASE()
    AND table_name = 'ai_review_eval_runs'
    AND column_name = 'evaluation_context_json'
);

SET @eval_context_sql := IF(
  @eval_context_missing = 1,
  'ALTER TABLE ai_review_eval_runs ADD COLUMN evaluation_context_json JSON NULL',
  'SELECT 1'
);
PREPARE eval_context_stmt FROM @eval_context_sql;
EXECUTE eval_context_stmt;
DEALLOCATE PREPARE eval_context_stmt;

SET @gold_labels_missing := (
  SELECT COUNT(*) = 0
  FROM information_schema.columns
  WHERE table_schema = DATABASE()
    AND table_name = 'ai_review_feedback_samples'
    AND column_name = 'gold_labels_json'
);

SET @gold_labels_sql := IF(
  @gold_labels_missing = 1,
  'ALTER TABLE ai_review_feedback_samples ADD COLUMN gold_labels_json JSON NULL',
  'SELECT 1'
);
PREPARE gold_labels_stmt FROM @gold_labels_sql;
EXECUTE gold_labels_stmt;
DEALLOCATE PREPARE gold_labels_stmt;
