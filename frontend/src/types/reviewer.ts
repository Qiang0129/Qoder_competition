/**
 * Reviewer 端业务类型定义。
 * 字段命名严格对齐《项目实施计划书》4.5 / 5.1 / 5.2 与《LabelHub 课题实现要求》:
 *   - 状态机:DRAFT → SUBMITTED → AI_REVIEWING → REVIEWING → APPROVED / RETURNED / REVISED → ACCEPTED / EXPORTED
 *   - 审核动作:APPROVE / RETURN / REVISE / ESCALATE_TO_DISPUTE
 *   - 抽检比例 / AI 一致率 / 争议样本是 4.6 数据看板的核心指标
 */

import type { SchemaField, SchemaTab } from './schema';
import type { AiReviewRetrievalContext } from './aiReview';

export type ReviewDecision = 'APPROVE' | 'RETURN' | 'REVISE' | 'ESCALATE';

export type ReviewBatchStatus = 'pending' | 'active' | 'in_review' | 'completed';

export type AiDecision = 'PASS' | 'REJECT' | 'NEED_HUMAN_REVIEW';

/** 审核优先级(用于队列排序) */
export type ReviewPriority = 'high' | 'normal' | 'low';

/** 待审批次摘要(队列卡片用) */
export interface ReviewBatch {
  batchId: string;
  taskId: string;
  taskTitle: string;
  taskType: string;
  /** 该批次待审条目总数 */
  pending: number;
  /** 已审条目数 */
  reviewed: number;
  /** AI 标记需人工复核数 */
  needHumanReview: number;
  /** 抽检比例(0-1) */
  samplingRatio: number;
  /** 优先级 */
  priority: ReviewPriority;
  status: ReviewBatchStatus;
  /** 审核员 ID(指派制) */
  reviewerId?: string;
  /** SLA 截止时间 */
  deadline?: string;
  updatedAt: string;
}

/** 单条待审注释(进入审核台逐条 review) */
export interface AnnotationToReview {
  annotationId: string;
  assignmentId: string;
  itemId: string;
  schemaVersionId: string;
  labelerName: string;
  submittedAt: string;
  /** 所属任务(AI 预审按任务分组展示用) */
  taskId?: string;
  taskTitle?: string;
  taskType?: string;
  /** 该题在当前标注员任务作业中的序号(1-based),用于和 Labeler 答题页题序对齐 */
  itemIndex?: number;
  /** 标注员实际填写的 answer */
  answerJson: Record<string, unknown>;
  /** 上一轮提交的答案(多轮复审对比用,首轮为空) */
  previousAnswerJson?: Record<string, unknown>;
  /** 原始题目展示数据 */
  rawPayload: Record<string, unknown>;
  /** 提交时的 Schema Tab 快照,用于 Reviewer 修订时保持与 Labeler 一致的表单分组 */
  schemaTabs?: SchemaTab[];
  /** 提交时的 Schema 字段快照,用于 Reviewer 直接修订 */
  schemaFields?: SchemaField[];
  /** AI 预审结果(可能为空,代表 AI 还在排队) */
  aiResult?: AiReviewResult;
  /** 人工审核状态:null = 还没审 */
  decision?: ReviewDecision;
  revisionNo: number;
  /** 是否被标为争议样本 */
  isDispute?: boolean;
  /** 审核阶段时间线:按 assignment 聚合的多轮 AI 预审与人工审核 */
  reviewTimeline?: ReviewTimelineStage[];
  /** 已完成视图回填:最后一轮人工裁决理由 */
  humanReason?: string;
  /** 已完成视图回填:最后一轮人工裁决时间(yyyy-MM-dd HH:mm:ss) */
  humanReviewedAt?: string;
  /** 已完成视图回填:最后一轮人工裁决审核员姓名 */
  humanReviewerName?: string;
}

/** 待审/已完成/全部 视图,用于切换 AI 预审任务列表过滤 */
export type ReviewerListView = 'pending' | 'reviewed' | 'all';

export interface ReviewTimelineStage {
  roundNo: number;
  stage: 'ai_review' | 'human_review';
  title: string;
  status: 'pending' | 'completed' | 'failed';
  actor: string;
  decision?: string;
  score?: number;
  comment?: string;
  reason?: string;
  occurredAt?: string;
}

/**
 * AI 预审「按任务」聚合摘要,用于 AI 预审页的任务列表(可展开)。
 * 后端建议端点:GET /reviewer/ai-review/tasks
 */
