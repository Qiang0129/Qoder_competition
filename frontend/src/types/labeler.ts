import type { SchemaField, SchemaTab } from './schema';
import type { AiReviewFieldIssue } from './reviewer';

/**
 * Labeler 端业务类型定义。
 * 字段以《LabelHub Project Implementation Plan EN》5.1 数据模型与 5.2 API spec 为准,
 * 后端实现完成后可直接对齐字段,无需重构调用层。
 */

/** 任务在市场中的可见状态(已发布且未结束才会出现在市场列表) */
export type TaskStatus = 'draft' | 'published' | 'paused' | 'ended';

/** 任务的分发策略:先到先得 / 指派 / 配额抢单(对齐计划书 4.1) */
export type AssignStrategy = 'first-come' | 'assigned' | 'quota';

/** 媒体类型,呼应 dataset.ts 中的同名定义 */
export type TaskMediaType = 'text' | 'image' | 'video' | 'markdown';

/** 标注项在标注员侧的状态 */
export type ItemStatus = 'available' | 'claimed' | 'submitted' | 'returned' | 'accepted' | 'voided';

/** 标注答卷(annotation)的状态,呼应计划书 4.4/4.5 状态机 */
export type AnnotationStatus =
  | 'DRAFT'
  | 'SUBMITTED'
  | 'AI_REVIEWING'
  | 'REVIEWING'
  | 'RETURNED'
  | 'ACCEPTED'
  | 'EXPORTED'
  | 'VOIDED';

/** 任务市场展示用的任务摘要 */
export interface MarketTask {
  taskId: string;
  title: string;
  taskType: string;
  /** 任务类型 key,用于按类型筛选;qa_quality / preference_compare / ... */
  taskTypeKey?: string;
  description?: string;
  /** 标签,与 Owner 端创建任务时填的 tags 对应 */
  tags?: string[];
  /** 标注模板 schema 版本,Renderer 渲染时按此版本拉取 */
  schemaVersionId: string;
  /** 计划书 6.1 Phase 2 所述 first-come-first-served 配额 */
  remainingQuota: number;
  totalQuota: number;
  deadline?: string;
  /** 单条贡献分(共建语料激励,非现金) */
  contributionPerItem?: number;
  /** 贡献上限说明(如「月度上限 15000 分」),用于卡片角标 */
  contributionCap?: string;
  /** 分发策略:先到先得 / 指派 / 配额抢单 */
  assignStrategy: AssignStrategy;
  /** 主要媒体类型,用于过滤与卡片角标 */
  mediaTypes: TaskMediaType[];
  /** Owner 名 / 团队 */
  ownerName: string;
  /** 是否启用 AI 预审 */
  aiReviewEnabled: boolean;
  /** 是否开启 LLM 标注助手,用于任务市场展示真实发布配置 */
  llmAssistEnabled?: boolean;
  /** AI 预审规则名 */
  aiReviewRule?: string;
  /** 发布时间(ISO 字符串) */
  publishedAt: string;
  /** 标注员可领取的最大条数(超过则提示已达上限) */
  maxClaimPerUser?: number;
  /** 是否已被当前用户认领过(展示"继续作答" CTA) */
  claimedByMe?: boolean;
  /** 后端任务状态,用于区分发布中与截止结算后的 ended */
  state?: TaskStatus;
  /** 是否已经过截止时间或已被截止结算 */
  expired?: boolean;
  /** 当前用户是否可领取 */
  claimable?: boolean;
  /** 后端计算后的状态文案,如可认领/已截止/配额已满 */
  statusLabel?: string;
  /** 是否因月度贡献上限而不可继续认领 */
  contributionCapExceeded?: boolean;
  /** 月度贡献上限提示文案 */
  contributionCapMessage?: string;
  monthlyAcceptedContribution?: number | null;
  monthlyPendingContribution?: number | null;
  monthlyProjectedContribution?: number | null;
  monthlyContributionCap?: number | null;
}

/** 任务市场顶部 KPI，由后端按当前标注员的领取资格与待办作业统计 */
export interface MarketTaskStats {
  availableTasks: number;
  /** 平均单条贡献分 */
  avgContributionPerItem: number;
  /** 未来 48 小时内截止，可领取或有本人待做/返工作业的任务数 */
  expiringSoonTasks: number;
}

