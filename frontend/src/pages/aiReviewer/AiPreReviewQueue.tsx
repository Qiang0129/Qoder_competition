import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  CheckCircleFilled,
  CloseCircleFilled,
  ExclamationCircleFilled,
  ReloadOutlined,
  SearchOutlined,
  ThunderboltFilled,
} from '@ant-design/icons';
import {
  App as AntdApp,
  Alert,
  Badge,
  Button,
  Card,
  Col,
  Collapse,
  Drawer,
  Empty,
  Input,
  Progress,
  Row,
  Segmented,
  Space,
  Spin,
  Switch,
  Tag,
  Timeline,
  Typography,
} from 'antd';

import { aiReviewApi } from '../../api/aiReview';
import { getApiErrorMessage } from '../../api/client';
import type {
  AiDecision,
  AiReviewExecutionAttempt,
  AiReviewExecutionRouting,
  AiReviewExecutionSafeModel,
  AiReviewFewShotExample,
  AiReviewFewShotHumanDecision,
  AiReviewJob,
  AiReviewJobStatus,
  AiReviewJobTimelineItem,
  AiReviewResult,
  AiReviewRetrievalContext,
  AiReviewVerification,
} from '../../types/aiReview';

/**
 * AI 自动预审队列:三栏工作台。
 *
 * 对齐《项目实施计划书》4.4:
 *   - 左栏:待审 Job 列表(按状态分组 Tab + 搜索 + 统计)
 *   - 中栏:选中 Job 的 AI 审核依据(evidence)+ AI 维度评分可视化
 *   - 右栏:AI 评语 + Prompt 模板 + 处理日志/审计时间线
 *
 * 数据来源:
 *   - GET /ai-review/jobs (列表)
 *   - GET /ai-review/results/{annotationId} (单条 AI 预审结果)
 *   - GET /ai-review/jobs/{jobId}/timeline (同一 assignment 多轮 AI 预审日志)
 */

const { Text, Title, Paragraph } = Typography;

type StatusFilter = AiReviewJobStatus | 'all';
type EvidenceKind = 'relevance' | 'accuracy' | 'format' | 'safety' | 'evidence';

const statusMeta: Record<AiReviewJobStatus, { label: string; color: string }> = {
  pending: { label: '待审核', color: 'default' },
  running: { label: '执行中', color: 'processing' },
  success: { label: '已通过', color: 'success' },
  failed: { label: '失败', color: 'error' },
};

const decisionMeta: Record<AiDecision, { label: string; color: string }> = {
  PASS: { label: '建议通过', color: '#16a34a' },
  NEED_HUMAN_REVIEW: { label: '转人工', color: '#f59e0b' },
  REJECT: { label: '建议打回', color: '#dc2626' },
};

const fieldIssueSeverityMeta: Record<'high' | 'medium' | 'low', { color: string; label: string }> = {
  high: { color: 'error', label: '高' },
  medium: { color: 'warning', label: '中' },
  low: { color: 'default', label: '低' },
};

/** 核验状态展示元信息;confirmed 仅表示证据支持,confidence < 0.8 时系统守卫仍转人工,此处相应降级展示 */
const verificationStatusMeta: Record<AiReviewVerification['status'], { label: string; color: string }> = {
  not_required: { label: '无需核验', color: 'default' },
  confirmed: { label: '证据支持', color: 'success' },
  disputed: { label: '核验不符', color: 'error' },
  unavailable: { label: '核验未完成', color: 'warning' },
};

const evidenceKindMeta: Record<EvidenceKind, { label: string; color: string }> = {
  relevance: { label: '相关性', color: 'blue' },
  accuracy: { label: '准确性', color: 'red' },
  format: { label: '格式合规', color: 'orange' },
  safety: { label: '安全', color: 'green' },
  evidence: { label: '依据', color: 'default' },
};

/** few-shot 参考样本的人工裁决中文映射 */
const fewShotHumanDecisionMeta: Record<AiReviewFewShotHumanDecision, { label: string; color: string }> = {
  approve: { label: '通过', color: 'success' },
  return: { label: '打回', color: 'error' },
  revise: { label: '修订', color: 'warning' },
};

/** v3 路由命中原因中文映射;未知值回退原样展示,避免后端新增枚举时前端崩展示 */
const routingReasonMeta: Partial<Record<AiReviewExecutionRouting['reason'], { label: string; color: string }>> = {
  primary_succeeded: { label: '主模型初审成功', color: 'success' },
  fallback_after_failure: { label: '主模型失败后切换备用', color: 'warning' },
};

const routingRouteMeta: Partial<Record<'primary' | 'fallback', { label: string; color: string }>> = {
  primary: { label: '主模型', color: 'blue' },
  fallback: { label: '备用模型', color: 'orange' },
};
const defaultPromptSnapshot =
  '你是电商商品标题审核员，请基于以下维度为提交内容打分（0-100）：\n'
  + '[相关性] 标注结果与原始数据是否对齐\n'
  + '[准确性] 关键词与商品实际是否一致\n'
  + '[格式合规] 是否满足模板字段格式要求\n'
  + '[安全性] 是否包含敏感信息\n\n'
  + '请通过 function_call 返回 JSON:\n'
  + '{"scores": {...}, "verdict": "pass"|"reject"|"manual", "reason": "..."}';

const MOBILE_PRE_REVIEW_QUEUE_PAGE_SIZE = 5;
const JOB_POLL_INTERVAL_MS = 5000;

/** 只比较会触发详情重新加载的字段，避免每次轮询都闪一次 loading。 */
function jobVersionKey(job: AiReviewJob) {
  return [
    job.status,
    job.decision ?? '',
    job.finishedAt ?? '',
    job.errorSummary ?? '',
    job.retryCount ?? 0,
  ].join('|');
}