export interface AiReviewTaskSummary {
  taskId: string;
  taskTitle: string;
  taskType?: string;
  /** 该任务下已出 AI 结论的标注总数 */
  total: number;
  /** 各决策计数 */
  passCount: number;
  needHumanCount: number;
  rejectCount: number;
  /** 尚未人工裁决的条数(用于角标提示) */
  pendingHuman: number;
  /** 当前 reviewer 已审过的条数(view=reviewed/all 时有效) */
  reviewedCount?: number;
  updatedAt?: string;
}

/** AI 预审结果,字段对齐计划书 4.4 AIReviewResult */
export interface AiReviewFieldIssue {
  fieldName: string;
  fieldLabel?: string;
  severity: 'high' | 'medium' | 'low';
  issueType: string;
  message: string;
  suggestion?: string;
  evidence?: string;
}

/** 快照 prompt 的形状(初审与核验共用) */
export interface AiReviewExecutionPrompt {
  system: string;
  user: string;
  outputSchema: Record<string, unknown>;
  outputSchemaName: string;
  strictOutputSchema: boolean;
  maxTurns: number;
}

/**
 * 快照中的安全模型配置:不包含 apiKey,端点已剔除 user-info/query/fragment 等可能携带凭据的部分。
 * v3 路由快照在 routing/attempts/verification 中复用同一形状;旧 v1/v2 快照的 model 与其兼容。
 */
export interface AiReviewExecutionSafeModel {
  configId?: string;
  endpoint: string;
  useFullUrl: boolean;
  model: string;
  reasoningEffort: string | null;
  wireApi: string;
  timeoutMs: number;
}

/** 单次模型调用尝试(初审与核验共用形状;失败尝试会记录 errorCode) */
export interface AiReviewExecutionAttempt {
  phase: 'initial' | 'repair';
  userPrompt: string;
  userPromptHash: string;
  success: boolean;
  errorCode?: string;
  rawResponse?: unknown;
  usage?: { inputTokens: number | null; outputTokens: number | null; totalTokens: number | null };
  latencyMs?: number;
  /** v3 新增:该次调用命中的路由 */
  route?: 'primary' | 'fallback';
  /** v3 新增:该次调用实际使用的安全模型配置(不含密钥) */
  model?: AiReviewExecutionSafeModel;
  /** v3 新增:失败尝试是否可重试;成功尝试后端不写该字段 */
  retryable?: boolean;
}

/**
 * v3 路由策略快照:主/备安全模型与本次执行最终命中结果。
 * 仅出现在 schemaVersion=3 快照;v1/v2 快照无此对象,前端显示「未记录」。
 */
export interface AiReviewExecutionRouting {
  policyVersion: string;
  revision: number;
  fallbackOnFailure: boolean;
  verifyWithFallback: boolean;
  primary: AiReviewExecutionSafeModel;
  fallback: AiReviewExecutionSafeModel | null;
  selectedRoute: 'primary' | 'fallback';
  reason: 'primary_succeeded' | 'fallback_after_failure';
}

/** 第二阶段独立核验结果(v2 快照新增;历史结果无此对象) */
export interface AiReviewVerification {
  /** 核验策略版本,如 evidence-verification-v1 */
  policyVersion: string;
  /** 系统按确定性算分/风险标记判定是否需要核验,与模型输出无关 */
  required: boolean;
  /** not_required = 无需核验;confirmed = 证据支持;disputed = 证据不支持;unavailable = 核验失败 */
  status: 'not_required' | 'confirmed' | 'disputed' | 'unavailable';
  /** 证据是否支持初审结论;not_required/unavailable 时为 null */
  supported: boolean | null;
  /** 模型自报置信度 [0,1];未经校准,仅供参考 */
  confidence: number | null;
  /** 核验理由;unavailable 时为稳定错误摘要 */
  reason: string | null;
  /** 引用原文片段;not_required 时为空数组 */
  evidence: string[];
  /** 核验 Prompt 快照;not_required/unavailable 未构造 Prompt 时为 null */
  prompt: AiReviewExecutionPrompt | null;
  /** 核验调用尝试记录,独立于初审 attempts */
  attempts: AiReviewExecutionAttempt[];
  /** v3 新增:核验命中的路由(仅 required 时写入) */
  route?: 'primary' | 'fallback';
  /** v3 新增:核验实际使用的安全模型配置(仅 required 时写入,不含密钥) */
  model?: AiReviewExecutionSafeModel;
}