/** 用户已经认领的标注作业项 */
export interface Assignment {
  assignmentId: string;
  taskId: string;
  itemId: string;
  status: ItemStatus;
  lockedUntil?: string;
  schemaVersionId: string;
  /** 任务展示标题,用于"我的任务"列表 */
  taskTitle?: string;
  /** 任务类型展示名 */
  taskType?: string;
  /** 任务类型 key,用于筛选和样式 */
  taskTypeKey?: string;
  /** Owner 名 / 团队 */
  ownerName?: string;
  publishedAt?: string;
  deadline?: string;
  /** 当前任务已认领/总配额进度 */
  quotaUsed?: number;
  quotaTotal?: number;
  /** 是否已有草稿,用于区分开始答题和继续答题 */
  hasDraft?: boolean;
  /** 是否已有正式提交记录,用于区分作答入口和查看入口 */
  hasSubmittedAnnotation?: boolean;
  /** assignment 时间字段 */
  claimedAt?: string;
  submittedAt?: string;
  updatedAt?: string;
  /** 上一次提交的答卷,用于打回修改 */
  lastAnnotation?: Annotation;
}

/** 单条标注答卷 */
export interface Annotation {
  annotationId: string;
  assignmentId: string;
  schemaVersionId: string;
  answerJson: Record<string, unknown>;
  schemaSnapshot?: {
    fields?: SchemaField[];
    [key: string]: unknown;
  } | null;
  status: AnnotationStatus;
  revisionNo: number;
  /** 审核员驳回原因 */
  returnReason?: string;
}

/** 草稿(自动保存与离开页面保存) */
export interface Draft {
  assignmentId: string;
  answerJson: Record<string, unknown>;
  updatedAt: string;
}

/** 草稿箱列表项 */
export interface LabelerDraft {
  assignmentId: string;
  taskId: string;
  itemId: string;
  title: string;
  taskTitle: string;
  taskType: string;
  taskTypeKey: string;
  schemaVersionId: string;
  schemaVersion: string;
  updatedAt: string;
  editable: boolean;
}

export type ReturnedItemSource = 'all' | 'human_return' | 'reworked' | 'reviewed' | 'ai_pre_reject';

export type ReturnedItemSourceCode = 'HUMAN_REVIEW_RETURN' | 'AI_PRE_REJECT';

export type ReturnedItemReworkStatus =
  | 'RETURNED'
  | 'REWORK_SUBMITTED'
  | 'REVIEW_APPROVED'
  | 'REVIEW_REVISED'
  | 'REVIEW_ESCALATED'
  | 'AI_PRE_REJECT';

/** Labeler 打回项/AI 预打回列表项 */
export interface LabelerReturnedItem {
  source: ReturnedItemSourceCode;
  sourceLabel: string;
  assignmentId: string;
  annotationId: string;
  taskId: string;
  itemId: string;
  title: string;
  taskTitle: string;
  taskType: string;
  taskTypeKey: string;
  schemaVersionId: string;
  revisionNo: number;
  updatedAt: string;
  reviewerName: string;
  reviewRoundNo?: number | null;
  reviewStageNo?: number | null;
  reviewStageLabel?: string;
  humanReason: string;
  aiDecision: string;
  aiComment: string;
  aiTotalScore?: number | null;
  aiRiskFlags: string[];
  aiEvidence: string[];
  aiFieldIssues?: AiReviewFieldIssue[];
  resubmitDeadline: string;
  editable: boolean;
  expiredReason: string;
  actionable: boolean;
  actionText: string;
  reworkStatus: ReturnedItemReworkStatus;
  reworkStatusLabel: string;
  reviewDecision: string;
  reviewResultLabel: string;
  reviewResultReason: string;
  reviewedAt: string;
  reworkSubmittedAt: string;
  reviewTimeline?: LabelerItemHistory[];
}

/** 提交答卷请求体 */
export interface SubmitAnnotationRequest {
  schemaVersionId: string;
  answerJson: Record<string, unknown>;
  schemaDigest?: string;
  draftVersion?: number;
}

/** 当前任务的正式提交进度；完整草稿及未重提的修改均不算完成。 */
export interface AssignmentSubmissionProgress {
  taskId: string;
  total: number;
  submittedCount: number;
  pendingCount: number;
  firstPendingAssignmentId: string | null;
}

export interface BatchSubmitResponse {
  taskId: string;
  submittedCount: number;
  annotationIds: string[];
}

export interface BatchSubmitInvalidItem {
  assignmentId: string;
  itemId: string;
  index: number;
  reason: string;
  fieldErrors?: Record<string, string>;
}

export interface LabelerContribution {
  submittedCount: number;
  approvedCount: number;
  returnedCount: number;
  rejectedCount?: number;
  disputedCount?: number;
}