export default function AiPreReviewQueue() {
  const { message } = AntdApp.useApp();
  const [jobs, setJobs] = useState<AiReviewJob[]>([]);
  const [loading, setLoading] = useState(true);
  const [listError, setListError] = useState<string | null>(null);
  const [autoRefresh, setAutoRefresh] = useState(true);
  const [statusFilter, setStatusFilter] = useState<StatusFilter>('all');
  const [keyword, setKeyword] = useState('');
  const [selectedJob, setSelectedJob] = useState<AiReviewJob | null>(null);
  const [mobileVisibleJobCount, setMobileVisibleJobCount] = useState(
    MOBILE_PRE_REVIEW_QUEUE_PAGE_SIZE,
  );
  const [mobileDetailOpen, setMobileDetailOpen] = useState(false);
  const [isMobileQueue, setIsMobileQueue] = useState(
    () => typeof window !== 'undefined' && window.matchMedia('(max-width: 768px)').matches,
  );
  const [result, setResult] = useState<AiReviewResult | null>(null);
  const [resultLoading, setResultLoading] = useState(false);
  const [timelineItems, setTimelineItems] = useState<AiReviewJobTimelineItem[]>([]);
  const [timelineLoading, setTimelineLoading] = useState(false);
  const [timelineError, setTimelineError] = useState<string | null>(null);

  // 左栏高度动态跟随右栏:用 ResizeObserver 监听右栏高度变化,实时设置左栏 height
  const leftPanelRef = useRef<HTMLDivElement>(null);
  const rightPanelRef = useRef<HTMLDivElement>(null);
  const pollTimerRef = useRef<number | null>(null);
  const pollInFlightRef = useRef(false);
  /** 筛选切换或手动刷新时丢弃旧请求，避免旧列表覆盖新筛选结果。 */
  const loadSeqRef = useRef(0);

  const hasActiveJobs = useMemo(
    () => jobs.some((job) => job.status === 'pending' || job.status === 'running'),
    [jobs],
  );

  useEffect(() => {
    if (typeof window === 'undefined') return;
    const mql = window.matchMedia('(max-width: 768px)');
    const syncMobileQueue = () => {
      setIsMobileQueue(mql.matches);
    };
    syncMobileQueue();
    mql.addEventListener('change', syncMobileQueue);
    return () => {
      mql.removeEventListener('change', syncMobileQueue);
    };
  }, []);

  useEffect(() => {
    if (!isMobileQueue) {
      setMobileDetailOpen(false);
    }
  }, [isMobileQueue]);

  useEffect(() => {
    const leftEl = leftPanelRef.current;
    if (!leftEl) return;
    if (isMobileQueue) {
      leftEl.style.height = '';
      return;
    }
    const rightEl = rightPanelRef.current;
    if (!rightEl) return;
    const observer = new ResizeObserver(() => {
      const h = rightEl.offsetHeight;
      if (h > 0) {
        leftEl.style.height = `${h}px`;
      }
    });
    observer.observe(rightEl);
    // 初始同步一次
    const h = rightEl.offsetHeight;
    if (h > 0) leftEl.style.height = `${h}px`;
    return () => observer.disconnect();
  });

  /** 加载 Job 列表；silent 用于自动刷新，不显示整页 loading、不弹错误。 */
  const loadJobs = useCallback(
    async (options?: { silent?: boolean }) => {
      const silent = options?.silent ?? false;
      if (!silent) setLoading(true);
      const seq = ++loadSeqRef.current;
      try {
        const res = await aiReviewApi.listJobs({
          status: statusFilter === 'all' ? undefined : statusFilter,
          page: 1,
          pageSize: 200,
        });
        if (seq !== loadSeqRef.current) return;
        const next = res.items ?? [];
        setJobs(next);
        setListError(null);
        setSelectedJob((prev) => {
          if (!prev) return prev;
          const updated = next.find((job) => job.jobId === prev.jobId);
          if (!updated) return null;
          return jobVersionKey(updated) === jobVersionKey(prev) ? prev : updated;
        });
      } catch (error) {
        if (seq !== loadSeqRef.current) return;
        if (silent) return;
        const errorMessage = getApiErrorMessage(error, 'AI 预审队列加载失败');
        setListError(errorMessage);
        message.error(errorMessage);
        setJobs([]);
      } finally {
        if (!silent && seq === loadSeqRef.current) setLoading(false);
      }
    },
    [statusFilter, message],
  );

  useEffect(() => {
    void loadJobs();
  }, [loadJobs]);

  // 有活跃 job 且开关开启时，每 5 秒静默刷新一次；请求结束后再排下一次，避免叠加。
  useEffect(() => {
    if (!autoRefresh || !hasActiveJobs) return;
    let cancelled = false;
    const schedule = () => {
      pollTimerRef.current = window.setTimeout(async () => {
        if (cancelled) return;
        if (document.hidden || pollInFlightRef.current) {
          schedule();
          return;
        }
        pollInFlightRef.current = true;
        try {
          await loadJobs({ silent: true });
        } finally {
          pollInFlightRef.current = false;
        }
        if (!cancelled) schedule();
      }, JOB_POLL_INTERVAL_MS);
    };
    schedule();
    return () => {
      cancelled = true;
      if (pollTimerRef.current !== null) {
        window.clearTimeout(pollTimerRef.current);
        pollTimerRef.current = null;
      }
    };
  }, [autoRefresh, hasActiveJobs, loadJobs]);

  // 从后台标签页返回时立即补一次刷新。
  useEffect(() => {
    const handleVisibilityChange = () => {
      if (
        document.visibilityState === 'visible'
        && autoRefresh
        && hasActiveJobs
        && !pollInFlightRef.current
      ) {
        pollInFlightRef.current = true;
        void loadJobs({ silent: true }).finally(() => {
          pollInFlightRef.current = false;
        });
      }
    };
    document.addEventListener('visibilitychange', handleVisibilityChange);
    return () => document.removeEventListener('visibilitychange', handleVisibilityChange);
  }, [autoRefresh, hasActiveJobs, loadJobs]);

  useEffect(() => {
    if (!selectedJob) setMobileDetailOpen(false);
  }, [selectedJob]);

  /** 选中 Job 后加载 AI 预审结果 */
  useEffect(() => {
    if (!selectedJob) {
      setResult(null);
      setResultLoading(false);
      setTimelineItems([]);
      setTimelineError(null);
      setTimelineLoading(false);
      return;
    }
    let cancelled = false;
    setResultLoading(true);
    setTimelineLoading(true);
    setTimelineError(null);
    (async () => {
      try {
        const [resultRes, timelineRes] = await Promise.allSettled([
          aiReviewApi.getJobResult(selectedJob.annotationId),
          aiReviewApi.getJobTimeline(selectedJob.jobId),
        ]);
        if (cancelled) return;
        if (resultRes.status === 'fulfilled') {
          setResult(resultRes.value);
        } else {
          setResult(null);
        }
        if (timelineRes.status === 'fulfilled') {
          setTimelineItems(timelineRes.value ?? []);
        } else {
          setTimelineItems([]);
          setTimelineError(getApiErrorMessage(timelineRes.reason, '处理日志加载失败'));
        }
      } finally {
        if (!cancelled) {
          setResultLoading(false);
          setTimelineLoading(false);
        }
      }
    })();
    return () => { cancelled = true; };
  }, [selectedJob]);

  /** 本地筛选 */
  const visibleJobs = useMemo(() => {
    const kw = keyword.trim().toLowerCase();
    return jobs.filter((j) => {
      if (statusFilter !== 'all' && j.status !== statusFilter) return false;
      if (kw) {
        const blob = `${j.jobId} ${j.annotationId} ${j.taskTitle ?? ''} ${j.taskId}`.toLowerCase();
        if (!blob.includes(kw)) return false;
      }
      return true;
    });
  }, [jobs, statusFilter, keyword]);

  useEffect(() => {
    setMobileVisibleJobCount(MOBILE_PRE_REVIEW_QUEUE_PAGE_SIZE);
    if (isMobileQueue) {
      setMobileDetailOpen(false);
    }
  }, [statusFilter, keyword, isMobileQueue]);

  const visibleMobileJobs = useMemo(
    () => visibleJobs.slice(0, mobileVisibleJobCount),
    [visibleJobs, mobileVisibleJobCount],
  );
  const shownMobileJobCount = Math.min(mobileVisibleJobCount, visibleJobs.length);
  const hasMoreMobileJobs = shownMobileJobCount < visibleJobs.length;

  const handleSelectJob = useCallback((job: AiReviewJob) => {
    setSelectedJob(job);
    if (isMobileQueue) {
      setMobileDetailOpen(true);
    }
  }, [isMobileQueue]);

  /** KPI 统计 */
  const stats = useMemo(() => {
    const total = jobs.length;
    const succeeded = jobs.filter((j) => j.status === 'success').length;
    const needHuman = jobs.filter((j) => j.decision === 'NEED_HUMAN_REVIEW').length;
    const failed = jobs.filter((j) => j.status === 'failed').length;
    return { total, succeeded, needHuman, failed };
  }, [jobs]);

  return (
    <Space direction="vertical" size="large" className="page-stack ai-pre-review-queue-page">
      {/* 标题 */}
      <div className="page-title-row">
        <Space direction="vertical" size={4}>
          <Title level={3}>AI 自动预审队列</Title>
          <Paragraph type="secondary" style={{ marginBottom: 0 }}>
            异步消费提交数据 → 按评分维度调用 LLM 结构化输出 → 通过 / 打回 / 转人工复核
          </Paragraph>
        </Space>
        <Space size={8}>
          <Tag color="green">服务在线</Tag>
        </Space>
      </div>

      {/* KPI 4 张 */}
      <Row gutter={16} className="row-equal ai-pre-review-kpi-row">
        <Col xs={12} md={6}>
          <Card className="owner-stat-card" loading={loading}>
            <div className="owner-stat-label">作业总数</div>
            <div className="owner-stat-value owner-stat-primary">{stats.total}</div>
            <Tag className="owner-stat-trend">全部状态合计</Tag>
          </Card>
        </Col>
        <Col xs={12} md={6}>
          <Card className="owner-stat-card" loading={loading}>
            <div className="owner-stat-label">成功</div>
            <div className="owner-stat-value">{stats.succeeded}</div>
            <Tag color="success" className="owner-stat-trend">
              PASS / NEED_HUMAN / REJECT 已出
            </Tag>
          </Card>
        </Col>
        <Col xs={12} md={6}>
          <Card className="owner-stat-card" loading={loading}>
            <div className="owner-stat-label">需人工处理</div>
            <div className="owner-stat-value">{stats.needHuman}</div>
            <Tag color="warning" className="owner-stat-trend">
              去人工审核队列
            </Tag>
          </Card>
        </Col>
        <Col xs={12} md={6}>
          <Card className="owner-stat-card" loading={loading}>
            <div className="owner-stat-label">失败</div>
            <div className="owner-stat-value">{stats.failed}</div>
            <Tag color="error" className="owner-stat-trend">
              可重试
            </Tag>
          </Card>
        </Col>
      </Row>

      {/* 筛选条 */}
      <Card className="owner-toolbar ai-pre-review-toolbar">
        <Space size={12} wrap className="ai-pre-review-toolbar-inner">
          <Segmented
            className="ai-pre-review-status-filter"
            value={statusFilter}
            onChange={(v) => {
              setStatusFilter(v as StatusFilter);
              setSelectedJob(null);
              setMobileDetailOpen(false);
            }}
            options={[
              { label: '全部', value: 'all' },
              { label: '排队中', value: 'pending' },
              { label: '执行中', value: 'running' },
              { label: '成功', value: 'success' },
              { label: '失败', value: 'failed' },
            ]}
          />
          <Input
            allowClear
            className="ai-pre-review-search"
            prefix={<SearchOutlined />}
            placeholder="搜索 Job ID / 任务名"
            style={{ width: 240 }}
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
          />
          <Button className="ai-pre-review-refresh" icon={<ReloadOutlined />} onClick={() => void loadJobs()}>
            刷新
          </Button>
          <Space size={6}>
            <Switch
              size="small"
              checked={autoRefresh}
              onChange={setAutoRefresh}
              aria-label="自动刷新"
            />
            <Text type="secondary">自动刷新</Text>
            {autoRefresh && hasActiveJobs && <Tag color="processing">5 秒刷新中</Tag>}
          </Space>
        </Space>
      </Card>

      {listError && (
        <Alert
          type="error"
          showIcon
          message="AI 预审队列加载失败"
          description={listError}
          action={<Button size="small" onClick={() => void loadJobs()}>重试</Button>}
        />
      )}

      {/* 三栏主体 */}
      <div className="ai-queue-layout ai-pre-review-layout">
        {/* 左栏:Job 列表,高度动态跟随右栏 */}
        <div className="ai-queue-left ai-pre-review-list-panel" ref={leftPanelRef}>
          <div className="ai-queue-left-header">
            <Text strong>
              待审核 ({visibleJobs.length})
            </Text>
            <Text type="secondary" style={{ fontSize: 12 }}>
              {stats.total > 0
                ? `${Math.round((stats.succeeded / stats.total) * 100)}% 通过率`
                : '-'}
            </Text>
          </div>
          <div className="ai-queue-left-list">
            <Spin spinning={loading}>
              {visibleJobs.length === 0 ? (
                <Empty description="暂无作业" image={Empty.PRESENTED_IMAGE_SIMPLE} />
              ) : (
                (isMobileQueue ? visibleMobileJobs : visibleJobs).map((job) => (
                  <JobListItem
                    key={job.jobId}
                    job={job}
                    active={selectedJob?.jobId === job.jobId}
                    onClick={() => handleSelectJob(job)}
                  />
                ))
              )}
            </Spin>
            {isMobileQueue && visibleJobs.length > 0 && (
              <div className="ai-pre-review-mobile-list-footer">
                {hasMoreMobileJobs ? (
                  <Button
                    block
                    className="ai-pre-review-mobile-load-more"
                    disabled={loading}
                    onClick={() =>
                      setMobileVisibleJobCount((count) =>
                        Math.min(count + MOBILE_PRE_REVIEW_QUEUE_PAGE_SIZE, visibleJobs.length),
                      )
                    }
                  >
                    加载更多（已显示 {shownMobileJobCount} / {visibleJobs.length}）
                  </Button>
                ) : (
                  <Text type="secondary">已显示全部（共 {visibleJobs.length} 条）</Text>
                )}
              </div>
            )}
          </div>
        </div>

        {/* 中栏 + 右栏:选中 Job 的详情 */}
        {!isMobileQueue && selectedJob ? (
          <JobDetailPanel
            job={selectedJob}
            result={result}
            loading={resultLoading}
            timelineItems={timelineItems}
            timelineLoading={timelineLoading}
            timelineError={timelineError}
            rightRef={rightPanelRef}
          />
        ) : !isMobileQueue ? (
          <div className="ai-queue-empty-detail" ref={rightPanelRef}>
            <Empty description="点击左侧列表选择一条作业查看详情" />
          </div>
        ) : null}
      </div>

      <Drawer
        title={
          selectedJob ? (
            <Space direction="vertical" size={0}>
              <span>{selectedJob.taskTitle || `任务 ${selectedJob.taskId}`}</span>
              <Text type="secondary" style={{ fontSize: 12 }}>
                {selectedJob.itemIndex ? `第 ${selectedJob.itemIndex} 题` : `Annotation ${selectedJob.annotationId}`}
              </Text>
            </Space>
          ) : 'AI 预审详情'
        }
        open={mobileDetailOpen}
        onClose={() => setMobileDetailOpen(false)}
        placement="bottom"
        height="88vh"
        rootClassName="ai-pre-review-detail-drawer"
        className="ai-pre-review-detail-drawer-panel"
      >
        {selectedJob ? (
          <JobDetailPanel
            job={selectedJob}
            result={result}
            loading={resultLoading}
            timelineItems={timelineItems}
            timelineLoading={timelineLoading}
            timelineError={timelineError}
          />
        ) : (
          <Empty description="请选择一条作业" />
        )}
      </Drawer>
    </Space>
  );
}