/** 当次执行条件；由 Agent 捕获、后端验证，历史结果不会补造此对象。 */
export interface AiReviewExecutionSnapshot {
  schemaVersion: 1 | 2 | 3;
  capturedAt: string;
  source: 'job' | 'preview';
  identity: { taskId?: string; annotationId?: string; jobId?: string };
  input: { taskTitle: string | null; rawPayload: unknown; answerJson: unknown; schemaSnapshot: unknown };
  rule: { ruleId?: string; version?: number; [key: string]: unknown };
  prompt: AiReviewExecutionPrompt;
  /** 实际初审最终成功的模型(安全配置,v3 含可选 configId;v1/v2 无 configId) */
  model: AiReviewExecutionSafeModel;
  scoring: {
    policyVersion: string;
    roundingDecimals: number;
    dimensionMaxScore: number;
    defaultPassThreshold: number;
    defaultNeedHumanThreshold: number;
  };
  /** v1 为五类必填哈希;v2 追加可选的 verification 哈希,冻结检索上下文追加 context 哈希;v3 追加 routing 哈希 */
  hashes: Record<'input' | 'rule' | 'prompt' | 'model' | 'scoring', string> & {
    verification?: string;
    context?: string;
    routing?: string;
  };
  attempts: AiReviewExecutionAttempt[];
  /** v2 新增:第二阶段独立核验结果;旧历史结果或旧版本 Agent 缺省时为 undefined/null(v2 无须核验时也有 not_required 对象) */
  verification?: AiReviewVerification | null;
  /** 冻结的 few-shot 检索上下文;旧历史结果或未启用检索时为 undefined/null */
  context?: AiReviewRetrievalContext | null;
  /** v3 新增:路由策略与命中结果;v1/v2 快照或旧 Agent 缺省时为 undefined/null */
  routing?: AiReviewExecutionRouting | null;
}

export interface AiReviewResult {
  scores: {
    relevance?: number;
    accuracy?: number;
    format_compliance?: number;
    safety?: number;
    [key: string]: number | undefined;
  };
  total_score: number;
  decision: AiDecision;
  comment: string;
  risk_flags: string[];
  evidence: string[];
  field_issues?: AiReviewFieldIssue[];
  /** AI 规则/模型版本标识(如 v2.3 · doubao-pro-32k),展示用 */
  version?: string;
  modelName?: string;
  /** Agent 完成本轮审核时使用的规则快照,AI Reviewer 详情页展示用 */
  promptSnapshot?: string;
  executionSnapshot?: AiReviewExecutionSnapshot | null;
}

/** 提交审核结论的请求体 */
export interface SubmitReviewRequest {
  decision: ReviewDecision;
  /** 驳回时必填:具体原因 */
  reason?: string;
  /** 备注 */
  note?: string;
  /** 是否升级到争议样本审议 */
  escalate?: boolean;
  /** 直接修订时提交的修订后答案 */
  answerJson?: Record<string, unknown>;
}

/** 争议样本 */
export interface DisputeItem {
  disputeId: string;
  annotationId: string;
  taskId: string;
  taskTitle: string;
  reason: string;
  /** 升级争议的 Reviewer ID */
  raisedById?: string;
  raisedBy: string;
  raisedAt: string;
  /** 当前状态 */
  status: 'open' | 'resolved';
  /** 升级发生在初审或复审阶段 */
  escalationStageLabel?: string;
  /** 当前 Reviewer 是否可终审该争议 */
  canResolve?: boolean;
  /** 该样本经历的审核轮次 */
  rounds: number;
}

export interface DisputeDetail {
  dispute: DisputeItem;
  annotation: AnnotationToReview;
}

/** 通用分页 */
export interface ReviewerPageResult<T> {
  items: T[];
  page: number;
  pageSize: number;
  total: number;
}

/** Reviewer 看板概览(用于工作概览页) */
export interface ReviewerOverview {
  rangeDays: number;
  pendingBatches: number;
  todayApproved: number;
  todayReturned: number;
  todayDisputes: number;
  /** 我审核的累计条数 */
  reviewedTotal: number;
  /** AI 一致率:AI 预审与我的人工最终裁决的严格一致比例 */
  consistencyRate: number;
  /** PASS 抽检覆盖率:已复核的 PASS 样本 / 出结论窗口内全部 PASS 样本 */
  samplingCoverage: number;
}

/** Reviewer 审核报表汇总,后端真实报表接口接入后使用 */
export interface ReviewerReportSummary {
  rangeDays: number;
  approveRate: number;
  returnRate: number;
  disputeRate: number;
  /** AI 一致率:与 ReviewerOverview.consistencyRate 同口径 */
  aiConsistencyRate: number;
  reviewedTotal: number;
  trend: Array<{
    label: string;
    approve: number;
    return: number;
    dispute: number;
  }>;
}

/** Reviewer 审核明细导出参数 */
export interface ReviewerReviewDetailExportParams {
  rangeDays?: number;
  format?: 'csv';
  taskId?: string;
  decision?: ReviewDecision | 'ALL';
}