export type LabelerItemHistoryType = 'submit' | 'ai_review' | 'human_review' | 'rework';

export type LabelerItemHistoryStatus = 'pending' | 'completed' | 'current';

export interface LabelerItemHistory {
  id: string;
  type: LabelerItemHistoryType;
  title: string;
  actor: string;
  decision?: string | null;
  reason?: string | null;
  comment?: string | null;
  score?: number | null;
  occurredAt?: string;
  status: LabelerItemHistoryStatus;
}

/** 答题页拉取的题目内容(包含原题数据 + Schema 字段定义) */
export interface AssignmentItem {
  assignmentId: string;
  taskId: string;
  taskTitle: string;
  itemId: string;
  /** 当前作业项状态,用于区分可编辑答题和只读查看 */
  status: ItemStatus;
  /** 后端根据状态和任务截止时间计算出的编辑权限 */
  editable?: boolean;
  /** 任务截止时间,用于页面提示 */
  deadline?: string;
  resubmitDeadline?: string;
  lockReason?: string;
  schemaVersionId: string;
  schemaDigest?: string;
  /** 原题数据(根据 media_type 渲染:text / image / video / markdown) */
  rawPayload: {
    media_type: 'text' | 'image' | 'video' | 'markdown';
    media_url?: string;
    content_markdown?: string;
    /** 题目正文,例如 prompt / model_answer / origin_title */
    [key: string]: unknown;
  };
  /** Schema Tab 元数据,用于把字段分组渲染为多页标注表单 */
  tabs?: SchemaTab[];
  /** Schema 字段定义,Renderer 按此渲染表单 */
  fields: SchemaField[];
  /** 当前 assignment 在批次中的索引,用于 prev/next 按钮 */
  position: {
    index: number;
    total: number;
    prevAssignmentId?: string;
    nextAssignmentId?: string;
    /** 该任务下当前标注员全部作业项的有序 id 列表,用于进度条点击任意题跳转 */
    assignmentIds?: string[];
    /** 与 assignmentIds 同序的逐题状态:completed 绿 / incomplete 黄 / empty 灰 */
    statuses?: Array<'completed' | 'incomplete' | 'empty'>;
  };
  /** 上一次提交被打回的备注(若有) */
  returnReason?: string;
  /** 当前已存的草稿(可空) */
  draft?: { answerJson: Record<string, unknown>; updatedAt: string };
  /** 最新一版正式提交答案,用于已提交题目回显和打回修改基线 */
  latestAnnotation?: Annotation | null;
  /**
   * 是否为该任务启用 LLM 标注助手(由 Owner 在任务发布时控制)。
   *   - true:答题页右下角渲染 AI 助手浮动按钮 + 抽屉;
   *   - false / undefined:不渲染任何助手入口。
   */
  llmAssistEnabled?: boolean;
  /** 当前标注员在本任务内的贡献统计 */
  contribution?: LabelerContribution;
  /** 当前题目的提交、AI 预审、人工审核与返修链路 */
  itemHistory?: LabelerItemHistory[];
}

export interface AssistantHistoryMessage {
  role: 'user' | 'assistant';
  content: string;
}

/** 服务端返回的一条历史消息；createdAt 为 ISO-8601 本地时间 */
export interface AssistantConversationMessage {
  /** tool 行是工具调用的参数或结果摘要，由前端按 callId 合并成卡片 */
  role: 'user' | 'assistant' | 'tool';
  content: string;
  createdAt?: string | null;
  /** 工具调用 ID；只有 role 为 tool 时有值 */
  callId?: string | null;
  /** 工具名称；只有 role 为 tool 时有值 */
  toolName?: string | null;
  /** 工具是否执行失败 */
  isError?: boolean | null;
}

/** 一次工具调用的前端视图：同一 callId 的 running / 终态事件合并成一张卡片 */
export interface AssistantToolActivity {
  callId: string;
  name: string;
  status: 'running' | 'success' | 'error';
  /** 参数 JSON 预览，超长由后端截断 */
  arguments?: string;
  /** 结果预览，超长由后端截断 */
  resultPreview?: string;
  errorCode?: string;
  elapsedMs?: number;
}

/** 主动提问中的一个候选项 */
export interface AssistantQuestionOption {
  label: string;
  description?: string;
}

/** 主动提问中的一个问题 */
export interface AssistantQuestionItem {
  id: string;
  header?: string;
  question: string;
  multiSelect: boolean;
  options: AssistantQuestionOption[];
  allowFreeText: boolean;
}

