-- Fallback model routing policy for the AI Agent.
-- 单行配置（id = 1），默认全部关闭：不启用失败切换，也不使用备用模型核验。
-- 部署时先执行本迁移，再更新后端；旧后端可忽略新增表。

CREATE TABLE IF NOT EXISTS ai_review_model_routing (
  id BIGINT UNSIGNED NOT NULL,
  fallback_config_id BIGINT UNSIGNED DEFAULT NULL,
  fallback_on_failure TINYINT(1) NOT NULL DEFAULT 0,
  verify_with_fallback TINYINT(1) NOT NULL DEFAULT 0,
  revision INT NOT NULL DEFAULT 1,
  updated_by BIGINT UNSIGNED DEFAULT NULL,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  KEY idx_ai_review_model_routing_fallback_config (fallback_config_id),
  CONSTRAINT fk_ai_review_model_routing_fallback_config
    FOREIGN KEY (fallback_config_id) REFERENCES ai_model_configs (id) ON DELETE SET NULL,
  CONSTRAINT fk_ai_review_model_routing_updated_by
    FOREIGN KEY (updated_by) REFERENCES users (id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

INSERT INTO ai_review_model_routing
  (id, fallback_config_id, fallback_on_failure, verify_with_fallback, revision, updated_by)
VALUES
  (1, NULL, 0, 0, 1, NULL)
ON DUPLICATE KEY UPDATE id = id;
