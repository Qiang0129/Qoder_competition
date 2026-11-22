-- 规则候选和原题来源用于追溯、恢复界面及防止金标重用。
CREATE TABLE IF NOT EXISTS ai_review_optimization_sources (
  rule_id BIGINT UNSIGNED NOT NULL,
  rule_version INT NOT NULL,
  item_id BIGINT UNSIGNED NOT NULL,
  sample_id BIGINT UNSIGNED NOT NULL,
  PRIMARY KEY (rule_id, rule_version, item_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS ai_review_optimizations (
  rule_id BIGINT UNSIGNED NOT NULL,
  rule_version INT NOT NULL,
  task_id BIGINT UNSIGNED NOT NULL,
  baseline_version INT NOT NULL,
  explanation TEXT NOT NULL,
  screening_json JSON NOT NULL,
  PRIMARY KEY (rule_id, rule_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
