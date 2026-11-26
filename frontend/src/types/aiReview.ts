/**
 * AI 预审规则类型定义。
 * 对齐《项目实施计划书》4.4 与《LabelHub 课题实现要求》:
 *   - Prompt 模板 + 评分维度 + 判定阈值 + 失败重试策略
 *   - 输出对齐 AIReviewResult.decision = PASS | REJECT | NEED_HUMAN_REVIEW
 *   - Phase 5 实现后端,前端先落契约
 */

import type {
  AiDecision,
  AiReviewExecutionAttempt,
  AiReviewExecutionRouting,
  AiReviewExecutionSafeModel,
  AiReviewExecutionSnapshot,
  AiReviewFieldIssue,
  AiReviewResult,
  AiReviewVerification,
} from './reviewer';

export type {
  AiDecision,
  AiReviewResult,
  AiReviewExecutionAttempt,
  AiReviewExecutionRouting,
  AiReviewExecutionSafeModel,
  AiReviewExecutionSnapshot,
  AiReviewVerification,
};

/* ========== 冻结检索上下文(few-shot 参考样本)= ========== */

/** 历史人工裁决类型(小写,对齐线上人工审核动作 APPROVE/RETURN/REVISE) */
export type AiReviewFewShotHumanDecision = 'approve' | 'return' | 'revise';

/** 单条被冻结进执行快照的 few-shot 参考样本 */
export interface AiReviewFewShotExample {
  sampleId: string;
  humanReviewId: string;
  itemId: string;
  /** 与当前样本的相似度评分;前端展示为相似度百分比 */
  score: number;
  humanDecision: AiReviewFewShotHumanDecision;
  errorTypes: string[];
  originalAnswer: unknown;
  /** null 表示历史人工审核未提供正确答案(仅打回/修订备注,无修订答案) */
  correctedAnswer: unknown | null;
  reason: string;
  fieldChanges: string[];
  referenceInput: { rawPayload: unknown };
}

/** 执行快照中冻结的检索上下文;生产结果与离线 A/B 读取同一 DTO */
export interface AiReviewRetrievalContext {
  retrievalVersion: string;
  examples: AiReviewFewShotExample[];
}

/** 规则启停状态 */
export type AiReviewRuleStatus = 'enabled' | 'disabled';

/** 评分维度:key 为占位符名,label 为展示名,weight 加权,maxScore 维度满分 */
export interface AiReviewDimension {
  key: string;
  label: string;
  weight: number;
  maxScore: number;
}

/** AI 预审规则:Owner 维护 */
export interface AiReviewRule {
  ruleId: string;
  /** 规则名称 */
  name: string;
  /** 作用范围:某个任务,空表示全局默认规则 */
  scopeTaskId?: string;
  scopeTaskTitle?: string;
  /** Prompt 模板,内嵌 {{rawPayload}} / {{answer}} / {{schema}} 占位符 */
  promptTemplate: string;
  /** 评分维度集合 */
  dimensions: AiReviewDimension[];
  /** 判定阈值:total_score >= passThreshold 为 PASS;
   *  needHumanThreshold <= total_score < passThreshold 为 NEED_HUMAN_REVIEW;
   *  低于 needHumanThreshold 为 REJECT */
  passThreshold: number;
  needHumanThreshold: number;
  /** 失败重试上限 */
  maxRetry: number;
  /** 重试退避秒数 */
  retryBackoffSec: number;
  status: AiReviewRuleStatus;
  /** 当前版本号(乐观锁,更新时后端校验) */
  version: number;
  /** 已发布的生产版本号；null 表示从未发布过 */
  publishedVersion?: number | null;
  /** 当前草稿相对已发布版本是否存在未发布变化 */
  hasUnpublishedChanges?: boolean;
  updatedAt: string;
  createdBy: string;
}

/** 创建/更新规则的请求体(后端基于 ruleId 区分) */
export interface AiReviewRuleRequest {
  name: string;
  scopeTaskId?: string;
  promptTemplate: string;
  dimensions: AiReviewDimension[];
  passThreshold: number;
  needHumanThreshold: number;
  maxRetry: number;
  retryBackoffSec: number;
  status: AiReviewRuleStatus;
}

/** 单次 AI 预审作业(对应 ai_review_jobs 表) */
export type AiReviewJobStatus = 'pending' | 'running' | 'success' | 'failed';

