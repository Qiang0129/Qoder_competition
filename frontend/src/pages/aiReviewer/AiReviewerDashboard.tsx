import { type ReactNode, useCallback, useEffect, useMemo, useState } from 'react';
import {
  BarChartOutlined,
  CheckCircleFilled,
  ClockCircleOutlined,
  CloseCircleFilled,
  DashboardOutlined,
  ExclamationCircleFilled,
  LineChartOutlined,
  QuestionCircleOutlined,
  ReloadOutlined,
  ThunderboltFilled,
} from '@ant-design/icons';
import {
  App as AntdApp,
  Button,
  Card,
  Col,
  Empty,
  Row,
  Segmented,
  Select,
  Space,
  Spin,
  Tag,
  Tooltip as AntdTooltip,
  Typography,
} from 'antd';
import { useLocation, useNavigate } from 'react-router-dom';
import {
  Bar,
  BarChart,
  CartesianGrid,
  Cell,
  Legend,
  Line,
  LineChart,
  Pie,
  PieChart,
  RadialBar,
  RadialBarChart,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from 'recharts';

import { aiReviewApi } from '../../api/aiReview';
import { aiDashboardApi } from '../../api/aiDashboard';
import { JobsPanel } from '../owner/OwnerAiReview';
import type { AiReviewJob } from '../../types/aiReview';
import type {
  AiDailyTrend,
  AiDashboardKpi,
  AiDecisionDistribution,
  AiQualityGroup,
  AiQualityGroupBy,
  AiQualityOverview,
  AiTaskVolume,
} from '../../types/aiDashboard';
import { AiAssistantIcon } from '../../components/icons';

const { Paragraph, Text, Title } = Typography;

/**
 * AI 审核后台 · 作业概览(数据仪表盘)。
 *
 * 对齐计划书 4.4 / 4.6:
 *   - KPI 概览:总作业 / 成功 / 失败 / 排队 / 执行中 / 需人工
 *   - 决策分布环状图:PASS / NEED_HUMAN / REJECT 占比
 *   - 每日趋势折线图:近 7/30 天每日处理量(按决策分色)
 *   - 任务维度柱状图:各任务审核量对比
 *   - AI 通过率圆环进度图
 *   - 预审质量:误杀率 / 漏检率 / 严格一致率 / AI 弃权率 + 按规则或任务分组的裁决对比
 *   - 最近作业列表
 *
 * 后端接口(拆成 6 个小接口):
 *   GET /ai-review/dashboard/kpi
 *   GET /ai-review/dashboard/decisions
 *   GET /ai-review/dashboard/trend?days=7
 *   GET /ai-review/dashboard/tasks
 *   GET /ai-review/dashboard/quality?days=30
 *   GET /ai-review/dashboard/quality/groups?groupBy=rule&days=30
 *
 * 后端未实现时从现有 GET /ai-review/jobs 本地计算回落。
 * 质量指标依赖人工最终裁决,jobs 列表算不出来,因此质量接口失败时显示空态而不是假数字。
 */

/** 决策颜色:与 Owner 数据看板配色系一致,柔和不刺眼 */
const DECISION_COLORS: Record<string, string> = {
  PASS: '#22c55e',
  NEED_HUMAN_REVIEW: '#a855f7',
  REJECT: '#ef4444',
};

/** 质量比率统一保留 1 位小数,与 ReviewerOverview / OwnerDashboard 的展示精度一致 */
function qualityPct(rate: number): string {
  return `${(rate * 100).toFixed(1)}%`;
}

/**
 * 各卡片含义与统计口径说明:悬浮在标题旁问号上显示,
 * 方便首次使用的用户理解每张卡片在统计什么。
 */
const CARD_HINTS = {
  totalJobs: '统计范围内 AI 预审作业总数，含成功、失败、排队中、执行中的全部作业。',
  succeeded: '预审执行成功并给出最终决策（通过 / 打回 / 建议人工复核）的作业数。',
  failed: '预审执行失败（模型调用、解析失败或重试后仍失败）的作业数。',
  needHuman: 'AI 建议「人工复核」的作业数，这些样本会进入 Reviewer 审核工作台的复核队列。',
  pending: '已创建但尚未开始执行（等待 Agent 领取）的作业数。',
  running: '正在调用模型评分的作业数。',
  falseRejectRate: '误杀率 = AI 建议打回但人工终审通过的样本 ÷ AI 打回且已有人工结论的样本。越低越好，过高说明预审过严。',
  missRate: '漏检率 = AI 建议通过但人工终审打回的样本 ÷ AI 通过且已抽检的样本。越低越好，过高说明劣质答案被漏放。',
  agreementRate: '严格一致率 = 已人工复核样本中 AI 与人工裁决完全一致的比例（弃权样本计入分母）。',
  needHumanRate: 'AI 弃权率 = AI 不敢直接裁决、转人工复核的作业占比，反映 AI 自信程度。',
  totalTokens: '统计范围内全部预审作业消耗的 token 总量（输入 + 输出）。',
  avgTokens: '成功作业的平均 token 消耗，仅统计带回用量的作业。',
  trend: '按天统计预审完成量，按最终决策分色；可切换近 7 / 30 天与折线 / 柱状图。',
  decisions: '全部预审作业按最终决策（通过 / 建议人工 / 打回）的占比环图。',
  passRate: '预审决策为「通过」的作业占已出结论作业的比例，衡量 AI 直接放行答案的程度。',
  efficiency: '平均处理时长为单个预审作业从执行到出结论的平均耗时；已完成审核为成功作业数。',
  taskVolumes: '各标注任务的预审作业量对比，按通过 / 人工复核 / 打回堆叠。',
  qualityGroups: '已有人工终审的样本按「AI 裁决 × 人工裁决」交叉统计，漏检与误杀堆叠展示；可按规则或任务分组，用于定位哪条规则或哪个任务的质量问题最大。',
} as const;

/** 悬浮含义提示:标题旁的小问号,悬浮显示该卡片的统计口径 */
function CardHint({ text }: { text: string }) {
  return (
    <AntdTooltip title={text}>
      <QuestionCircleOutlined className="ai-card-hint" />
    </AntdTooltip>
  );
}

/** 图表卡标题 + 悬浮含义提示 */
function chartTitle(title: string, hint: string): ReactNode {
  return (
    <span>
      {title}
      <CardHint text={hint} />
    </span>
  );
}

type AiOverviewChartKey = 'trend' | 'decisions' | 'passRate' | 'efficiency' | 'tasks' | 'quality';

const AI_OVERVIEW_CHART_OPTIONS: { label: string; value: AiOverviewChartKey }[] = [
  { label: '每日审核量趋势', value: 'trend' },
  { label: '决策分布', value: 'decisions' },
  { label: 'AI 通过率', value: 'passRate' },
  { label: '处理效率', value: 'efficiency' },
  { label: '任务审核量对比', value: 'tasks' },
  { label: 'AI × 人工裁决分组', value: 'quality' },
];

export default function AiReviewerDashboard() {
  const location = useLocation();

  if (location.pathname.endsWith('/jobs')) {
    return (
      <AiReviewerShell title="Job 队列" description="查看 Agent 领取、执行、失败重试和完成状态。">
        <JobsPanel />
      </AiReviewerShell>
    );
  }
  return <AiReviewerOverview />;
}

function AiReviewerShell({
  title,
  description,
  className,
  children,
}: {
  title: string;
  description: string;
  className?: string;
  children: ReactNode;
}) {
  return (
    <Space
      direction="vertical"
      size="large"
      className={`page-stack ai-review-page${className ? ` ${className}` : ''}`}
    >
      <div className="page-title-row">
        <Space direction="vertical" size={4}>
          <Title level={3}>{title}</Title>
          <Paragraph type="secondary" style={{ marginBottom: 0 }}>
            {description}
          </Paragraph>
        </Space>
        <Tag color="processing" icon={<AiAssistantIcon />}>
          AI Reviewer
        </Tag>
      </div>
      {children}
    </Space>
  );
}

/* ============ 作业概览仪表盘 ============ */

function AiReviewerOverview() {
  const { message } = AntdApp.useApp();
  const navigate = useNavigate();
  const [loading, setLoading] = useState(false);
  /** 趋势图单独的加载态:切换近 7/30 天时只让趋势卡片转圈,其它卡片不动 */
  const [trendLoading, setTrendLoading] = useState(false);
  const [usingFallback, setUsingFallback] = useState(false);
  const [trendDays, setTrendDays] = useState<7 | 30>(7);
  /** 每日趋势图表类型:折线图 / 柱状图 */
  const [trendChartType, setTrendChartType] = useState<'line' | 'bar'>('line');
  /** 手机端图表区仅展示当前选中的一张图表 */
  const [mobileChartKey, setMobileChartKey] = useState<AiOverviewChartKey>('trend');

  // 数据
  const [kpi, setKpi] = useState<AiDashboardKpi | null>(null);
  const [decisions, setDecisions] = useState<AiDecisionDistribution[]>([]);
  const [trend, setTrend] = useState<AiDailyTrend[]>([]);
  const [taskVolumes, setTaskVolumes] = useState<AiTaskVolume[]>([]);
  const [jobs, setJobs] = useState<AiReviewJob[]>([]);

  // 预审质量:与运行量 KPI 分开加载,质量接口未就绪时只让质量区块显示空态
  const [quality, setQuality] = useState<AiQualityOverview | null>(null);
  const [qualityGroups, setQualityGroups] = useState<AiQualityGroup[]>([]);
  const [qualityDays, setQualityDays] = useState<7 | 30>(30);
  const [qualityGroupBy, setQualityGroupBy] = useState<AiQualityGroupBy>('rule');
  const [qualityLoading, setQualityLoading] = useState(false);
  /** 切换规则/任务分组时只让分组图表转圈,质量 KPI 卡不动 */
  const [qualityGroupsLoading, setQualityGroupsLoading] = useState(false);

  /** 从仪表盘接口加载,失败时回落到 jobs 列表本地计算 */
  const load = useCallback(async (days: number) => {
    setLoading(true);
    try {
      const [kpiRes, decRes, trendRes, taskRes] = await Promise.all([
        aiDashboardApi.getKpi(),
        aiDashboardApi.getDecisionDistribution(),
        aiDashboardApi.getDailyTrend(days),
        aiDashboardApi.getTaskVolumes(),
      ]);
      setKpi(kpiRes);
      setDecisions(decRes);
      setTrend(trendRes);
      setTaskVolumes(taskRes);
      setUsingFallback(false);
    } catch {
      // 后端仪表盘接口未实现,回落到 jobs 列表本地计算
      try {
        const jobPage = await aiReviewApi.listJobs({ page: 1, pageSize: 200 });
        const items = jobPage.items ?? [];
        setJobs(items);
        setKpi(computeKpiFromJobs(items));
        setDecisions(computeDecisionsFromJobs(items));
        setTrend(computeTrendFromJobs(items, days));
        setTaskVolumes(computeTaskVolumesFromJobs(items));
        setUsingFallback(true);
      } catch (error) {
        message.error(error instanceof Error ? error.message : 'AI 审核数据加载失败');
      }
    } finally {
      setLoading(false);
    }
  }, [message]);

  /**
   * 仅刷新「每日审核量趋势」数据。
   * 切换近 7/30 天时调用,只翻转 trendLoading,不触发整页 loading,
   * 因此其它卡片(KPI、决策分布、通过率、任务对比)不会重新进入加载态。
   */
  const loadTrend = useCallback(async (days: number) => {
    setTrendLoading(true);
    try {
      const trendRes = await aiDashboardApi.getDailyTrend(days);
      setTrend(trendRes);
    } catch {
      // 仪表盘趋势接口未实现,回落到 jobs 列表本地计算
      try {
        const jobPage = await aiReviewApi.listJobs({ page: 1, pageSize: 200 });
        const items = jobPage.items ?? [];
        setTrend(computeTrendFromJobs(items, days));
      } catch (error) {
        message.error(error instanceof Error ? error.message : '趋势数据加载失败');
      }
    } finally {
      setTrendLoading(false);
    }
  }, [message]);

  /**
   * 加载预审质量概览与分组数据。
   * 质量指标必须有人工最终裁决才算得出来,jobs 列表回落算不出,
   * 因此失败时清空数据让卡片显示空态,绝不填假数字。
   */
  const loadQuality = useCallback(async (days: number, groupBy: AiQualityGroupBy) => {
    setQualityLoading(true);
    try {
      const [overview, groups] = await Promise.all([
        aiDashboardApi.getQuality({ days }),
        aiDashboardApi.getQualityGroups(groupBy, { days }),
      ]);
      setQuality(overview);
      setQualityGroups(groups);
    } catch {
      setQuality(null);
      setQualityGroups([]);
    } finally {
      setQualityLoading(false);
    }
  }, []);

  /** 仅刷新分组数据:切换规则/任务维度时质量 KPI 卡保持不动 */
  const loadQualityGroups = useCallback(async (groupBy: AiQualityGroupBy, days: number) => {
    setQualityGroupsLoading(true);
    try {
      setQualityGroups(await aiDashboardApi.getQualityGroups(groupBy, { days }));
    } catch {
      setQualityGroups([]);
    } finally {
      setQualityGroupsLoading(false);
    }
  }, []);

  // 仅首次挂载时整页加载一次;后续切换近 7/30 天只刷新趋势卡片
  useEffect(() => {
    void load(trendDays);
    void loadQuality(30, 'rule');
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  /** 切换近 7/30 天:只刷新趋势数据,其它卡片保持不动 */
  const handleTrendDaysChange = useCallback((days: 7 | 30) => {
    setTrendDays(days);
    void loadTrend(days);
  }, [loadTrend]);

  /** 切换质量窗口:概览与分组同源同窗口,必须一起刷新 */
  const handleQualityDaysChange = useCallback((days: 7 | 30) => {
    setQualityDays(days);
    void loadQuality(days, qualityGroupBy);
  }, [loadQuality, qualityGroupBy]);

  const handleQualityGroupByChange = useCallback((groupBy: AiQualityGroupBy) => {
    setQualityGroupBy(groupBy);
    void loadQualityGroups(groupBy, qualityDays);
  }, [loadQualityGroups, qualityDays]);

  /** 通过率圆环数据 */
  const passRateData = useMemo(() => {
    const rate = kpi?.passRate ?? 0;
    return [
      { name: '通过率', value: Math.round(rate * 100), fill: '#22c55e' },
      { name: '其他', value: 100 - Math.round(rate * 100), fill: '#f1f5f9' },
    ];
  }, [kpi]);

  /** 分组堆叠图数据:直接用后端计数,不在前端反推口径 */
  const qualityChartData = useMemo(
    () => qualityGroups.map((group) => ({
      name: group.ruleVersion ? `${group.groupName} v${group.ruleVersion}` : group.groupName,
      agree: group.strictAgreeCount,
      miss: group.missCount,
      falseReject: group.falseRejectCount,
    })),
    [qualityGroups],
  );

  const renderTrendChartCard = () => (
    <Card
      title={chartTitle('每日审核量趋势', CARD_HINTS.trend)}
      extra={
        <Space size={8} wrap>
          <Segmented
            size="small"
            value={trendDays}
            onChange={(v) => handleTrendDaysChange(v as 7 | 30)}
            options={[
              { label: '近 7 天', value: 7 },
              { label: '近 30 天', value: 30 },
            ]}
          />
          <Segmented
            size="small"
            value={trendChartType}
            onChange={(v) => setTrendChartType(v as 'line' | 'bar')}
            options={[
              { label: '折线图', value: 'line', icon: <LineChartOutlined /> },
              { label: '柱状图', value: 'bar', icon: <BarChartOutlined /> },
            ]}
          />
        </Space>
      }
      className="ai-overview-chart-card"
    >
      <Spin spinning={trendLoading}>
        <ResponsiveContainer width="100%" height={280}>
          {trendChartType === 'line' ? (
            <LineChart data={trend} margin={{ top: 10, right: 30, left: 0, bottom: 0 }}>
              <CartesianGrid strokeDasharray="3 3" stroke="#f0f2f7" />
              <XAxis dataKey="date" tick={{ fontSize: 11 }} />
              <YAxis tick={{ fontSize: 11 }} />
              <Tooltip />
              <Legend />
              <Line type="monotone" dataKey="pass" name="PASS" stroke="#22c55e" strokeWidth={2} dot={false} />
              <Line type="monotone" dataKey="needHuman" name="人工复核" stroke="#f59e0b" strokeWidth={2} dot={false} />
              <Line type="monotone" dataKey="reject" name="REJECT" stroke="#ef4444" strokeWidth={2} dot={false} />
              <Line type="monotone" dataKey="total" name="总量" stroke="var(--lh-primary)" strokeWidth={2} strokeDasharray="5 5" dot={false} />
            </LineChart>
          ) : (
            <BarChart
              data={trend}
              margin={{ top: 10, right: 12, left: -12, bottom: 0 }}
              barGap={2}
              barCategoryGap="24%"
            >
              <CartesianGrid strokeDasharray="3 3" stroke="#f0f2f7" vertical={false} />
              <XAxis dataKey="date" tick={{ fontSize: 12, fill: '#94a3b8' }} axisLine={{ stroke: '#e2e8f0' }} tickLine={false} />
              <YAxis tick={{ fontSize: 12, fill: '#94a3b8' }} axisLine={false} tickLine={false} />
              <Tooltip
                cursor={{ fill: 'rgba(47, 123, 255, 0.04)' }}
                contentStyle={{ borderRadius: 10, border: '1px solid #eef0f5', fontSize: 12 }}
              />
              <Bar dataKey="pass" name="PASS" fill="#22c55e" radius={[3, 3, 0, 0]} maxBarSize={14} />
              <Bar dataKey="needHuman" name="人工复核" fill="#f59e0b" radius={[3, 3, 0, 0]} maxBarSize={14} />
              <Bar dataKey="reject" name="REJECT" fill="#ef4444" radius={[3, 3, 0, 0]} maxBarSize={14} />
              <Bar dataKey="total" name="总量" fill="#94a3b8" radius={[3, 3, 0, 0]} maxBarSize={14} />
            </BarChart>
          )}
        </ResponsiveContainer>
        {trendChartType === 'bar' && (
          <div className="bar-legend">
            <span><i className="dot" style={{ background: '#22c55e' }} />PASS</span>
            <span><i className="dot" style={{ background: '#f59e0b' }} />人工复核</span>
            <span><i className="dot" style={{ background: '#ef4444' }} />REJECT</span>
            <span><i className="dot" style={{ background: '#94a3b8' }} />总量</span>
          </div>
        )}
      </Spin>
    </Card>
  );

  const renderDecisionChartCard = () => (
    <Card title={chartTitle('决策分布', CARD_HINTS.decisions)} loading={loading} className="ai-overview-chart-card">
      <Row gutter={[8, 8]} align="middle" style={{ paddingTop: 8 }}>
        <Col xs={24} md={13}>
          <div style={{ position: 'relative', width: '100%', height: 200 }}>
            <ResponsiveContainer width="100%" height="100%">
              <PieChart>
                <Pie
                  data={decisions}
                  dataKey="count"
                  nameKey="decision"
                  cx="50%"
                  cy="50%"
                  innerRadius={58}
                  outerRadius={80}
                  paddingAngle={2}
                  stroke="none"
                >
                  {decisions.map((entry) => (
                    <Cell key={entry.decision} fill={DECISION_COLORS[entry.decision] ?? '#94a3b8'} />
                  ))}
                </Pie>
                <Tooltip
                  contentStyle={{ borderRadius: 10, border: '1px solid #eef0f5', fontSize: 12 }}
                  formatter={(value, name) => [value as number, decisionLabel(String(name))]}
                />
              </PieChart>
            </ResponsiveContainer>
            <div className="donut-center-text">
              <div className="donut-center-total">
                {decisions.reduce((s, d) => s + d.count, 0)}
              </div>
              <div className="donut-center-sub">Total</div>
            </div>
          </div>
        </Col>
        <Col xs={24} md={11}>
          <ul className="donut-legend">
            {decisions.map((d) => {
              const total = decisions.reduce((s, x) => s + x.count, 0);
              const ratio = total === 0 ? 0 : (d.count / total) * 100;
              return (
                <li key={d.decision}>
                  <span
                    className="donut-dot"
                    style={{ background: DECISION_COLORS[d.decision] ?? '#94a3b8' }}
                  />
                  <span className="donut-percent">{ratio.toFixed(0)}%</span>
                  <span className="donut-label">{decisionLabel(d.decision)}</span>
                </li>
              );
            })}
          </ul>
        </Col>
      </Row>
    </Card>
  );

  const renderPassRateChartCard = () => (
    <Card title={chartTitle('AI 通过率', CARD_HINTS.passRate)} loading={loading} className="ai-overview-chart-card">
      <div style={{ position: 'relative', width: '100%', height: 200 }}>
        <ResponsiveContainer width="100%" height="100%">
          <RadialBarChart
            cx="50%"
            cy="50%"
            innerRadius="68%"
            outerRadius="92%"
            data={passRateData}
            startAngle={90}
            endAngle={-270}
          >
            <RadialBar dataKey="value" cornerRadius={12} background={{ fill: '#f1f5f9' }} />
          </RadialBarChart>
        </ResponsiveContainer>
        <div className="donut-center-text">
          <div className="ai-overview-pass-rate">
            {Math.round((kpi?.passRate ?? 0) * 100)}%
          </div>
          <div className="donut-center-sub">PASS 占比</div>
        </div>
      </div>
      <div className="ai-overview-pass-foot">
        <span>
          成功 <strong>{kpi?.succeededJobs ?? 0}</strong>
        </span>
        <span style={{ color: '#cbd5e1' }}>·</span>
        <span>
          总数 <strong>{kpi?.totalJobs ?? 0}</strong>
        </span>
      </div>
    </Card>
  );

  const renderEfficiencyChartCard = () => (
    <Card title={chartTitle('处理效率', CARD_HINTS.efficiency)} loading={loading} className="ai-overview-chart-card">
      <div className="ai-overview-eff-grid">
        <div className="ai-overview-eff-cell">
          <ClockCircleOutlined className="ai-overview-eff-icon is-clock" />
          <div className="ai-overview-eff-value">
            {kpi?.avgDurationSec ? `${Math.round(kpi.avgDurationSec)}s` : '-'}
          </div>
          <div className="ai-overview-eff-label">平均处理时长</div>
        </div>
        <div className="ai-overview-eff-cell">
          <CheckCircleFilled className="ai-overview-eff-icon is-success" />
          <div className="ai-overview-eff-value">{kpi?.succeededJobs ?? 0}</div>
          <div className="ai-overview-eff-label">已完成审核</div>
        </div>
      </div>
    </Card>
  );

  const renderTaskVolumeChartCard = () => (
    <Card title={chartTitle('任务审核量对比', CARD_HINTS.taskVolumes)} loading={loading} className="ai-overview-chart-card">
      <ResponsiveContainer width="100%" height={300}>
        <BarChart data={taskVolumes} margin={{ top: 10, right: 30, left: 0, bottom: 0 }} barCategoryGap="32%">
          <CartesianGrid strokeDasharray="3 3" stroke="#f0f2f7" vertical={false} />
          <XAxis
            dataKey="taskTitle"
            tick={{ fontSize: 11, fill: '#94a3b8' }}
            axisLine={{ stroke: '#e2e8f0' }}
            tickLine={false}
          />
          <YAxis tick={{ fontSize: 11, fill: '#94a3b8' }} axisLine={false} tickLine={false} />
          <Tooltip
            cursor={{ fill: 'rgba(47, 123, 255, 0.04)' }}
            contentStyle={{ borderRadius: 10, border: '1px solid #eef0f5', fontSize: 12 }}
          />
          <Legend wrapperStyle={{ fontSize: 12 }} />
          <Bar dataKey="pass" name="通过" stackId="a" fill="#22c55e" maxBarSize={32} />
          <Bar dataKey="needHuman" name="人工复核" stackId="a" fill="#a855f7" maxBarSize={32} />
          <Bar dataKey="reject" name="打回" stackId="a" fill="#ef4444" maxBarSize={32} radius={[4, 4, 0, 0]} />
        </BarChart>
      </ResponsiveContainer>
    </Card>
  );

  const renderQualityChartCard = () => (
    <Card
      title={chartTitle('AI × 人工裁决分组', CARD_HINTS.qualityGroups)}
      loading={qualityLoading}
      className="ai-overview-chart-card"
      extra={
        <Space size={8} wrap>
          {quality && (
            <Tag color="processing">
              已抽检 {quality.passReviewed}/{quality.passTotal}
            </Tag>
          )}
          <Segmented
            size="small"
            value={qualityDays}
            onChange={(v) => handleQualityDaysChange(v as 7 | 30)}
            options={[
              { label: '近 7 天', value: 7 },
              { label: '近 30 天', value: 30 },
            ]}
          />
          <Segmented
            size="small"
            value={qualityGroupBy}
            onChange={(v) => handleQualityGroupByChange(v as AiQualityGroupBy)}
            options={[
              { label: '按规则', value: 'rule' },
              { label: '按任务', value: 'task' },
            ]}
          />
        </Space>
      }
    >
      <Spin spinning={qualityGroupsLoading}>
        {qualityChartData.length === 0 ? (
          <Empty
            image={Empty.PRESENTED_IMAGE_SIMPLE}
            description={quality ? '窗口内暂无已复核样本' : '质量接口未就绪'}
          />
        ) : (
          <ResponsiveContainer width="100%" height={300}>
            <BarChart data={qualityChartData} margin={{ top: 10, right: 30, left: 0, bottom: 0 }} barCategoryGap="32%">
              <CartesianGrid strokeDasharray="3 3" stroke="#f0f2f7" vertical={false} />
              <XAxis
                dataKey="name"
                tick={{ fontSize: 11, fill: '#94a3b8' }}
                axisLine={{ stroke: '#e2e8f0' }}
                tickLine={false}
              />
              <YAxis tick={{ fontSize: 11, fill: '#94a3b8' }} axisLine={false} tickLine={false} allowDecimals={false} />
              <Tooltip
                cursor={{ fill: 'rgba(47, 123, 255, 0.04)' }}
                contentStyle={{ borderRadius: 10, border: '1px solid #eef0f5', fontSize: 12 }}
              />
              <Legend wrapperStyle={{ fontSize: 12 }} />
              <Bar dataKey="agree" name="一致" stackId="a" fill="#22c55e" maxBarSize={32} />
              <Bar dataKey="miss" name="漏检" stackId="a" fill="#f59e0b" maxBarSize={32} />
              <Bar dataKey="falseReject" name="误杀" stackId="a" fill="#ef4444" maxBarSize={32} radius={[4, 4, 0, 0]} />
            </BarChart>
          </ResponsiveContainer>
        )}
      </Spin>
    </Card>
  );

  const renderOverviewChartCard = (chartKey: AiOverviewChartKey) => {
    switch (chartKey) {
      case 'decisions':
        return renderDecisionChartCard();
      case 'passRate':
        return renderPassRateChartCard();
      case 'efficiency':
        return renderEfficiencyChartCard();
      case 'tasks':
        return renderTaskVolumeChartCard();
      case 'quality':
        return renderQualityChartCard();
      case 'trend':
      default:
        return renderTrendChartCard();
    }
  };

  return (
    <AiReviewerShell
      title="AI 审核后台"
      description="AI Agent 作业运行统计、决策分布、趋势分析与任务维度对比。"
      className="ai-reviewer-overview-page"
    >
      {/* 顶部操作 */}
      <Space wrap>
        <Button type="primary" icon={<AiAssistantIcon />} onClick={() => navigate('/ai-reviewer/jobs')}>
          查看 Job 队列
        </Button>
        <Button
          icon={<ReloadOutlined />}
          onClick={() => {
            void load(trendDays);
            void loadQuality(qualityDays, qualityGroupBy);
          }}
        >
          刷新
        </Button>
        {usingFallback && <Tag color="gold">本地计算模式 · 仪表盘接口未就绪</Tag>}
      </Space>

      {/* KPI 行 */}
      <Row gutter={16} className="row-equal ai-reviewer-overview-kpi-row">
        <Col xs={12} md={4}>
          <Card className="owner-stat-card" loading={loading}>
            <div className="owner-stat-label"><DashboardOutlined /> 总作业 <CardHint text={CARD_HINTS.totalJobs} /></div>
            <div className="owner-stat-value owner-stat-primary">{kpi?.totalJobs ?? 0}</div>
          </Card>
        </Col>
        <Col xs={12} md={4}>
          <Card className="owner-stat-card" loading={loading}>
            <div className="owner-stat-label"><CheckCircleFilled style={{ color: '#22c55e' }} /> 成功 <CardHint text={CARD_HINTS.succeeded} /></div>
            <div className="owner-stat-value">{kpi?.succeededJobs ?? 0}</div>
          </Card>
        </Col>
        <Col xs={12} md={4}>
          <Card className="owner-stat-card" loading={loading}>
            <div className="owner-stat-label"><CloseCircleFilled style={{ color: '#ef4444' }} /> 失败 <CardHint text={CARD_HINTS.failed} /></div>
            <div className="owner-stat-value">{kpi?.failedJobs ?? 0}</div>
          </Card>
        </Col>
        <Col xs={12} md={4}>
          <Card className="owner-stat-card" loading={loading}>
            <div className="owner-stat-label"><ExclamationCircleFilled style={{ color: '#f59e0b' }} /> 需人工 <CardHint text={CARD_HINTS.needHuman} /></div>
            <div className="owner-stat-value">{kpi?.needHumanJobs ?? 0}</div>
          </Card>
        </Col>
        <Col xs={12} md={4}>
          <Card className="owner-stat-card" loading={loading}>
            <div className="owner-stat-label"><ClockCircleOutlined /> 排队中 <CardHint text={CARD_HINTS.pending} /></div>
            <div className="owner-stat-value">{kpi?.pendingJobs ?? 0}</div>
          </Card>
        </Col>
        <Col xs={12} md={4}>
          <Card className="owner-stat-card" loading={loading}>
            <div className="owner-stat-label"><ThunderboltFilled style={{ color: 'var(--lh-primary)' }} /> 执行中 <CardHint text={CARD_HINTS.running} /></div>
            <div className="owner-stat-value">{kpi?.runningJobs ?? 0}</div>
          </Card>
        </Col>
      </Row>

      {/* 质量 KPI 行:复用运行量 KPI 行的样式类,移动端自动变 2×2。
          质量接口失败时整行换成空态,不用假数字或 4 张「-」卡冒充有数据。 */}
      {quality ? (
        <Row gutter={16} className="row-equal ai-reviewer-overview-kpi-row ai-reviewer-overview-quality-row">
          <Col xs={12} md={6}>
            <Card className="owner-stat-card" loading={qualityLoading}>
              <div className="owner-stat-label">
                <CloseCircleFilled style={{ color: '#ef4444' }} /> 误杀率
                <CardHint text={CARD_HINTS.falseRejectRate} />
              </div>
              <div className="owner-stat-value">{qualityPct(quality.falseRejectRate)}</div>
              <Text type="secondary" style={{ fontSize: 12 }}>
                AI 打回但人工通过 · 分母 {quality.rejectSamples} 条
              </Text>
            </Card>
          </Col>
          <Col xs={12} md={6}>
            <Card className="owner-stat-card" loading={qualityLoading}>
              <div className="owner-stat-label">
                <ExclamationCircleFilled style={{ color: '#f59e0b' }} /> 漏检率
                <CardHint text={CARD_HINTS.missRate} />
              </div>
              <div className="owner-stat-value">
                {quality.passReviewed === 0 ? '无抽检样本' : qualityPct(quality.missRate)}
              </div>
              <Text type="secondary" style={{ fontSize: 12 }}>
                AI 通过但人工打回 · 分母 {quality.passSamples} 条
              </Text>
            </Card>
          </Col>
          <Col xs={12} md={6}>
            <Card className="owner-stat-card" loading={qualityLoading}>
              <div className="owner-stat-label">
                <CheckCircleFilled style={{ color: '#22c55e' }} /> 严格一致率
                <CardHint text={CARD_HINTS.agreementRate} />
              </div>
              <div className="owner-stat-value owner-stat-primary">{qualityPct(quality.agreementRate)}</div>
              <Text type="secondary" style={{ fontSize: 12 }}>
                已复核 {quality.reviewedSamples} 条 · 含弃权样本做分母
              </Text>
            </Card>
          </Col>
          <Col xs={12} md={6}>
            <Card className="owner-stat-card" loading={qualityLoading}>
              <div className="owner-stat-label">
                <QuestionCircleOutlined style={{ color: '#a855f7' }} /> AI 弃权率
                <CardHint text={CARD_HINTS.needHumanRate} />
              </div>
              <div className="owner-stat-value">{qualityPct(quality.needHumanRate)}</div>
              <Text type="secondary" style={{ fontSize: 12 }}>
                已出结论 {quality.decidedSamples} 条 · 含未复核
              </Text>
            </Card>
          </Col>
        </Row>
      ) : (
        <Card className="ai-overview-chart-card" loading={qualityLoading}>
          <Empty
            image={Empty.PRESENTED_IMAGE_SIMPLE}
            description="质量接口未就绪，无法统计 AI 与人工裁决的一致性"
          />
        </Card>
      )}

      {/* Token KPI 行：只展示用量，不做金额换算。 */}
      <Row gutter={16} className="row-equal ai-reviewer-overview-kpi-row ai-reviewer-overview-token-row">
        <Col xs={12} md={12}>
          <Card className="owner-stat-card" loading={loading}>
            <div className="owner-stat-label"><DashboardOutlined /> 总 Token <CardHint text={CARD_HINTS.totalTokens} /></div>
            <div className="owner-stat-value">{(kpi?.totalTokens ?? 0).toLocaleString()}</div>
            <Text type="secondary" style={{ fontSize: 12 }}>
              输入 {(kpi?.inputTokens ?? 0).toLocaleString()} · 输出 {(kpi?.outputTokens ?? 0).toLocaleString()}
            </Text>
          </Card>
        </Col>
        <Col xs={12} md={12}>
          <Card className="owner-stat-card" loading={loading}>
            <div className="owner-stat-label"><DashboardOutlined /> 平均 Token / 作业 <CardHint text={CARD_HINTS.avgTokens} /></div>
            <div className="owner-stat-value">{Math.round(kpi?.avgTokensPerJob ?? 0).toLocaleString()}</div>
            <Text type="secondary" style={{ fontSize: 12 }}>
              仅统计有 Token 的成功作业
            </Text>
          </Card>
        </Col>
      </Row>

      <div className="ai-reviewer-mobile-chart-panel">
        <div className="ai-reviewer-mobile-chart-switcher">
          <Text strong>统计图表</Text>
          <Select
            value={mobileChartKey}
            onChange={(value) => setMobileChartKey(value as AiOverviewChartKey)}
            options={AI_OVERVIEW_CHART_OPTIONS}
          />
        </div>
        {renderOverviewChartCard(mobileChartKey)}
      </div>

      <div className="ai-reviewer-desktop-chart-stack">
      {/* 图表行 1:每日审核量趋势(支持折线图/柱状图切换) */}
      <Card
        title={chartTitle('每日审核量趋势', CARD_HINTS.trend)}
        extra={
          <Space size={8}>
            <Segmented
              size="small"
              value={trendDays}
              onChange={(v) => handleTrendDaysChange(v as 7 | 30)}
              options={[
                { label: '近 7 天', value: 7 },
                { label: '近 30 天', value: 30 },
              ]}
            />
            <Segmented
              size="small"
              value={trendChartType}
              onChange={(v) => setTrendChartType(v as 'line' | 'bar')}
              options={[
                { label: '折线图', value: 'line', icon: <LineChartOutlined /> },
                { label: '柱状图', value: 'bar', icon: <BarChartOutlined /> },
              ]}
            />
          </Space>
        }
      >
        <Spin spinning={trendLoading}>
          <ResponsiveContainer width="100%" height={280}>
            {trendChartType === 'line' ? (
              <LineChart data={trend} margin={{ top: 10, right: 30, left: 0, bottom: 0 }}>
                <CartesianGrid strokeDasharray="3 3" stroke="#f0f2f7" />
                <XAxis dataKey="date" tick={{ fontSize: 11 }} />
                <YAxis tick={{ fontSize: 11 }} />
                <Tooltip />
                <Legend />
                <Line type="monotone" dataKey="pass" name="PASS" stroke="#22c55e" strokeWidth={2} dot={false} />
                <Line type="monotone" dataKey="needHuman" name="人工复核" stroke="#f59e0b" strokeWidth={2} dot={false} />
                <Line type="monotone" dataKey="reject" name="REJECT" stroke="#ef4444" strokeWidth={2} dot={false} />
                <Line type="monotone" dataKey="total" name="总量" stroke="var(--lh-primary)" strokeWidth={2} strokeDasharray="5 5" dot={false} />
              </LineChart>
            ) : (
              <BarChart
                data={trend}
                margin={{ top: 10, right: 12, left: -12, bottom: 0 }}
                barGap={2}
                barCategoryGap="24%"
              >
                <CartesianGrid strokeDasharray="3 3" stroke="#f0f2f7" vertical={false} />
                <XAxis dataKey="date" tick={{ fontSize: 12, fill: '#94a3b8' }} axisLine={{ stroke: '#e2e8f0' }} tickLine={false} />
                <YAxis tick={{ fontSize: 12, fill: '#94a3b8' }} axisLine={false} tickLine={false} />
                <Tooltip
                  cursor={{ fill: 'rgba(47, 123, 255, 0.04)' }}
                  contentStyle={{ borderRadius: 10, border: '1px solid #eef0f5', fontSize: 12 }}
                />
                <Bar dataKey="pass" name="PASS" fill="#22c55e" radius={[3, 3, 0, 0]} maxBarSize={14} />
                <Bar dataKey="needHuman" name="人工复核" fill="#f59e0b" radius={[3, 3, 0, 0]} maxBarSize={14} />
                <Bar dataKey="reject" name="REJECT" fill="#ef4444" radius={[3, 3, 0, 0]} maxBarSize={14} />
                <Bar dataKey="total" name="总量" fill="#94a3b8" radius={[3, 3, 0, 0]} maxBarSize={14} />
              </BarChart>
            )}
          </ResponsiveContainer>
          {trendChartType === 'bar' && (
            <div className="bar-legend">
              <span><i className="dot" style={{ background: '#22c55e' }} />PASS</span>
              <span><i className="dot" style={{ background: '#f59e0b' }} />人工复核</span>
              <span><i className="dot" style={{ background: '#ef4444' }} />REJECT</span>
              <span><i className="dot" style={{ background: '#94a3b8' }} />总量</span>
            </div>
          )}
        </Spin>
      </Card>

      {/* 图表行 2:决策分布环状图 + AI 通过率圆环 + 处理效率 */}
      <Row gutter={16} className="ai-overview-metric-row">
        {/* 决策分布:左圆环 + 右图例(参考 Owner 看板 ReviewDistributionCard) */}
        <Col xs={24} lg={10}>
          <Card title={chartTitle('决策分布', CARD_HINTS.decisions)} loading={loading} className="ai-overview-chart-card">
            <Row gutter={[8, 8]} align="middle" style={{ paddingTop: 8 }}>
              <Col xs={24} md={13}>
                <div style={{ position: 'relative', width: '100%', height: 200 }}>
                  <ResponsiveContainer width="100%" height="100%">
                    <PieChart>
                      <Pie
                        data={decisions}
                        dataKey="count"
                        nameKey="decision"
                        cx="50%"
                        cy="50%"
                        innerRadius={58}
                        outerRadius={80}
                        paddingAngle={2}
                        stroke="none"
                      >
                        {decisions.map((entry) => (
                          <Cell key={entry.decision} fill={DECISION_COLORS[entry.decision] ?? '#94a3b8'} />
                        ))}
                      </Pie>
                      <Tooltip
                        contentStyle={{ borderRadius: 10, border: '1px solid #eef0f5', fontSize: 12 }}
                        formatter={(value, name) => [value as number, decisionLabel(String(name))]}
                      />
                    </PieChart>
                  </ResponsiveContainer>
                  <div className="donut-center-text">
                    <div className="donut-center-total">
                      {decisions.reduce((s, d) => s + d.count, 0)}
                    </div>
                    <div className="donut-center-sub">Total</div>
                  </div>
                </div>
              </Col>
              <Col xs={24} md={11}>
                <ul className="donut-legend">
                  {decisions.map((d) => {
                    const total = decisions.reduce((s, x) => s + x.count, 0);
                    const ratio = total === 0 ? 0 : (d.count / total) * 100;
                    return (
                      <li key={d.decision}>
                        <span
                          className="donut-dot"
                          style={{ background: DECISION_COLORS[d.decision] ?? '#94a3b8' }}
                        />
                        <span className="donut-percent">{ratio.toFixed(0)}%</span>
                        <span className="donut-label">{decisionLabel(d.decision)}</span>
                      </li>
                    );
                  })}
                </ul>
              </Col>
            </Row>
          </Card>
        </Col>

        {/* AI 通过率:圆环 + 中心大字 + 下方说明 */}
        <Col xs={24} lg={8}>
          <Card title={chartTitle('AI 通过率', CARD_HINTS.passRate)} loading={loading} className="ai-overview-chart-card">
            <div style={{ position: 'relative', width: '100%', height: 200 }}>
              <ResponsiveContainer width="100%" height="100%">
                <RadialBarChart
                  cx="50%"
                  cy="50%"
                  innerRadius="68%"
                  outerRadius="92%"
                  data={passRateData}
                  startAngle={90}
                  endAngle={-270}
                >
                  <RadialBar dataKey="value" cornerRadius={12} background={{ fill: '#f1f5f9' }} />
                </RadialBarChart>
              </ResponsiveContainer>
              <div className="donut-center-text">
                <div className="ai-overview-pass-rate">
                  {Math.round((kpi?.passRate ?? 0) * 100)}%
                </div>
                <div className="donut-center-sub">PASS 占比</div>
              </div>
            </div>
            <div className="ai-overview-pass-foot">
              <span>
                成功 <strong>{kpi?.succeededJobs ?? 0}</strong>
              </span>
              <span style={{ color: '#cbd5e1' }}>·</span>
              <span>
                总数 <strong>{kpi?.totalJobs ?? 0}</strong>
              </span>
            </div>
          </Card>
        </Col>

        {/* 处理效率:左右两个迷你指标卡 */}
        <Col xs={24} lg={6}>
          <Card title={chartTitle('处理效率', CARD_HINTS.efficiency)} loading={loading} className="ai-overview-chart-card">
            <div className="ai-overview-eff-grid">
              <div className="ai-overview-eff-cell">
                <ClockCircleOutlined className="ai-overview-eff-icon is-clock" />
                <div className="ai-overview-eff-value">
                  {kpi?.avgDurationSec ? `${Math.round(kpi.avgDurationSec)}s` : '-'}
                </div>
                <div className="ai-overview-eff-label">平均处理时长</div>
              </div>
              <div className="ai-overview-eff-cell">
                <CheckCircleFilled className="ai-overview-eff-icon is-success" />
                <div className="ai-overview-eff-value">{kpi?.succeededJobs ?? 0}</div>
                <div className="ai-overview-eff-label">已完成审核</div>
              </div>
            </div>
          </Card>
        </Col>
      </Row>

      {/* 图表行 3:任务维度柱状图 */}
      <Card title={chartTitle('任务审核量对比', CARD_HINTS.taskVolumes)} loading={loading} className="ai-overview-chart-card">
        <ResponsiveContainer width="100%" height={300}>
          <BarChart data={taskVolumes} margin={{ top: 10, right: 30, left: 0, bottom: 0 }} barCategoryGap="32%">
            <CartesianGrid strokeDasharray="3 3" stroke="#f0f2f7" vertical={false} />
            <XAxis
              dataKey="taskTitle"
              tick={{ fontSize: 11, fill: '#94a3b8' }}
              axisLine={{ stroke: '#e2e8f0' }}
              tickLine={false}
            />
            <YAxis tick={{ fontSize: 11, fill: '#94a3b8' }} axisLine={false} tickLine={false} />
            <Tooltip
              cursor={{ fill: 'rgba(47, 123, 255, 0.04)' }}
              contentStyle={{ borderRadius: 10, border: '1px solid #eef0f5', fontSize: 12 }}
            />
            <Legend wrapperStyle={{ fontSize: 12 }} />
            <Bar dataKey="pass" name="通过" stackId="a" fill="#22c55e" maxBarSize={32} />
            <Bar dataKey="needHuman" name="人工复核" stackId="a" fill="#a855f7" maxBarSize={32} />
            <Bar dataKey="reject" name="打回" stackId="a" fill="#ef4444" maxBarSize={32} radius={[4, 4, 0, 0]} />
          </BarChart>
        </ResponsiveContainer>
      </Card>

      {/* 图表行 4:AI × 人工裁决分组(质量指标回流) */}
      {renderQualityChartCard()}
      </div>
    </AiReviewerShell>
  );
}

/* ============ 工具函数:从 jobs 列表本地计算仪表盘数据(后端未实现时回落) ============ */

function computeKpiFromJobs(jobs: AiReviewJob[]): AiDashboardKpi {
  const total = jobs.length;
  const succeeded = jobs.filter((j) => j.status === 'success').length;
  const failed = jobs.filter((j) => j.status === 'failed').length;
  const pending = jobs.filter((j) => j.status === 'pending').length;
  const running = jobs.filter((j) => j.status === 'running').length;
  const needHuman = jobs.filter((j) => j.decision === 'NEED_HUMAN_REVIEW').length;
  const passCount = jobs.filter((j) => j.decision === 'PASS').length;
  const passRate = succeeded > 0 ? passCount / succeeded : 0;
  const inputTokens = jobs.reduce((sum, job) => sum + (job.inputTokens ?? 0), 0);
  const outputTokens = jobs.reduce((sum, job) => sum + (job.outputTokens ?? 0), 0);
  const totalTokens = jobs.reduce((sum, job) => sum + (job.totalTokens ?? 0), 0);
  const tokenJobCount = jobs.filter(
    (job) => job.status === 'success' && job.totalTokens != null,
  ).length;
  return {
    totalJobs: total,
    succeededJobs: succeeded,
    failedJobs: failed,
    pendingJobs: pending,
    runningJobs: running,
    needHumanJobs: needHuman,
    passRate,
    avgDurationSec: 0, // 无法从 jobs 列表计算
    inputTokens,
    outputTokens,
    totalTokens,
    avgTokensPerJob: tokenJobCount > 0 ? totalTokens / tokenJobCount : 0,
  };
}

function computeDecisionsFromJobs(jobs: AiReviewJob[]): AiDecisionDistribution[] {
  const pass = jobs.filter((j) => j.decision === 'PASS').length;
  const needHuman = jobs.filter((j) => j.decision === 'NEED_HUMAN_REVIEW').length;
  const reject = jobs.filter((j) => j.decision === 'REJECT').length;
  return [
    { decision: 'PASS', count: pass },
    { decision: 'NEED_HUMAN_REVIEW', count: needHuman },
    { decision: 'REJECT', count: reject },
  ];
}

function computeTrendFromJobs(jobs: AiReviewJob[], days: number): AiDailyTrend[] {
  // 按 createdAt 日期分组(简化:只取日期前 10 位)
  const map = new Map<string, AiDailyTrend>();
  const now = new Date();
  for (let i = days - 1; i >= 0; i--) {
    const d = new Date(now);
    d.setDate(d.getDate() - i);
    const key = d.toISOString().slice(0, 10);
    map.set(key, { date: key, total: 0, pass: 0, needHuman: 0, reject: 0 });
  }
  for (const job of jobs) {
    const dateStr = (job.createdAt ?? '').slice(0, 10);
    const entry = map.get(dateStr);
    if (!entry) continue;
    entry.total += 1;
    if (job.decision === 'PASS') entry.pass += 1;
    else if (job.decision === 'NEED_HUMAN_REVIEW') entry.needHuman += 1;
    else if (job.decision === 'REJECT') entry.reject += 1;
  }
  return Array.from(map.values());
}

function computeTaskVolumesFromJobs(jobs: AiReviewJob[]): AiTaskVolume[] {
  const map = new Map<string, AiTaskVolume>();
  for (const job of jobs) {
    const key = job.taskId;
    let entry = map.get(key);
    if (!entry) {
      entry = { taskId: key, taskTitle: job.taskTitle || key, total: 0, pass: 0, needHuman: 0, reject: 0 };
      map.set(key, entry);
    }
    entry.total += 1;
    if (job.decision === 'PASS') entry.pass += 1;
    else if (job.decision === 'NEED_HUMAN_REVIEW') entry.needHuman += 1;
    else if (job.decision === 'REJECT') entry.reject += 1;
  }
  return Array.from(map.values()).sort((a, b) => b.total - a.total).slice(0, 10);
}

function decisionLabel(decision: string): string {
  if (decision === 'PASS') return '通过';
  if (decision === 'NEED_HUMAN_REVIEW') return '人工复核';
  if (decision === 'REJECT') return '打回';
  return decision;
}