/* ============ 左栏列表项 ============ */

function JobListItem({
  job,
  active,
  onClick,
}: {
  job: AiReviewJob;
  active: boolean;
  onClick: () => void;
}) {
  const meta = statusMeta[job.status];
  const decision = job.decision ? decisionMeta[job.decision] : null;
  const roundTag = renderRoundTag(job.roundNo);
  // 题目标识:有 itemIndex 时显示「任务名 | 第 N 题」,否则回退到任务名
  const titleText = job.itemIndex
    ? `${job.taskTitle || job.taskId} | 第 ${job.itemIndex} 题`
    : job.taskTitle || `任务 ${job.taskId}`;

  return (
    <div
      className={`ai-queue-item ${active ? 'is-active' : ''}`}
      onClick={onClick}
      role="button"
      tabIndex={0}
      onKeyDown={(e) => { if (e.key === 'Enter') onClick(); }}
    >
      <div className="ai-queue-item-top">
        <Text strong className="ai-queue-item-title" style={{ fontSize: 13 }}>
          {titleText}
        </Text>
        <Tag color={meta.color} className="ai-queue-item-status" style={{ borderRadius: 999, fontSize: 11 }}>
          {meta.label}
        </Tag>
      </div>
      <div className="ai-queue-item-meta">
        {decision && (
          <Badge
            color={decision.color}
            text={<Text style={{ fontSize: 11, color: decision.color }}>{decision.label}</Text>}
          />
        )}
        {roundTag}
      </div>
      <div className="ai-queue-item-bottom">
        <Text type="secondary" className="ai-queue-item-score" style={{ fontSize: 11 }}>
          {job.totalScore != null ? `分数 ${job.totalScore.toFixed(2)}` : ''}
        </Text>
        <Text type="secondary" className="ai-queue-item-time" style={{ fontSize: 11 }}>
          {job.createdAt}
        </Text>
      </div>
      {job.errorSummary && (
        <div className="ai-queue-item-error">
          <Text type="danger" style={{ fontSize: 11 }} ellipsis>
            {job.errorSummary}
          </Text>
        </div>
      )}
    </div>
  );
}