export interface AiReviewJob {
  jobId: string;
  annotationId: string;
  taskId: string;
  taskTitle: string;
  ruleId?: string;
  ruleName?: string;
  status: AiReviewJobStatus;
  /** 终态时存在的判定结论 */
  decision?: AiDecision;
  totalScore?: number;
  /** 当前 AI 预审对应的 annotation revision 轮次,1-based */
  roundNo?: number;
  /** 该题在任务中的序号(1-based),后端从 assignments 表计算;缺失时前端回退到 annotationId */
  itemIndex?: number;
  /** 任务总题数,后端从 assignments 表计算;缺失时不显示 */
  itemTotal?: number;
  /** 已尝试次数 */
  attempts?: number;
  retryCount?: number;
  /** 失败时的最后一次错误信息 */
  lastError?: string;
  errorSummary?: string;
  /** 本次模型调用的 token 用量；旧数据可能为空 */
  inputTokens?: number;
  outputTokens?: number;
  totalTokens?: number;
  createdAt: string;
  availableAt?: string;
  startedAt?: string;
  finishedAt?: string;
}

export interface AiReviewJobTimelineItem {
  roundNo: number;
  stage: 'queue' | 'llm' | 'verdict' | 'error';
  title: string;
  status: string;
  decision?: AiDecision;
  score?: number;
  message?: string;
  occurredAt?: string;
}

/** 通用分页结果 */
export interface AiReviewPageResult<T> {
  items: T[];
  page: number;
  pageSize: number;
  total: number;
}

/** 规则列表查询参数 */
export interface ListAiReviewRulesQuery {
  status?: AiReviewRuleStatus;
  taskId?: string;
  page?: number;
  pageSize?: number;
}

/** 作业列表查询参数 */
export interface ListAiReviewJobsQuery {
  status?: AiReviewJobStatus;
  ruleId?: string;
  taskId?: string;
  /** 起止时间 ISO 字符串 */
  startAt?: string;
  endAt?: string;
  page?: number;
  pageSize?: number;
}

export interface AiModelConfig {
  configId: string;
  providerName: string;
  notes?: string;
  licenseUrl?: string;
  apiBaseUrl: string;
  useFullUrl: boolean;
  modelName: string;
  reasoningEffort: 'low' | 'medium' | 'high' | 'xhigh';
  wireApi: 'responses';
  workerConcurrency?: number;
  apiKeyMask?: string;
  /** active = 当前 Agent 使用的配置;inactive = 备用 */
  status: 'active' | 'inactive';
  updatedAt?: string;
  updatedBy?: string;
  createdAt?: string;
}

export interface AiModelConfigRequest {
  providerName: string;
  notes?: string;
  licenseUrl?: string;
  apiBaseUrl: string;
  useFullUrl: boolean;
  modelName: string;
  reasoningEffort: 'low' | 'medium' | 'high' | 'xhigh';
  wireApi: 'responses';
  workerConcurrency?: number;
  apiKey?: string;
}

export interface AiModelModelsRequest {
  apiBaseUrl?: string;
  useFullUrl?: boolean;
  apiKey?: string;
  /** 编辑时绑定具体配置，避免误用其他已启用配置的密钥。 */
  configId?: string;
}

export interface AiModelModelsResponse {
  modelIds: string[];
}

/** 模型路由策略:主模型失败切换与高风险核验路由(单行策略表) */
export interface AiModelRoutingConfig {
  fallbackConfigId: string | null;
  fallbackModelName: string | null;
  fallbackOnFailure: boolean;
  verifyWithFallback: boolean;
  revision: number;
  updatedAt: string;
}

export interface AiModelRoutingRequest {
  fallbackConfigId: string | null;
  fallbackOnFailure: boolean;
  verifyWithFallback: boolean;
  /** 乐观锁:读取到的 revision,后端校验是否陈旧 */
  expectedRevision: number;
}

/** 规则版本摘要 */
export interface AiReviewRuleVersionSummary {
  version: number;
  name: string;
  status: AiReviewRuleStatus;
  changedBy?: string;
  changeReason?: string;
  createdAt: string;
}

/** 规则历史版本完整快照 */
export interface AiReviewRuleVersionDetail {
  version: number;
  name: string;
  scopeTaskId?: string;
  promptTemplate: string;
  dimensions: AiReviewDimension[];
  passThreshold: number;
  needHumanThreshold: number;
  maxRetry: number;
  retryBackoffSec: number;
  status: AiReviewRuleStatus;
  changedBy?: string;
  changeReason?: string;
  createdAt: string;
}

