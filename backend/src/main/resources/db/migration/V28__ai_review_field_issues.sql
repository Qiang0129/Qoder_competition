ALTER TABLE ai_review_jobs
  ADD COLUMN field_issues_json JSON NULL AFTER evidence_json;