/* ============ 中栏 + 右栏详情面板 ============ */

function JobDetailPanel({
  job,
  result,
  loading,
  timelineItems,
  timelineLoading,
  timelineError,
  rightRef,
}: {
  job: AiReviewJob;
  result: AiReviewResult | null;
  loading: boolean;
  timelineItems: AiReviewJobTimelineItem[];
  timelineLoading: boolean;
  timelineError: string | null;
  rightRef?: React.Ref<HTMLDivElement>;
}) {
  const decision = job.decision ? decisionMeta[job.decision] : null;
  const roundTag = renderRoundTag(job.roundNo, 'detail');
  const promptSnapshot = result?.promptSnapshot?.trim() || defaultPromptSnapshot;

  return (
    <div className="ai-queue-detail" ref={rightRef}>
      <Spin spinning={loading}>
        {/* 顶部:Job 标题 + AI 建议 */}
        <div className="ai-queue-detail-header">
          <div>
            <Title level={5} style={{ marginBottom: 4 }}>
              {job.taskTitle || `任务 ${job.taskId}`}
              {' | '}
              第 {job.itemIndex && job.itemIndex > 0 ? job.itemIndex : job.annotationId} 题
            </Title>
            <Text type="secondary" style={{ fontSize: 12 }}>
              提交于 {job.createdAt} · 规则 {job.ruleName ?? job.ruleId ?? '默认'}
              {job.finishedAt && ` · 完成于 ${job.finishedAt}`}
            </Text>
          </div>
          <Space size={8} wrap>
            {roundTag}
            {decision && (
              <Tag
                color={decision.color}
                icon={
                  job.decision === 'PASS' ? <CheckCircleFilled /> :
                  job.decision === 'REJECT' ? <CloseCircleFilled /> :
                  <ExclamationCircleFilled />
                }
                style={{ fontSize: 14, padding: '4px 12px', borderRadius: 999 }}
              >
                AI 建议: {decision.label} ({job.totalScore?.toFixed(2) ?? '-'})
              </Tag>
            )}
          </Space>
        </div>

        <Row gutter={16} style={{ marginTop: 16 }}>
          {/* 中栏:AI 审核依据 + 维度评分 */}
          <Col xs={24} lg={12}>
            <Card size="small" title="AI 审核依据" bordered={false} className="ai-queue-card">
              <EvidencePanel result={result} />
            </Card>

            {result && (
              <Card
                size="small"
                title={`维度评分 (共 ${Object.keys(result.scores).length} 项)`}
                bordered={false}
                className="ai-queue-card"
                style={{ marginTop: 12 }}
              >
                <Space direction="vertical" size={10} style={{ width: '100%' }}>
                  {Object.entries(result.scores).map(([key, score]) => (
                    <div key={key} className="ai-queue-score-row">
                      <Text style={{ fontSize: 13, minWidth: 80 }}>{key}</Text>
                      <Progress
                        percent={clampScore(score ?? 0)}
                        size="small"
                        strokeColor={scoreColor(score ?? 0)}
                        style={{ flex: 1, margin: '0 12px' }}
                        format={(pct) => <Text strong>{pct}</Text>}
                      />
                    </div>
                  ))}
                  {/* 综合分 */}
                  <div className="ai-queue-score-row" style={{ borderTop: '1px solid #f0f2f7', paddingTop: 8 }}>
                    <Text strong style={{ fontSize: 13, minWidth: 80 }}>综合</Text>
                    <Progress
                      percent={clampScore(result.total_score)}
                      size="small"
                      strokeColor={scoreColor(result.total_score)}
                      style={{ flex: 1, margin: '0 12px' }}
                      format={(pct) => <Text strong>{pct}</Text>}
                    />
                  </div>
                </Space>
              </Card>
            )}
          </Col>

          {/* 右栏:AI 评语 + Prompt + 审计 */}
          <Col xs={24} lg={12}>
            {/* AI 评语 */}
            {result?.comment && (
              <Card size="small" title="AI 评语" bordered={false} className="ai-queue-card">
                {decision && (
                  <div
                    className={`ai-queue-verdict is-${
                      job.decision === 'PASS' ? 'pass' :
                      job.decision === 'REJECT' ? 'reject' :
                      'manual'
                    }`}
                  >
                    <ThunderboltFilled style={{ color: decision.color }} />
                    <Text strong style={{ color: decision.color }}>
                      {decision.label}
                    </Text>
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      阈值: PASS ≥ 80,人工复核 ≥ 70
                    </Text>
                  </div>
                )}
                <Paragraph className="ai-queue-comment" style={{ marginTop: 8, marginBottom: 0, fontSize: 13 }}>
                  {result.comment}
                </Paragraph>
                {result.risk_flags && result.risk_flags.length > 0 && (
                  <Space size={4} wrap style={{ marginTop: 8 }}>
                    {result.risk_flags.map((flag) => (
                      <Tag key={flag} color="warning" style={{ borderRadius: 999 }}>
                        {flag}
                      </Tag>
                    ))}
                  </Space>
                )}
                {(result.field_issues?.length ?? 0) > 0 && (
                  <div className="ai-wb-field-issues">
                    <div className="ai-wb-field-issues-title">字段问题</div>
                    {result.field_issues?.map((issue, index) => (
                      <div
                        key={`${issue.fieldName}-${index}`}
                        className={`ai-wb-field-issue is-${issue.severity}`}
                      >
                        <div className="ai-wb-field-issue-head">
                          <Tag color={fieldIssueSeverityMeta[issue.severity]?.color ?? 'default'}>
                            {fieldIssueSeverityMeta[issue.severity]?.label ?? issue.severity}
                          </Tag>
                          <Tag>{issue.fieldLabel || issue.fieldName}</Tag>
                          <span className="ai-wb-field-issue-message">{issue.message}</span>
                        </div>
                        {issue.suggestion && (
                          <div className="ai-wb-field-issue-sub">建议：{issue.suggestion}</div>
                        )}
                        {issue.evidence && (
                          <div className="ai-wb-field-issue-sub">证据：{issue.evidence}</div>
                        )}
                      </div>
                    ))}
                  </div>
                )}
              </Card>
            )}

            {/* Prompt 模板 */}
            <Card
              size="small"
              title="审核 Prompt 模板"
              bordered={false}
              className="ai-queue-card"
              style={{ marginTop: 12 }}
              extra={
                job.ruleName ? (
                  <Tag color="processing" style={{ borderRadius: 999 }}>
                    规则: {job.ruleName}
                  </Tag>
                ) : null
              }
            >
              <pre className="ai-queue-prompt">
                {promptSnapshot}
              </pre>
            </Card>

            {result && (
              <Card
                size="small"
                title="本次执行快照"
                bordered={false}
                className="ai-queue-card"
                style={{ marginTop: 12 }}
              >
                {result.executionSnapshot ? (
                  <>
                    <Space size={4} wrap style={{ marginBottom: 8 }}>
                      <Tag>快照 v{result.executionSnapshot.schemaVersion}</Tag>
                      <Tag>规则 v{result.executionSnapshot.rule.version ?? '未提供'}</Tag>
                      <Tag>{result.executionSnapshot.model.model}</Tag>
                      <Tag>{result.executionSnapshot.attempts.length === 2 ? '已记录一次修复' : '单次调用'}</Tag>
                    </Space>
                    <Paragraph type="secondary" style={{ fontSize: 12, overflowWrap: 'anywhere' }}>
                      捕获于 {result.executionSnapshot.capturedAt}
                      {' · '}{result.executionSnapshot.scoring.policyVersion}
                      {' · '}推理强度 {result.executionSnapshot.model.reasoningEffort || '供应商默认'}
                    </Paragraph>
                    {/* v3 起记录模型路由;v1/v2/旧数据明确标注未记录 */}
                    {result.executionSnapshot.routing ? (
                      <RoutingPanel
                        routing={result.executionSnapshot.routing}
                        finalModel={result.executionSnapshot.model}
                      />
                    ) : (
                      <Paragraph type="secondary" style={{ fontSize: 12, marginBottom: 8 }}>
                        模型路由：未记录（
                        {result.executionSnapshot.schemaVersion >= 3
                          ? '本次执行未返回路由数据'
                          : 'v1/v2 快照无路由数据'}
                        ）
                      </Paragraph>
                    )}
                    {/* v2 起记录第二阶段独立核验结果;v1/旧数据明确标注未记录 */}
                    {result.executionSnapshot.schemaVersion >= 2 && result.executionSnapshot.verification ? (
                      <VerificationPanel verification={result.executionSnapshot.verification} />
                    ) : (
                      <Paragraph type="secondary" style={{ fontSize: 12, marginBottom: 8 }}>
                        独立核验：未记录（
                        {result.executionSnapshot.schemaVersion >= 2
                          ? '本次执行未返回核验结果'
                          : 'v1 快照无核验数据'}
                        ）
                      </Paragraph>
                    )}
                    {/* 冻结检索上下文:few-shot 参考样本,缺 context 明确标注未记录 */}
                    {result.executionSnapshot.context ? (
                      <FewShotContextPanel context={result.executionSnapshot.context} />
                    ) : (
                      <Paragraph type="secondary" style={{ fontSize: 12, marginBottom: 8 }}>
                        相似样本参考：未记录
                      </Paragraph>
                    )}
                    <Collapse
                      size="small"
                      items={[
                        {
                          key: 'hashes',
                          label: '输入与版本校验哈希',
                          children: Object.entries(result.executionSnapshot.hashes).map(([name, value]) => (
                            <Paragraph key={name} style={{ marginBottom: 8 }}>
                              <Text type="secondary">{name}：</Text>
                              <Text code copyable style={{ overflowWrap: 'anywhere' }}>{value}</Text>
                            </Paragraph>
                          )),
                        },
                        {
                          key: 'prompts',
                          label: '本次实际调用（Prompt / Response / 用量）',
                          children: (
                            <>
                              <Text strong>System</Text>
                              <pre className="ai-queue-prompt">{result.executionSnapshot.prompt.system}</pre>
                              {result.executionSnapshot.attempts.map((attempt, index) => (
                                <AttemptRecord
                                  key={`${index}-${attempt.phase}`}
                                  attempt={attempt}
                                  index={index}
                                />
                              ))}
                            </>
                          ),
                        },
                        {
                          key: 'snapshot',
                          label: '完整执行条件与响应',
                          children: <pre className="ai-queue-prompt">{JSON.stringify(result.executionSnapshot, null, 2)}</pre>,
                        },
                      ]}
                    />
                  </>
                ) : (
                  <Text type="secondary">此历史结果或旧版 Agent 未记录完整执行快照，无法还原当次完整执行条件。</Text>
                )}
              </Card>
            )}

            {/* 处理日志 */}
            <Card
              size="small"
              title="处理日志 / 审计"
              bordered={false}
              className="ai-queue-card"
              style={{ marginTop: 12 }}
            >
              {timelineError && (
                <Alert
                  type="warning"
                  showIcon
                  message="多轮日志加载失败"
                  description={timelineError}
                  style={{ marginBottom: 10 }}
                />
              )}
              <Spin spinning={timelineLoading}>
                <div className="ai-queue-timeline-scroll">
                  <Timeline
                    items={timelineItems.length > 0
                      ? buildTimelineFromRecords(timelineItems)
                      : buildTimeline(job)}
                  />
                </div>
              </Spin>
            </Card>
          </Col>
        </Row>
      </Spin>
    </div>
  );
}

