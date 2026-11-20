-- 第6项：为 AI 预审任务与离线 A/B 项保存冻结的 few-shot 上下文。
-- 上下文在领取/创建评估时检索一次并冻结，complete/执行器只按 DB 值核验，不重新检索。
-- 旧 Agent 与历史数据保持 NULL；按列判断，兼容 DDL 重跑。
SET @context_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.columns
         WHERE table_schema = DATABASE() AND table_name = 'ai_review_jobs'
           AND column_name = 'context_snapshot_json'),
  'SELECT 1',
  'ALTER TABLE ai_review_jobs ADD COLUMN context_snapshot_json JSON NULL'
);
PREPARE context_stmt FROM @context_ddl;
EXECUTE context_stmt;
DEALLOCATE PREPARE context_stmt;

SET @context_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.columns
         WHERE table_schema = DATABASE() AND table_name = 'ai_review_eval_items'
           AND column_name = 'context_snapshot_json'),
  'SELECT 1',
  'ALTER TABLE ai_review_eval_items ADD COLUMN context_snapshot_json JSON NULL'
);
PREPARE context_stmt FROM @context_ddl;
EXECUTE context_stmt;
DEALLOCATE PREPARE context_stmt;