/** 批量删除作业结果 */
export interface AiReviewBatchDeleteResponse {
  deletedCount: number;
  deletedJobIds: string[];
}

/** 按任务批量发起 AI 预审的结果 */
export interface AiReviewBatchEnqueueResult {
  taskId: string;
  eligibleTotal: number;
  created: number;
  retried: number;
  skipped: number;
  failed: number;
  remaining: number;
}

export type AiReviewPreviewMode = 'preview' | 'run';

/** 规则试运行请求：规则草稿 + 单条样本 */
export interface AiReviewRulePreviewRequest extends AiReviewRuleRequest {
  annotationId: string;
  mode: AiReviewPreviewMode;
}

export interface AiReviewParsedPreview {
  scores?: Record<string, number>;
  totalScore?: number;
  decision?: AiDecision;
  comment?: string;
  riskFlags?: string[];
  evidence?: string[];
  fieldIssues?: AiReviewFieldIssue[];
}

export interface AiReviewRulePreviewResult {
  systemPrompt: string;
  userPrompt: string;
  promptChars: number;
  estimatedTokens: number;
  modelName?: string | null;
  rawResponse?: unknown;
  parsed?: AiReviewParsedPreview | null;
  latencyMs: number;
  usage?: {
    inputTokens?: number;
    outputTokens?: number;
    totalTokens?: number;
  } | null;
}

/* ========== 离线 A/B 评估 ========== */

export type AiReviewEvalStatus = 'pending' | 'running' | 'completed' | 'failed' | 'cancelled';

export type AiReviewEvalDataset = 'live' | 'gold';

export interface AiReviewEvalCreateRequest {
  baselineVersion: number;
  candidateVersion: number;
  taskId: string;
  sampleLimit?: number;
  reason?: string;
  /** 数据集来源，缺省 live */
  dataset?: AiReviewEvalDataset;
  /** gold 固定样本 ID；可选，支持逗号分隔输入后由前端拆分为数组 */
  sampleIds?: string[];
}

/** 金标固定样本在评估上下文里的冻结快照 */
export interface AiReviewGoldSample {
  sampleId?: string;
  annotationId?: string;
  expectedDecision?: string;
  expectedScores?: Record<string, number> | null;
  expectedFieldPaths?: string[] | null;
}

/** 评估上下文冻结快照，来自 detail/run 的 evaluationContext 字段 */
export interface AiReviewEvalContext {
  datasetVersion?: string | null;
  bootstrap?: boolean;
  samples?: AiReviewGoldSample[] | null;
  environmentHash?: string | null;
  manifestHash?: string | null;
  baselineVersion?: number;
  candidateVersion?: number;
  [key: string]: unknown;
}

/** 金标评测每版本指标；缺失指标为 null，由 UI 显示为 “—” */
export interface AiReviewGoldVersionStats {
  successCount?: number | null;
  completionRate?: number | null;
  falseRejectRate?: number | null;
  falsePassRate?: number | null;
  strictAgreementRate?: number | null;
  coverage?: number | null;
  needHumanRate?: number | null;
  avgTotalTokens?: number | null;
  avgLatencyMs?: number | null;
  fieldIssuePrecision?: number | null;
  fieldIssueRecall?: number | null;
  fieldTruePositive?: number | null;
  fieldFalsePositive?: number | null;
  fieldFalseNegative?: number | null;
  fieldLabeledSamples?: number | null;
  scoreMAE?: number | null;
  comparedDimensions?: number | null;
  confidenceECE?: number | null;
  confidenceSamples?: number | null;
  confidenceBuckets?: Array<{
    count: number;
    avgConfidence?: number | null;
    accuracy?: number | null;
  }> | null;
}

/** summary.gold：金标评测汇总 */
export interface AiReviewEvalGoldSummary {
  bootstrap?: boolean;
  sampleCount?: number;
  approveCount?: number;
  rejectCount?: number;
  baseline?: AiReviewGoldVersionStats | null;
  candidate?: AiReviewGoldVersionStats | null;
}

export interface AiReviewOptimizationScreening {
  sampleId: string;
  expectedDecision: AiDecision;
  baselineDecision: AiDecision;
  candidateDecision: AiDecision;
  candidateCount: number;
  regression?: boolean;
}

export interface AiReviewOptimization {
  taskId: string;
  baselineVersion: number;
  baselinePrompt: string;
  candidate: AiReviewRule;
  reason: string;
  screening: AiReviewOptimizationScreening;
  evaluationRunId?: string | null;
  excludedItemIds: string[];
}