/** AI 主动提问事件：requestId 用于回传答案，callId 用于关联工具卡片 */
export interface AssistantQuestionEvent {
  callId: string;
  requestId: string;
  questions: AssistantQuestionItem[];
}

/** 单个问题的回答 */
export interface AssistantAnswerItem {
  questionId: string;
  selected: string[];
  freeText?: string;
}

/** 回传主动提问答案的请求体 */
export interface AssistantAnswerRequest {
  sessionKey: string;
  requestId: string;
  answers: AssistantAnswerItem[];
  skipped?: boolean;
}

/** 标注助手会话：按标注员隔离、跨作业共享 */
export interface AssistantConversation {
  /** 会话键；切换作业后继续使用同一个值就能接上历史 */
  sessionKey: string;
  title?: string | null;
  status?: string | null;
  lastMessagePreview?: string | null;
  updatedAt?: string | null;
  messages: AssistantConversationMessage[];
}

/** 历史会话列表项：只够渲染一条列表行，点开时再单独拉消息 */
export interface AssistantConversationSummary {
  sessionKey: string;
  title?: string | null;
  lastMessagePreview?: string | null;
  status?: string | null;
  /** 已完成的问答轮数 */
  turnCount: number;
  updatedAt?: string | null;
}

export interface AssistantAskRequest {
  question: string;
  history?: AssistantHistoryMessage[];
  /** 目标会话键；省略时后端使用该标注员的当前会话 */
  sessionKey?: string;
}

/** 一次工具调用的实时状态事件 */
export interface AssistantToolEvent {
  callId: string;
  name: string;
  status: AssistantToolActivity['status'];
  arguments?: string;
  resultPreview?: string;
  errorCode?: string;
  elapsedMs?: number;
}

/** 本轮显式加载的标注规范 */
export interface AssistantSkillEvent {
  name: string;
  description?: string;
}

/** 补充指令的三种状态：已排队 / 已领取 / 本轮未执行 */
export type AssistantInboxState = 'queued' | 'claimed' | 'unclaimed';

/** 运行中补充指令的状态事件；正文只给预览，完整内容在会话历史里 */
export interface AssistantInboxEvent {
  state: AssistantInboxState;
  messageId: string;
  /** 已排队/已领取时的正文预览；未执行时可能缺省 */
  text?: string;
}

/** 运行中补充指令请求；会话键由 backend 校验归属 */
export interface AssistantSteerRequest {
  sessionKey: string;
  message: string;
}

/** 单条字段建议：value 的形态由字段类型决定（字符串 / 字符串数组 / JSON） */
export interface AssistantPatchItem {
  /** 目标字段的 fieldName，与 answer 的键一致 */
  fieldPath: string;
  label?: string | null;
  value: unknown;
  reason: string;
  /** 0-1 之间的把握程度，可能缺省 */
  confidence?: number | null;
  evidence?: {
    status: 'quoted' | 'insufficient';
    sourcePointer?: string;
    quote?: string;
    note?: string;
    sourceMatched?: boolean;
  };
  ruleBasis?: {
    kind: 'field' | 'skill';
    quote: string;
    skillName?: string;
    path?: string;
    version?: string;
    sourceMatched?: boolean;
  } | null;
}

/** 一组待确认的字段建议；应用前必须先由后端写审计 */
export interface AssistantPatchEvent {
  /** 由前端发送提问时捕获，不接受模型生成的版本。历史卡片不会恢复可写凭证。 */
  draftBaseline?: import('../pages/labeler/assistantDraftGuard').AssistantDraftSnapshot;
  proposalId: string;
  callId: string;
  summary: string;
  items: AssistantPatchItem[];
}

/** 字段建议的决策请求体；apply 前会先落审计再返回 */
export interface AssistantPatchDecisionRequest {
  assignmentId: string;
  sessionKey: string;
  proposalId: string;
  callId?: string;
  decision: 'apply' | 'reject' | 'undo' | 'conflict';
  fieldPaths: string[];
}

/** 规范来源：团队规范只读，个人规范由标注员自建 */
export type AssistantSkillSource = 'builtin' | 'mine';

/** 规范库目录项：面板展示名称与说明，正文由 agent 按需加载 */
export interface AssistantSkillSummary {
  name: string;
  description?: string | null;
  /** 适用场景，悬停时与 description 一起展示 */
  whenToUse?: string | null;
  /** 团队规范或当前标注员的个人规范 */
  source?: AssistantSkillSource | null;
}