/* ============ 工具函数 ============ */

function EvidencePanel({ result }: { result: AiReviewResult | null }) {
  const evidenceItems = normalizeEvidence(result?.evidence);
  const rawJson = JSON.stringify({ evidence: result?.evidence ?? [] }, null, 2);

  if (!result) {
    return (
      <div className="ai-queue-evidence-empty">
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="AI 结果未生成" />
      </div>
    );
  }

  return (
    <div className="ai-queue-evidence">
      {evidenceItems.length > 0 ? (
        <div className="ai-queue-evidence-list">
          {evidenceItems.map((item, index) => {
            const kind = classifyEvidence(item);
            const meta = evidenceKindMeta[kind];
            return (
              <div key={`${index}-${item}`} className={`ai-queue-evidence-item is-${kind}`}>
                <span className="ai-queue-evidence-index">{index + 1}</span>
                <div className="ai-queue-evidence-main">
                  <div className="ai-queue-evidence-meta">
                    <Tag color={meta.color} className={`ai-queue-evidence-tag is-${kind}`}>
                      {meta.label}
                    </Tag>
                  </div>
                  <div className="ai-queue-evidence-text">{item}</div>
                </div>
              </div>
            );
          })}
        </div>
      ) : (
        <div className="ai-queue-evidence-empty">
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无 AI 审核依据" />
        </div>
      )}

      <Collapse
        ghost
        size="small"
        className="ai-queue-evidence-raw"
        items={[
          {
            key: 'raw-evidence',
            label: '查看原始 evidence JSON',
            children: (
              <pre className="ai-queue-json ai-queue-evidence-json">
                {rawJson}
              </pre>
            ),
          },
        ]}
      />
    </div>
  );
}

