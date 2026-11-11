-- Agent 会话持久化：会话元数据 + 只追加事件日志。
-- 事件日志用于恢复与压缩审计，会话表保存乐观锁版本号与中断恢复状态。
-- 设计参考 ReAct 会话事件模型：seq 从 0 连续分配，追加时校验 revision（已提交事件数）。

USE labelhub;

CREATE TABLE IF NOT EXISTS agent_sessions (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  session_key VARCHAR(128) NOT NULL,
  agent_code VARCHAR(64) NOT NULL DEFAULT 'labeler-assistant',
  assignment_id BIGINT UNSIGNED DEFAULT NULL,
  task_id BIGINT UNSIGNED DEFAULT NULL,
  item_id BIGINT UNSIGNED DEFAULT NULL,
  labeler_id BIGINT UNSIGNED DEFAULT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'active',
  revision BIGINT UNSIGNED NOT NULL DEFAULT 0,
  turn_count INT UNSIGNED NOT NULL DEFAULT 0,
  current_turn INT UNSIGNED NOT NULL DEFAULT 0,
  model_name VARCHAR(128) DEFAULT NULL,
  visible_from_seq BIGINT UNSIGNED DEFAULT NULL,
  compaction_summary MEDIUMTEXT DEFAULT NULL,
  -- 被裁剪的工具结果：{"<seq>":"<替换文本>"}，恢复时按 seq 原样替换
  prune_json JSON DEFAULT NULL,
  compacted_at DATETIME DEFAULT NULL,
  title VARCHAR(255) DEFAULT NULL,
  last_message_preview VARCHAR(512) DEFAULT NULL,
  last_error_code VARCHAR(64) DEFAULT NULL,
  last_error_message VARCHAR(512) DEFAULT NULL,
  started_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  last_event_at DATETIME DEFAULT NULL,
  finished_at DATETIME DEFAULT NULL,
  recovered_at DATETIME DEFAULT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_agent_sessions_session_key (session_key),
  KEY idx_agent_sessions_assignment (assignment_id, status, last_event_at),
  KEY idx_agent_sessions_labeler_status (labeler_id, status, last_event_at),
  KEY idx_agent_sessions_task (task_id),
  KEY idx_agent_sessions_status_updated (status, updated_at),
  CONSTRAINT fk_agent_sessions_assignment FOREIGN KEY (assignment_id) REFERENCES assignments (id) ON DELETE CASCADE,
  CONSTRAINT fk_agent_sessions_task FOREIGN KEY (task_id) REFERENCES tasks (id) ON DELETE CASCADE,
  CONSTRAINT fk_agent_sessions_item FOREIGN KEY (item_id) REFERENCES items (id) ON DELETE CASCADE,
  CONSTRAINT fk_agent_sessions_labeler FOREIGN KEY (labeler_id) REFERENCES users (id) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_session_events (
  id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  session_id BIGINT UNSIGNED NOT NULL,
  seq BIGINT UNSIGNED NOT NULL,
  event_type VARCHAR(48) NOT NULL,
  turn_no INT UNSIGNED DEFAULT NULL,
  step_no INT UNSIGNED DEFAULT NULL,
  surface_op VARCHAR(16) NOT NULL DEFAULT 'none',
  replace_start_seq BIGINT UNSIGNED DEFAULT NULL,
  replace_end_seq BIGINT UNSIGNED DEFAULT NULL,
  payload_json JSON NOT NULL,
  payload_chars INT UNSIGNED NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_agent_session_events_session_seq (session_id, seq),
  KEY idx_agent_session_events_session_type (session_id, event_type),
  KEY idx_agent_session_events_session_position (session_id, turn_no, step_no),
  CONSTRAINT fk_agent_session_events_session FOREIGN KEY (session_id) REFERENCES agent_sessions (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
