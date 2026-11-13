CREATE TABLE IF NOT EXISTS ai_review_rule_versions (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  rule_id BIGINT UNSIGNED NOT NULL,
  version INT UNSIGNED NOT NULL,
  name VARCHAR(128) NOT NULL,
  scope_task_id BIGINT UNSIGNED DEFAULT NULL,
  prompt_template MEDIUMTEXT NOT NULL,
  dimensions_json JSON NOT NULL,
  pass_threshold DECIMAL(10, 4) NOT NULL,
  need_human_threshold DECIMAL(10, 4) NOT NULL,
  max_retry INT UNSIGNED NOT NULL,
  retry_backoff_sec INT UNSIGNED NOT NULL,
  status VARCHAR(32) NOT NULL,
  created_by BIGINT UNSIGNED DEFAULT NULL,
  change_reason VARCHAR(255) DEFAULT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ai_review_rule_versions_rule_version (rule_id, version),
  KEY idx_ai_review_rule_versions_rule (rule_id, version),
  CONSTRAINT fk_ai_review_rule_versions_rule
    FOREIGN KEY (rule_id) REFERENCES ai_review_rules (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT IGNORE INTO ai_review_rule_versions (
  rule_id, version, name, scope_task_id, prompt_template, dimensions_json,
  pass_threshold, need_human_threshold, max_retry, retry_backoff_sec,
  status, created_by, change_reason, created_at
)
SELECT
  r.id, r.version, r.name, r.scope_task_id, r.prompt_template, r.dimensions_json,
  r.pass_threshold, r.need_human_threshold, r.max_retry, r.retry_backoff_sec,
  r.status, r.created_by, 'backfill', r.updated_at
FROM ai_review_rules r
WHERE r.deleted_at IS NULL;
