-- AI 预审可靠性：任务租约与 token 用量。
-- lease_expires_at 为 NULL 表示持有者是不支持心跳的老 agent，回收器必须跳过，避免滚动升级误回收。
-- reclaim_count 与 retry_count 独立：崩溃属基础设施问题，不消耗模型失败的重试预算。
-- 版本号用 V27：V26 已被 agent_sessions 占用。

USE labelhub;

SET @lease_expires_at_exists := (
  SELECT COUNT(*)
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'ai_review_jobs'
    AND COLUMN_NAME = 'lease_expires_at'
);
SET @sql := IF(
  @lease_expires_at_exists = 0,
  'ALTER TABLE ai_review_jobs ADD COLUMN lease_expires_at DATETIME NULL AFTER finished_at',
  'SELECT 1'
);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @reclaim_count_exists := (
  SELECT COUNT(*)
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'ai_review_jobs'
    AND COLUMN_NAME = 'reclaim_count'
);
SET @sql := IF(
  @reclaim_count_exists = 0,
  'ALTER TABLE ai_review_jobs ADD COLUMN reclaim_count INT UNSIGNED NOT NULL DEFAULT 0 AFTER lease_expires_at',
  'SELECT 1'
);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @input_tokens_exists := (
  SELECT COUNT(*)
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'ai_review_jobs'
    AND COLUMN_NAME = 'input_tokens'
);
SET @sql := IF(
  @input_tokens_exists = 0,
  'ALTER TABLE ai_review_jobs ADD COLUMN input_tokens INT UNSIGNED NULL AFTER latency_ms',
  'SELECT 1'
);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @output_tokens_exists := (
  SELECT COUNT(*)
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'ai_review_jobs'
    AND COLUMN_NAME = 'output_tokens'
);
SET @sql := IF(
  @output_tokens_exists = 0,
  'ALTER TABLE ai_review_jobs ADD COLUMN output_tokens INT UNSIGNED NULL AFTER input_tokens',
  'SELECT 1'
);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @total_tokens_exists := (
  SELECT COUNT(*)
  FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'ai_review_jobs'
    AND COLUMN_NAME = 'total_tokens'
);
SET @sql := IF(
  @total_tokens_exists = 0,
  'ALTER TABLE ai_review_jobs ADD COLUMN total_tokens INT UNSIGNED NULL AFTER output_tokens',
  'SELECT 1'
);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @lease_index_exists := (
  SELECT COUNT(*)
  FROM information_schema.STATISTICS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'ai_review_jobs'
    AND INDEX_NAME = 'idx_ai_review_jobs_lease'
);
SET @sql := IF(
  @lease_index_exists = 0,
  'ALTER TABLE ai_review_jobs ADD INDEX idx_ai_review_jobs_lease (status, lease_expires_at)',
  'SELECT 1'
);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;