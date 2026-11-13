/**
 * AI 审核仪表盘数据类型。
 * 对齐计划书 4.4 / 4.6:AI Agent 作业运行统计 + 决策分布 + 趋势 + 任务维度对比。
 */

/** 决策分布(环状图) */
export interface AiDecisionDistribution {
  decision: 'PASS' | 'NEED_HUMAN_REVIEW' | 'REJECT';
  count: number;
}

/** 每日审核量趋势(折线图) */
export interface AiDailyTrend {
  date: string; // YYYY-MM-DD
  total: number;
  pass: number;
  needHuman: number;
  reject: number;
}

/** 任务维度审核量(柱状图) */
export interface AiTaskVolume {
  taskId: string;
  taskTitle: string;
  total: number;
  pass: number;
  needHuman: number;
  reject: number;
}

/** 仪表盘 KPI 概览 */
export interface AiDashboardKpi {
  /** 总作业数 */
  totalJobs: number;
  /** 成功数 */
  succeededJobs: number;
  /** 失败数 */
  failedJobs: number;
  /** 排队中 */
  pendingJobs: number;
  /** 执行中 */
  runningJobs: number;
  /** 需人工复核 */
  needHumanJobs: number;
  /** AI 通过率 0-1 */
  passRate: number;
  /** 平均处理时长(秒) */
  avgDurationSec: number;
  /** Token 总量 */
  inputTokens: number;
  outputTokens: number;
  totalTokens: number;
  /** 有 Token 的 succeeded job 平均 Token */
  avgTokensPerJob: number;
}

/** 仪表盘完整数据(聚合接口返回) */
export interface AiDashboardData {
  kpi: AiDashboardKpi;
  decisionDistribution: AiDecisionDistribution[];
  dailyTrend: AiDailyTrend[];
  taskVolumes: AiTaskVolume[];
}

/** 裁决矩阵的一格,后端固定补零为 3 个 AI 决策 × 4 个人工裁决 = 12 格 */
export interface AiQualityMatrixCell {
  aiDecision: 'PASS' | 'NEED_HUMAN_REVIEW' | 'REJECT';
  humanDecision: 'approve' | 'revise' | 'return' | 'escalate';
  count: number;
}

/**
 * AI 预审质量概览。
 * 两组计数来自不同时间窗口,数值可能不同,这是预期行为:
 * 评估窗口按人工裁决时间统计已复核样本;出结论窗口按 job 出结论时间统计全部样本(含未复核)。
 */
export interface AiQualityOverview {
  windowDays: number;
  /** 评估窗口:已有人工最终裁决的样本数 */
  reviewedSamples: number;
  /** 误杀率分母:REJECT 且已复核的样本数 */
  rejectSamples: number;
  /** 漏检率分母:PASS 且已复核的样本数 */
  passSamples: number;
  falseRejectCount: number;
  missCount: number;
  strictAgreeCount: number;
  /** 误拒率 = falseRejectCount / REJECT 样本数 */
  falseRejectRate: number;
  /** 漏放率 = missCount / PASS 样本数 */
  missRate: number;
  /** 严格一致率 = (PASS∧approve + REJECT∧return) / reviewedSamples */
  agreementRate: number;
  matrix: AiQualityMatrixCell[];
  /** 出结论窗口:已出结论的样本数(含未复核) */
  decidedSamples: number;
  decidedNeedHumanCount: number;
  needHumanRate: number;
  passTotal: number;
  passReviewed: number;
  passSamplingCoverage: number;
}

/** 按规则或任务分组的质量指标,全部出自评估窗口 */
export interface AiQualityGroup {
  groupKey: string;
  groupName: string;
  /** 仅按规则分组时有值,按任务分组为 null */
  ruleVersion: string | null;
  reviewedSamples: number;
  rejectSamples: number;
  falseRejectCount: number;
  passSamples: number;
  missCount: number;
  needHumanCount: number;
  /** 严格一致数,分组堆叠图直接用计数,不由 rate 反推 */
  strictAgreeCount: number;
  falseRejectRate: number;
  missRate: number;
  agreementRate: number;
}

/** 质量分组维度 */
export type AiQualityGroupBy = 'rule' | 'task';