export interface AiReviewOptimizationStep {
  stage: 'queued' | 'preparing' | 'generating' | 'baseline' | 'replay';
  sampleCount?: number;
  sampleId?: string;
  candidateCount?: number;
  index?: number;
}

export interface AiReviewOptimizationProposal {
  id: string;
  baselineVersion: number;
  baselinePrompt: string;
  recommendedId: number;
  choices: Array<{
    id: number;
    promptTemplate: string;
    reason: string;
    screening: AiReviewOptimizationScreening;
  }>;
}

export interface AiReviewOptimizationState {
  status: 'idle' | 'running' | 'awaiting_decision' | 'ready' | 'failed';
  result: AiReviewOptimization | null;
  error: string | null;
  steps: AiReviewOptimizationStep[];
  proposal: AiReviewOptimizationProposal | null;
}

/** 发布当前候选草稿的请求体 */
export interface AiReviewPublishRequest {
  evaluationRunId: string;
  expectedVersion: number;
}

/** 发布成功后的精简响应；管理端完整字段见 get rule。 */
export interface AiReviewReleaseResponse {
  ruleId: string;
  publishedVersion: number | null;
  version: number;
  status: AiReviewRuleStatus;
  hasUnpublishedChanges: boolean;
}

/** gold 标签（金标答案）读写契约 */
export interface AiReviewGoldLabels {
  sampleId: string;
  expectedScores: Record<string, number> | null;
  expectedFieldPaths: string[] | null;
  labelsHash: string | null;
}

export interface AiReviewGoldLabelsRequest {
  expectedScores: Record<string, number> | null;
  expectedFieldPaths: string[] | null;
}

export interface AiReviewEvalVersionStats {
  successCount: number;
  reviewedCount: number;
  passSamples: number;
  rejectSamples: number;
  needHumanSamples: number;
  falseReturnCount: number;
  missCount: number;
  strictAgreeCount: number;
  falseReturnRate: number;
  missRate: number;
  agreementRate: number;
  totalTokens: number;
}

export interface AiReviewEvalSummary {
  sampleCount?: number;
  humanReviewedCount?: number;
  decisionChangedCount?: number;
  scoreComparedCount?: number;
  avgScoreDelta?: number;
  baselineTokens?: number;
  candidateTokens?: number;
  baseline?: AiReviewEvalVersionStats | null;
  candidate?: AiReviewEvalVersionStats | null;
  falseReturnDelta?: number;
  missDelta?: number;
  agreementRateDelta?: number;
  /** 金标评测汇总；live A/B 评测时为 undefined */
  gold?: AiReviewEvalGoldSummary | null;
}

export interface AiReviewEvalRun {
  runId: string;
  ruleId: string;
  baselineVersion: number;
  candidateVersion: number;
  taskId: string;
  taskTitle?: string | null;
  sampleLimit: number;
  status: AiReviewEvalStatus;
  totalItems: number;
  completedItems: number;
  failedItems: number;
  summary?: AiReviewEvalSummary | null;
  /** 评估上下文冻结快照（gold 固定样本、哈希等），可能在 run 或 detail 上返回 */
  evaluationContext?: AiReviewEvalContext | null;
  errorSummary?: string | null;
  createdBy?: string | null;
  createdAt: string;
  startedAt?: string;
  finishedAt?: string;
}

export interface AiReviewEvalItem {
  itemId: string;
  annotationId: string;
  ruleVersion: number;
  status: 'pending' | 'running' | 'success' | 'failed';
  decision?: AiDecision | null;
  totalScore?: number | null;
  scores?: Record<string, number> | null;
  comment?: string | null;
  riskFlags: string[];
  evidence: string[];
  fieldIssues: AiReviewFieldIssue[];
  inputTokens?: number | null;
  outputTokens?: number | null;
  totalTokens?: number | null;
  latencyMs?: number | null;
  errorSummary?: string | null;
  humanDecision?: string | null;
  executionSnapshot?: AiReviewExecutionSnapshot | null;
}

/* ========== 人工反馈样本库（AI 预审第5项） ========== */

/** 人工反馈错误类型 */
export type AiReviewFeedbackErrorType =
  | 'FALSE_REJECT'
  | 'FALSE_PASS'
  | 'FIELD_CORRECTION'
  | 'AGREEMENT'
  | 'NO_AI_REFERENCE'
  | 'UNCLASSIFIED';

/** 样本用途标记：training = 训练集, gold = 金标, excluded = 排除 */
export type AiReviewFeedbackRole = 'training' | 'gold' | 'excluded';

