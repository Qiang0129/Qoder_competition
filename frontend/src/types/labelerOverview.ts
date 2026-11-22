export interface LabelerOverview {
  heroStats: {
    weeklySubmitted: number;
    reviewPassRate: number;
    /** 本月已验收标注的累计贡献分 */
    monthlyContributionEstimate: number;
    monthlyContributionDetails: LabelerOverviewContributionDetail[];
  };
  kpis: {
    activeTasks: number;
    submittedToday: number;
    returnedItems: number;
    avgDurationSec: number;
    /** 今日已验收标注的累计贡献分 */
    todayContribution: number;
  };
  todayProgress: {
    target: number;
    submitted: number;
    aiPassed: number;
    humanConfirmed: number;
    percent: number;
    avgDurationSec: number;
    estimatedFinishTime: string;
  };
  reviewDistribution: {
    aiPass: number;
    aiNeedHuman: number;
    aiReject: number;
    humanPass: number;
    humanReturned: number;
  };
  recentBatches: LabelerOverviewRecentBatch[];
  supportedItemTypes: LabelerOverviewSupportedItemType[];
  pendingTypeDistribution: LabelerOverviewPendingTypeDistribution[];
}

export interface LabelerOverviewContributionDetail {
  taskId: string;
  assignmentId: string;
  annotationId: string;
  taskTitle: string;
  itemId: string;
  itemIndex: number;
  itemTitle: string;
  acceptedAt: string;
  contributionPerItem: number;
}

export interface LabelerOverviewRecentBatch {
  taskId: string;
  assignmentId?: string;
  title: string;
  description: string;
  taskType: string;
  taskTypeKey: string;
  /** 任务总配额中全平台已领取份数 = totalQuota - remainingQuota(先到先得口径) */
  remainingQuota: number;
  totalQuota: number;
  /** 我在该任务中领取的题目份数(非作废) */
  myTotal?: number;
  /** 我已提交(含审核通过与待审)的份数,<= myTotal */
  myDone?: number;
  deadline: string;
  /** 任务单条贡献分(共建语料激励,非现金) */
  contributionPerItem?: number | null;
  updatedAt: string;
}

export interface LabelerOverviewSupportedItemType {
  key: string;
  label: string;
}

export interface LabelerOverviewPendingTypeDistribution {
  key: string;
  label: string;
  count: number;
}
