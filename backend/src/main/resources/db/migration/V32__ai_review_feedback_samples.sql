-- 人工反馈监督样本库：approve/return/revise 在原事务内采集，escalate 不采集。
-- 一条 human_review 至多一条样本，human_review_id 唯一键保证幂等；
-- 监督正文（答案/AI 结果/输入/裁决）为不可变冻结副本，不回填历史、不引用可变行。
-- 样本与 job/review 不建外键：job 或 review 被清理时副本保持独立完整。
CREATE TABLE IF NOT EXISTS ai_review_feedback_samples (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  human_review_id BIGINT UNSIGNED NOT NULL,
  annotation_id BIGINT UNSIGNED NOT NULL,
  assignment_id BIGINT UNSIGNED NOT NULL,
  item_id BIGINT UNSIGNED NOT NULL,
  task_id BIGINT UNSIGNED NOT NULL,
  source_job_id BIGINT UNSIGNED DEFAULT NULL,
  rule_id BIGINT UNSIGNED DEFAULT NULL,
  rule_version INT UNSIGNED DEFAULT NULL,
  human_decision VARCHAR(32) NOT NULL,
  reason TEXT DEFAULT NULL,
  error_types_json JSON DEFAULT NULL,
  original_answer_json JSON DEFAULT NULL,
  corrected_answer_json JSON DEFAULT NULL,
  field_changes_json JSON DEFAULT NULL,
  input_snapshot_json JSON DEFAULT NULL,
  ai_result_snapshot_json JSON DEFAULT NULL,
  input_source VARCHAR(32) NOT NULL,
  dataset_role VARCHAR(16) NOT NULL DEFAULT 'training',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ai_review_feedback_samples_human_review (human_review_id),
  KEY idx_ai_review_feedback_samples_task (task_id, created_at),
  KEY idx_ai_review_feedback_samples_role (dataset_role, task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