/** 反馈样本列表查询参数 */
export interface ListAiReviewFeedbackQuery {
  taskId?: string;
  errorType?: AiReviewFeedbackErrorType;
  role?: AiReviewFeedbackRole;
  page?: number;
  pageSize?: number;
}

/** 反馈样本列表行（仅摘要，可空关联按后端 DTO） */
export interface AiReviewFeedbackSampleList {
  sampleId: string;
  humanReviewId?: string;
  annotationId?: string;
  assignmentId?: string;
  itemId?: string;
  taskId?: string;
  taskTitle?: string;
  sourceJobId?: string;
  ruleId?: string;
  ruleVersion?: number;
  ruleName?: string;
  humanDecision?: string;
  reasonSummary?: string;
  errorTypes?: string[];
  inputSource?: string;
  datasetRole?: AiReviewFeedbackRole;
  aiDecision?: string;
  aiTotalScore?: number;
  createdAt?: string;
}

/**
 * 反馈样本详情（与用途变更响应共用结构）：
 * 可变 JSON 字段使用 unknown，由前端安全序列化展示。
 */
export interface AiReviewFeedbackSampleDetail {
  sampleId: string;
  humanReviewId?: string;
  roundNo?: number;
  annotationId?: string;
  assignmentId?: string;
  itemId?: string;
  taskId?: string;
  taskTitle?: string;
  sourceJobId?: string;
  ruleId?: string;
  ruleVersion?: number;
  ruleName?: string;
  humanDecision?: string;
  reason?: string;
  errorTypes?: string[];
  originalAnswer?: unknown;
  correctedAnswer?: unknown;
  fieldChanges?: unknown;
  inputSnapshot?: unknown;
  aiResultSnapshot?: unknown;
  inputSource?: string;
  datasetRole?: AiReviewFeedbackRole;
  reviewerName?: string;
  labelerName?: string;
  createdAt?: string;
}

export interface AiReviewEvalDetail {
  run: AiReviewEvalRun;
  items: AiReviewEvalItem[];
  /** 兼容后端把评估上下文挂在 detail 上返回的情况 */
  evaluationContext?: AiReviewEvalContext | null;
}

/* ========== 固定金标阈值校准 ========== */

/** 阈值校准请求：基于某个任务的金标样本，为指定规则版本搜索候选阈值。 */
export interface AiReviewCalibrationRequest {
  taskId: string;
  version: number;
  /** 误杀率上限，范围 [0,1]，默认 0.05 */
  maxFalseRejectRate?: number;
  /** 最低覆盖率，范围 (0,1]，默认 0.5 */
  minCoverage?: number;
  /** 阈值搜索步长，范围 [1,10] 的整数，默认 5 */
  thresholdStep?: number;
}

/** 后端实际采用的校准约束（可能与请求不同，如被钳制到合法范围）。 */
export interface AiReviewCalibrationConstraints {
  maxFalseRejectRate: number;
  minCoverage: number;
  thresholdStep: number;
}

/** 校准点指标：未知数字用 null 表示，前端按 null 渲染为 "-"。 */
export interface AiReviewCalibrationMetrics {
  falseRejectRate: number | null;
  falsePassRate: number | null;
  strictAgreementRate: number | null;
  needHumanRate: number | null;
  coverage: number | null;
}

/** 基线 / 候选 / 推荐阈值点。 */
export interface AiReviewCalibrationPoint {
  weights: Record<string, number>;
  passThreshold: number | null;
  needHumanThreshold: number | null;
  metrics: AiReviewCalibrationMetrics;
}

/** 校准样本清单：记录本次结论基于哪些样本与规则版本，避免跨规则串用。 */
export interface AiReviewCalibrationManifest {
  policyVersion: string;
  sampleIds: string[];
  sampleHash: string;
  eligibleCount: number;
  excludedCount: number;
  exclusionReasons: Record<string, number>;
  approveCount: number;
  rejectCount: number;
  ruleVersion: number;
  ruleHash: string;
  createdAt: string;
}

export interface AiReviewCalibrationResult {
  manifest: AiReviewCalibrationManifest;
  constraints: AiReviewCalibrationConstraints;
  baseline: AiReviewCalibrationPoint | null;
  candidates: AiReviewCalibrationPoint[];
  recommendation: AiReviewCalibrationPoint | null;
  candidateCount: number;
  searchTruncated: boolean;
  warnings: string[];
}
