-- 完整执行快照独立于模型响应，旧 Agent 和历史结果保持 NULL。
-- 部署时先执行本迁移，再更新后端；旧后端可忽略新增列。
-- 按列判断，兼容第一次 DDL 成功、第二次失败后重跑的情况。
SET @snapshot_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.columns
         WHERE table_schema = DATABASE() AND table_name = 'ai_review_jobs'
           AND column_name = 'execution_snapshot_json'),
  'SELECT 1',
  'ALTER TABLE ai_review_jobs ADD COLUMN execution_snapshot_json JSON NULL'
);
PREPARE snapshot_stmt FROM @snapshot_ddl;
EXECUTE snapshot_stmt;
DEALLOCATE PREPARE snapshot_stmt;

SET @snapshot_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.columns
         WHERE table_schema = DATABASE() AND table_name = 'ai_review_eval_items'
           AND column_name = 'execution_snapshot_json'),
  'SELECT 1',
  'ALTER TABLE ai_review_eval_items ADD COLUMN execution_snapshot_json JSON NULL'
);
PREPARE snapshot_stmt FROM @snapshot_ddl;
EXECUTE snapshot_stmt;
DEALLOCATE PREPARE snapshot_stmt;