/**
 * v3 模型路由展示:路由原因、策略修订、主/备模型与实际命中模型。
 * 全部走 React 文本渲染,长 URL/模型名允许换行;v1/v2 快照由调用方显示「未记录」。
 */
function RoutingPanel({
  routing,
  finalModel,
}: {
  routing: AiReviewExecutionRouting;
  finalModel: AiReviewExecutionSafeModel;
}) {
  const reasonMeta = routingReasonMeta[routing.reason] ?? {
    label: routing.reason,
    color: 'default',
  };
  const routeMeta = routingRouteMeta[routing.selectedRoute] ?? {
    label: routing.selectedRoute,
    color: 'default',
  };

  return (
    <div style={{ marginBottom: 8 }}>
      <Space size={4} wrap style={{ marginBottom: 4 }}>
        <Tag color="geekblue" style={{ borderRadius: 999 }}>模型路由</Tag>
        <Tag color={reasonMeta.color}>{reasonMeta.label}</Tag>
        <Tag>策略 {routing.policyVersion}</Tag>
        <Tag>修订 {routing.revision}</Tag>
        <Tag color={routeMeta.color}>实际命中：{routeMeta.label}</Tag>
      </Space>
      <SafeModelSummary label="主模型" model={routing.primary} />
      <SafeModelSummary
        label="备用模型"
        model={routing.fallback}
        emptyText="未配置备用模型"
      />
      <SafeModelSummary label="实际初审模型" model={finalModel} />
      <Paragraph type="secondary" style={{ fontSize: 12, marginBottom: 0, overflowWrap: 'anywhere' }}>
        失败切换 {routing.fallbackOnFailure ? '开启' : '关闭'} · 风险核验 {routing.verifyWithFallback ? '开启' : '关闭'}
      </Paragraph>
    </div>
  );
}

/** 安全模型摘要:模型名、可选配置 ID、端点与调用参数;长 URL 允许换行。 */
function SafeModelSummary({
  label,
  model,
  emptyText = '未记录',
}: {
  label: string;
  model: AiReviewExecutionSafeModel | null | undefined;
  emptyText?: string;
}) {
  if (!model) {
    return (
      <div style={{ marginBottom: 4 }}>
        <Text type="secondary" style={{ fontSize: 12 }}>{label}：{emptyText}</Text>
      </div>
    );
  }

  return (
    <div style={{ marginBottom: 4, overflowWrap: 'anywhere', wordBreak: 'break-all' }}>
      <Text type="secondary" style={{ fontSize: 12 }}>{label}：</Text>
      <Text strong style={{ fontSize: 12 }}>{model.model}</Text>
      {model.configId ? (
        <Text type="secondary" style={{ fontSize: 12 }}>（配置 {model.configId}）</Text>
      ) : null}
      <div>
        <Text type="secondary" style={{ fontSize: 12 }}>
          {model.endpoint} · {model.wireApi} · 推理强度 {model.reasoningEffort || '供应商默认'} · 超时 {model.timeoutMs}ms
        </Text>
      </div>
    </div>
  );
}

/**
 * 单次调用折叠记录:在原有 Prompt 基础上补齐 route/model、Response 与用量;
 * v1/v2 旧字段缺失时明确显示「未记录」,不渲染 HTML。
 */
