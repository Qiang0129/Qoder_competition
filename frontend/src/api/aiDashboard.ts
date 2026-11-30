/**
 * AI 审核仪表盘 API。
 * 拆成多个小接口,后端可按需实现,前端并行请求:
 *   - GET /ai-review/dashboard/kpi          KPI 概览
 *   - GET /ai-review/dashboard/decisions    决策分布
 *   - GET /ai-review/dashboard/trend        每日趋势(支持 days 参数)
 *   - GET /ai-review/dashboard/tasks        任务维度审核量
 *   - GET /ai-review/dashboard/quality      预审质量概览(裁决矩阵 + 误拒/漏放/弃权/抽检覆盖率)
 *   - GET /ai-review/dashboard/quality/groups  按规则或任务分组的质量指标
 */

import { apiRequest } from './client';
import { repairUtf8Mojibake } from '../utils/textEncoding';
import type {
  AiDailyTrend,
  AiDashboardKpi,
  AiDecisionDistribution,
  AiQualityGroup,
  AiQualityGroupBy,
  AiQualityOverview,
  AiTaskVolume,
} from '../types/aiDashboard';

/** 质量接口的可选过滤条件,undefined 表示不传该参数 */
export interface AiQualityQuery {
  days?: number;
  taskId?: string;
  ruleId?: string;
}

function buildQualityQuery(params: AiQualityQuery & { groupBy?: AiQualityGroupBy }) {
  const searchParams = new URLSearchParams();
  if (params.groupBy) searchParams.set('groupBy', params.groupBy);
  if (params.days) searchParams.set('days', String(params.days));
  if (params.taskId) searchParams.set('taskId', params.taskId);
  if (params.ruleId) searchParams.set('ruleId', params.ruleId);
  const query = searchParams.toString();
  return query ? `?${query}` : '';
}

export const aiDashboardApi = {
  /** KPI 概览 */
  getKpi(): Promise<AiDashboardKpi> {
    return apiRequest<AiDashboardKpi>('/ai-review/dashboard/kpi');
  },

  /** 决策分布(环状图) */
  getDecisionDistribution(): Promise<AiDecisionDistribution[]> {
    return apiRequest<AiDecisionDistribution[]>('/ai-review/dashboard/decisions');
  },

  /** 每日审核量趋势(折线图) */
  getDailyTrend(days = 7): Promise<AiDailyTrend[]> {
    return apiRequest<AiDailyTrend[]>(`/ai-review/dashboard/trend?days=${days}`);
  },

  /** 任务维度审核量(柱状图) */
  getTaskVolumes(): Promise<AiTaskVolume[]> {
    return apiRequest<AiTaskVolume[]>('/ai-review/dashboard/tasks');
  },

  /** 预审质量概览 */
  getQuality(params: AiQualityQuery = {}): Promise<AiQualityOverview> {
    return apiRequest<AiQualityOverview>(`/ai-review/dashboard/quality${buildQualityQuery(params)}`);
  },

  /** 按规则或任务分组的质量指标 */
  async getQualityGroups(groupBy: AiQualityGroupBy, params: AiQualityQuery = {}): Promise<AiQualityGroup[]> {
    const groups = await apiRequest<AiQualityGroup[]>(
      `/ai-review/dashboard/quality/groups${buildQualityQuery({ ...params, groupBy })}`,
    );
    return (groups ?? []).map((group) => {
      if (!group.groupName) return group;
      const repaired = repairUtf8Mojibake(group.groupName);
      return repaired === group.groupName ? group : { ...group, groupName: repaired };
    });
  },
};