/** 规范详情：点开规范库条目时加载的全文，只用于界面预览 */
export interface AssistantSkillDetail extends AssistantSkillSummary {
  version: string;
  content: string;
  source: AssistantSkillSource;
}

/** 保存个人规范的请求体；assignmentId 与 sessionKey 只用于归属校验和审计 */
export interface AssistantSkillSaveRequest {
  baseVersion: string;
  assignmentId: string;
  sessionKey: string;
  name: string;
  description: string;
  whenToUse?: string;
  content: string;
}

/**
 * 助手提交的规范草稿。
 *
 * 工具只产出草稿，保存必须由标注员在卡片上确认；existing 为真表示
 * 已有同名个人规范，确认后会覆盖。
 */
export interface AssistantSkillProposalEvent {
  baseVersion?: string;
  beforeDescription?: string;
  beforeWhenToUse?: string;
  beforeContent?: string;
  proposalId: string;
  callId?: string;
  name: string;
  description: string;
  whenToUse?: string | null;
  content: string;
  existing?: boolean;
}

/**
 * 一段已报告 token 用量的汇总。
 *
 * 缺失的可选字段表示网关没有上报，不等于 0；前端不要把 undefined 当成无消耗。
 */
export interface AssistantUsageTotals {
  /** 发生的模型调用次数（含重试、摘要调用） */
  calls: number;
  /** 真正带回用量的调用次数 */
  reportedCalls: number;
  /** 未缓存的输入 token */
  inputTokens: number;
  outputTokens: number;
  totalTokens: number;
  cacheReadTokens?: number;
  cacheWriteTokens?: number;
  reasoningTokens?: number;
}

/** 本轮 token 用量事件；turnTotals 已合并摘要与子 Agent 消耗 */
export interface AssistantUsageEvent {
  /** 本轮编号；没有结束过任何一轮时缺省 */
  turn?: number;
  turnTotals: AssistantUsageTotals;
  /** 会话累计用量（整个会话的全部轮次） */
  sessionTotals: AssistantUsageTotals;
  /** 本轮没有带回用量的步骤数，用于提示「无法完整统计」 */
  untrackedSteps?: number;
}

/** 任务市场分页查询参数 */
export interface MarketTasksQuery {
  keyword?: string;
  taskType?: string;
  /** 分发策略过滤 */
  strategy?: AssignStrategy | '';
  /** 媒体类型过滤 */
  mediaType?: TaskMediaType | '';
  /** 是否启用 AI 预审过滤 */
  aiReview?: '' | 'enabled' | 'disabled';
  /** 排序字段:contribution 贡献分 | deadline 截止时间 | quota 剩余配额 | publishedAt 发布时间 */
  sortBy?: 'contribution' | 'deadline' | 'quota' | 'publishedAt';
  page?: number;
  pageSize?: number;
}

/** 通用分页结果 */
export interface PageResult<T> {
  items: T[];
  page: number;
  pageSize: number;
  total: number;
}


/**
 * 答题页「报告问题」类型,对齐计划书 4.3 / 4.5 流程闭环:
 *   - Labeler 在答题时如果遇到题目数据错误、模板字段冲突、原题缺失等异常,
 *     可以提交一条问题报告;后端记入 audit_logs 并通知 Owner 处理。
 *   - category 与 Owner 端审核的 reason 标签语义对齐,便于后续聚合统计。
 */
export type ReportIssueCategory =
  | 'data_error' // 数据错误(原题字段缺失 / 内容乱码)
  | 'schema_mismatch' // 模板与题目不匹配 / 字段无法回答
  | 'media_broken' // 多模态资源加载失败
  | 'duplicate' // 题目重复
  | 'sensitive' // 敏感 / 不当内容
  | 'other'; // 其它,需在 description 描述

export interface ReportIssueRequest {
  /** 选中的问题分类 */
  category: ReportIssueCategory;
  /** 用户描述的问题详情 */
  description: string;
}

export interface ReportIssueResponse {
  /** 后端生成的问题反馈 ID,用于 Owner 看板追踪 */
  issueId: string;
  assignmentId: string;
  taskId: string;
  itemId: string;
  category: ReportIssueCategory;
  description: string;
  status: 'open' | string;
  createdAt: string;
}

/** Agent 发起的一次性上下文校验；只向后端回传当前表单草稿。 */
export interface AssistantContextRequest {
  requestId: string;
  sessionKey: string;
  assignmentId: string;
  itemId: string;
  taskId: string;
}
export interface AssistantSubagentNotice {
  taskId: string;
  activation: number;
  profile: string;
  status: string;
  result: string;
}