function AttemptRecord({ attempt, index }: { attempt: AiReviewExecutionAttempt; index: number }) {
  const routeMeta = attempt.route
    ? routingRouteMeta[attempt.route] ?? { label: attempt.route, color: 'default' }
    : null;
  const rawResponseText = renderUnknownValue(attempt.rawResponse);
  const usage = attempt.usage;

  return (
    <div style={{ marginBottom: 10 }}>
      <Space size={4} wrap style={{ marginBottom: 4 }}>
        <Text strong>第 {index + 1} 次 · {attempt.phase === 'repair' ? '修复' : '初始'}调用</Text>
        {routeMeta ? (
          <Tag color={routeMeta.color} style={{ borderRadius: 999 }}>{routeMeta.label}</Tag>
        ) : (
          <Tag>路由：未记录</Tag>
        )}
        {attempt.success ? (
          <Tag color="success">成功</Tag>
        ) : (
          <>
            <Tag color="error">失败</Tag>
            {attempt.errorCode && <Tag color="error">{attempt.errorCode}</Tag>}
            <Tag color={attempt.retryable === true ? 'warning' : 'default'}>
              可重试：{attempt.retryable === undefined ? '未记录' : attempt.retryable ? '是' : '否'}
            </Tag>
          </>
        )}
      </Space>

      {attempt.model ? (
        <SafeModelSummary label="调用模型" model={attempt.model} />
      ) : (
        <div style={{ marginBottom: 4 }}>
          <Text type="secondary" style={{ fontSize: 12 }}>调用模型：未记录</Text>
        </div>
      )}

      <Text type="secondary" style={{ fontSize: 12 }}>Prompt：</Text>
      <pre className="ai-queue-prompt">{attempt.userPrompt}</pre>

      <Text type="secondary" style={{ fontSize: 12 }}>Response：</Text>
      {rawResponseText ? (
        <pre className="ai-queue-prompt">{rawResponseText}</pre>
      ) : (
        <Text type="secondary" style={{ fontSize: 12 }}>未记录</Text>
      )}

      <Text type="secondary" style={{ fontSize: 12 }}>用量：</Text>
      {usage ? (
        <Text style={{ fontSize: 12 }}>
          输入 {usage.inputTokens ?? '未记录'} / 输出 {usage.outputTokens ?? '未记录'} / 总计 {usage.totalTokens ?? '未记录'}
          {attempt.latencyMs != null ? ` · 耗时 ${attempt.latencyMs}ms` : ' · 耗时未记录'}
        </Text>
      ) : (
        <Text type="secondary" style={{ fontSize: 12 }}>未记录</Text>
      )}
    </div>
  );
}

/**
 * 第二阶段独立核验展示:状态、理由、原文引用与自报置信度。
 * 样式复用既有 ai-queue-evidence-* 类与 antd 组件,不新增样式;
 * confidence 为模型自报,未经校准,最终裁决由系统守卫决定,此处仅作参考展示。
 */
function VerificationPanel({ verification }: { verification: AiReviewVerification }) {
  const meta = verificationStatusMeta[verification.status] ?? verificationStatusMeta.unavailable;
  const confidencePercent =
    typeof verification.confidence === 'number' && Number.isFinite(verification.confidence)
      ? Math.round(verification.confidence * 100)
      : null;
  /** confirmed 仅代表证据支持;confidence < 0.8 时系统守卫仍转人工,展示需与之一致 */
  const lowConfidence =
    verification.status === 'confirmed' &&
    typeof verification.confidence === 'number' &&
    verification.confidence < 0.8;

  return (
    <div style={{ marginBottom: 8 }}>
      <Space size={4} wrap style={{ marginBottom: 4 }}>
        <Tag color={lowConfidence ? 'warning' : meta.color} style={{ borderRadius: 999 }}>独立核验</Tag>
        <Tag color={lowConfidence ? 'warning' : meta.color}>{meta.label}</Tag>
        <Tag>{verification.policyVersion}</Tag>
        {verification.route && (
          <Tag color={routingRouteMeta[verification.route]?.color ?? 'default'}>
            核验路由：{routingRouteMeta[verification.route]?.label ?? verification.route}
          </Tag>
        )}
        {verification.model && <Tag>{verification.model.model}</Tag>}
        {verification.confidence !== null && confidencePercent !== null && (
          <Tag color={lowConfidence ? 'warning' : undefined}>
            自报置信度 {confidencePercent}%（模型自报，未经校准{lowConfidence ? '，低置信度，转人工' : ''}）
          </Tag>
        )}
      </Space>
      {verification.model && <SafeModelSummary label="核验模型" model={verification.model} />}
      {verification.status === 'not_required' ? (
        <Paragraph type="secondary" style={{ fontSize: 12 }}>
          本次初审结论未满足核验触发条件，无需第二阶段核验。
        </Paragraph>
      ) : (
        <>
          {verification.reason && (
            <Paragraph style={{ fontSize: 12, marginBottom: 4, overflowWrap: 'anywhere' }}>
              核验理由：{verification.reason}
            </Paragraph>
          )}
          {verification.evidence.length > 0 && (
            <div className="ai-queue-evidence-list">
              {verification.evidence.map((item, index) => (
                <div key={`${index}-${item}`} className="ai-queue-evidence-item is-evidence">
                  <span className="ai-queue-evidence-index">{index + 1}</span>
                  <div className="ai-queue-evidence-main">
                    <div className="ai-queue-evidence-meta">
                      <Tag color="default" className="ai-queue-evidence-tag is-evidence">核验引用</Tag>
                    </div>
                    <div className="ai-queue-evidence-text">{item}</div>
                  </div>
                </div>
              ))}
            </div>
          )}
        </>
      )}
    </div>
  );
}

/**
 * 冻结检索上下文(few-shot 参考样本)展示。
 * 仅作只读参考,不提供跳转至人工反馈页的链接;所有值走 React 文本/JSON 转义。
 */
function FewShotContextPanel({ context }: { context: AiReviewRetrievalContext }) {
  const examples = context.examples ?? [];

  return (
    <div style={{ marginBottom: 8 }}>
      <Space size={4} wrap style={{ marginBottom: 4 }}>
        <Tag color="purple" style={{ borderRadius: 999 }}>相似样本参考</Tag>
        <Tag>{context.retrievalVersion || '版本未提供'}</Tag>
        <Tag>{examples.length} 例</Tag>
      </Space>
      {examples.length === 0 ? (
        <Paragraph type="secondary" style={{ fontSize: 12, marginBottom: 8 }}>
          未命中参考样本。
        </Paragraph>
      ) : (
        <>
          <Paragraph type="secondary" style={{ fontSize: 12, marginBottom: 8 }}>
            以下为本次执行冻结检索到的历史人工裁决样本，仅供模型参考，不构成审核标准。
          </Paragraph>
          <Collapse
            size="small"
            items={examples.map((example, index) => {
              const meta = fewShotHumanDecisionMeta[example.humanDecision] ?? {
                label: example.humanDecision,
                color: 'default',
              };
              return {
                key: `${example.sampleId}-${example.humanReviewId}-${index}`,
                label: (
                  <Space size={6} wrap>
                    <Text code style={{ fontSize: 12 }}>{example.sampleId}</Text>
                    <Tag color={meta.color} style={{ borderRadius: 999 }}>{meta.label}</Tag>
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      相似度 {formatSimilarity(example.score)}
                    </Text>
                  </Space>
                ),
                children: <FewShotExampleDetail example={example} />,
              };
            })}
          />
        </>
      )}
    </div>
  );
}

function FewShotExampleDetail({ example }: { example: AiReviewFewShotExample }) {
  return (
    <Space direction="vertical" size={8} style={{ width: '100%' }}>
      <Text type="secondary" style={{ fontSize: 12 }}>
        人工审核 {example.humanReviewId} · 题目 {example.itemId}
      </Text>
      <JsonField label="原始参考输入" value={example.referenceInput?.rawPayload} />
      <JsonField label="原始答案" value={example.originalAnswer} />
      <JsonField label="修订答案" value={example.correctedAnswer} emptyText="未提供正确答案" />
      {example.reason ? (
        <div>
          <Text type="secondary" style={{ fontSize: 12 }}>理由：</Text>
          <Paragraph style={{ fontSize: 12, marginBottom: 0, overflowWrap: 'anywhere' }}>
            {example.reason}
          </Paragraph>
        </div>
      ) : null}
      {(example.errorTypes?.length ?? 0) > 0 && (
        <Space size={4} wrap>
          <Text type="secondary" style={{ fontSize: 12 }}>错误分类：</Text>
          {example.errorTypes.map((type) => (
            <Tag key={type} color="red" style={{ borderRadius: 999 }}>{type}</Tag>
          ))}
        </Space>
      )}
      {(example.fieldChanges?.length ?? 0) > 0 && (
        <Space size={4} wrap>
          <Text type="secondary" style={{ fontSize: 12 }}>字段变更：</Text>
          {example.fieldChanges.map((change) => (
            <Tag key={change} style={{ borderRadius: 999 }}>{change}</Tag>
          ))}
        </Space>
      )}
    </Space>
  );
}

function JsonField({ label, value, emptyText = '未提供' }: { label: string; value: unknown; emptyText?: string }) {
  const text = renderUnknownValue(value);
  return (
    <div>
      <Text type="secondary" style={{ fontSize: 12 }}>{label}：</Text>
      {text ? (
        <pre className="ai-queue-prompt" style={{ marginTop: 4 }}>{text}</pre>
      ) : (
        <Text type="secondary" style={{ fontSize: 12 }}>{emptyText}</Text>
      )}
    </div>
  );
}

/** 相似度百分比展示:score 约定 0-1,兼容后端直接返回百分比(>1)的口径 */
function formatSimilarity(score: number): string {
  if (!Number.isFinite(score)) return '-';
  const percent = score >= 0 && score <= 1 ? Math.round(score * 100) : Math.round(score);
  return `${percent}%`;
}

/** 只读字段渲染:字符串原样输出,对象/数组 JSON.stringify(2 空格),长内容交给 pre 换行 */
function renderUnknownValue(value: unknown): string {
  if (value === null || value === undefined) return '';
  if (typeof value === 'string') return value;
  try {
    return JSON.stringify(value, null, 2);
  } catch {
    return String(value);
  }
}

function normalizeEvidence(evidence?: string[]): string[] {
  return (evidence ?? [])
    .map((item) => item.trim())
    .filter(Boolean);
}

function classifyEvidence(text: string): EvidenceKind {
  const normalized = text.toLowerCase();
  if (/(安全|敏感|风险|违规|禁用|safety|risk|unsafe|violation)/i.test(normalized)) {
    return 'safety';
  }
  if (/(格式|字段|模板|结构|schema|format|field|required)/i.test(normalized)) {
    return 'format';
  }
  if (/(准确|正确|错误|不一致|事实|accuracy|correct|wrong|incorrect)/i.test(normalized)) {
    return 'accuracy';
  }
  if (/(相关|匹配|对齐|无关|relevance|relevant|align|match)/i.test(normalized)) {
    return 'relevance';
  }
  return 'evidence';
}

function scoreColor(score: number): string {
  if (score >= 80) return '#16a34a';
  if (score >= 70) return '#f59e0b';
  return '#dc2626';
}

function clampScore(score: number): number {
  return Math.max(0, Math.min(100, Math.round(score)));
}

function renderRoundTag(roundNo?: number, variant: 'list' | 'detail' = 'list') {
  if (!roundNo || roundNo < 1) return null;
  const isReworkRound = roundNo > 1;
  return (
    <Tag
      color={isReworkRound ? 'orange' : 'default'}
      style={{
        borderRadius: 999,
        fontSize: variant === 'detail' ? 13 : 11,
        marginInlineEnd: 0,
        padding: variant === 'detail' ? '3px 10px' : '0 8px',
      }}
    >
      第 {roundNo} 轮
    </Tag>
  );
}

function buildTimeline(job: AiReviewJob) {
  const items: Array<{ color: string; children: React.ReactNode }> = [];

  items.push({
    color: 'blue',
    children: (
      <span style={{ fontSize: 12 }}>
        <Text strong>queue</Text> 进入 BullMQ 队列 ai-prereview · 优先级 5
        <br />
        <Text type="secondary">{job.createdAt}</Text>
      </span>
    ),
  });

  if (job.startedAt) {
    const tokenText = job.totalTokens == null
      ? 'tokens 未记录'
      : `tokens ${job.totalTokens.toLocaleString()}（输入 ${job.inputTokens ?? '-'} / 输出 ${job.outputTokens ?? '-'}）`;
    items.push({
      color: 'blue',
      children: (
        <span style={{ fontSize: 12 }}>
          <Text strong>llm</Text> 调用模型 · {tokenText}
          <br />
          <Text type="secondary">{job.startedAt}</Text>
        </span>
      ),
    });
  }

  if (job.status === 'success' && job.decision) {
    items.push({
      color: job.decision === 'PASS' ? 'green' : job.decision === 'REJECT' ? 'red' : 'orange',
      children: (
        <span style={{ fontSize: 12 }}>
          <Text strong>verdict</Text> 结论: {job.decision} · 分数 {job.totalScore?.toFixed(2) ?? '-'}
          <br />
          <Text type="secondary">{job.finishedAt ?? ''}</Text>
        </span>
      ),
    });
  }

  if (job.status === 'failed') {
    items.push({
      color: 'red',
      children: (
        <span style={{ fontSize: 12 }}>
          <Text strong>error</Text> {job.errorSummary ?? job.lastError ?? '未知错误'}
          <br />
          <Text type="secondary">尝试 {job.retryCount ?? job.attempts ?? 0} 次</Text>
        </span>
      ),
    });
  }

  return items;
}

function buildTimelineFromRecords(records: AiReviewJobTimelineItem[]) {
  return records.map((item, index) => ({
    color: timelineColor(item),
    children: (
      <span style={{ fontSize: 12 }}>
        <Text strong>{item.title || item.stage}</Text>
        {item.message && <> {item.message}</>}
        <br />
        <Text type="secondary">{item.occurredAt || '等待记录时间'}</Text>
      </span>
    ),
    key: `${item.roundNo}-${item.stage}-${item.occurredAt ?? index}`,
  }));
}

function timelineColor(item: AiReviewJobTimelineItem): string {
  if (item.stage === 'error') return 'red';
  if (item.stage === 'verdict') {
    if (item.decision === 'PASS') return 'green';
    if (item.decision === 'REJECT') return 'red';
    return 'orange';
  }
  return 'blue';
}
