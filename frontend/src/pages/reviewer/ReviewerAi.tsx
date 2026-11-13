import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  ExclamationCircleOutlined,
  SearchOutlined,
} from '@ant-design/icons';
import {
  App as AntdApp,
  Button,
  Card,
  Empty,
  Input,
  Segmented,
  Space,
  Spin,
  Tag,
  Typography,
} from 'antd';
import { useNavigate, useSearchParams } from 'react-router-dom';

import { reviewerApi } from '../../api/reviewer';
import { AiAssistantIcon } from '../../components/icons';
import type {
  AiReviewResult,
  AiReviewTaskSummary,
  AnnotationToReview,
  ReviewBatch,
  ReviewerListView,
} from '../../types/reviewer';

/**
 * AI 预审页:按「任务」聚合展示 AI 已出结论的标注。
 *   - 顶层是优美的任务卡片,显示 PASS / NEED_HUMAN / REJECT 计数;
 *   - 每张卡片带「进入审核」按钮,点击跳到三栏审核工作台 /reviewer/ai/{taskId}。
 * 后端接口(待实现):
 *   GET  /reviewer/ai-review/tasks
 *   GET  /reviewer/ai-review/tasks/{taskId}/annotations
 *   POST /reviewer/annotations/{annotationId}/decision
 */

type DecisionFilter = 'all' | AiReviewResult['decision'];

/** 待审队列统一视图：batch 来自通用待审批次，ai 来自现有 AI 任务摘要。 */
interface ReviewQueueTask {
  taskId: string;
  taskTitle: string;
  taskType?: string;
  pending: number;
  reviewed: number;
  needHumanReview: number;
  total: number;
  source: 'batch' | 'ai';
  passCount: number;
  needHumanCount: number;
  rejectCount: number;
  pendingHuman: number;
  reviewedCount: number;
}

function fromBatch(batch: ReviewBatch): ReviewQueueTask {
  return {
    taskId: batch.taskId,
    taskTitle: batch.taskTitle,
    taskType: batch.taskType,
    pending: batch.pending,
    reviewed: batch.reviewed,
    needHumanReview: batch.needHumanReview,
    total: batch.pending + batch.reviewed,
    source: 'batch',
    passCount: 0,
    needHumanCount: 0,
    rejectCount: 0,
    pendingHuman: batch.pending,
    reviewedCount: batch.reviewed,
  };
}

function fromAiSummary(task: AiReviewTaskSummary): ReviewQueueTask {
  return {
    taskId: task.taskId,
    taskTitle: task.taskTitle,
    taskType: task.taskType,
    pending: task.pendingHuman,
    reviewed: task.reviewedCount ?? 0,
    needHumanReview: task.needHumanCount,
    total: task.total,
    source: 'ai',
    passCount: task.passCount,
    needHumanCount: task.needHumanCount,
    rejectCount: task.rejectCount,
    pendingHuman: task.pendingHuman,
    reviewedCount: task.reviewedCount ?? 0,
  };
}

export default function ReviewerAi() {
  const { message } = AntdApp.useApp();
  const navigate = useNavigate();
  const [searchParams] = useSearchParams();
  const requestedTaskId = searchParams.get('taskId');
  const [tasks, setTasks] = useState<ReviewQueueTask[]>([]);
  const [filter, setFilter] = useState<DecisionFilter>('all');
  /** 任务视图:待审 / 已完成 / 全部。已完成视图下任务卡片只读。 */
  const [view, setView] = useState<ReviewerListView>('pending');
  const [keyword, setKeyword] = useState('');
  const [loading, setLoading] = useState(true);
  const [usingFallback, setUsingFallback] = useState(false);

  const loadTasks = useCallback(async () => {
    setLoading(true);
    try {
      if (view === 'pending') {
        const resp = await reviewerApi.listBatches({
          status: 'all',
          keyword: keyword || undefined,
          page: 1,
          pageSize: 100,
        });
        setTasks((resp.items ?? []).filter((batch) => batch.pending > 0).map(fromBatch));
        setUsingFallback(false);
      } else {
        const resp = await reviewerApi.listAiReviewTasks({
          decision: filter,
          keyword: keyword || undefined,
          view,
        });
        setTasks((resp.items ?? []).map(fromAiSummary));
        setUsingFallback(false);
      }
    } catch {
      if (view === 'pending') {
        message.error('加载待审任务失败');
        setTasks([]);
      } else {
        try {
          const res = await fetch('/sample-datasets/reviewer-annotations.json');
          const data = await res.json();
          const items = (data.items as AnnotationToReview[]) ?? [];
          setTasks(groupTasksFromItems(items).map(fromAiSummary));
          setUsingFallback(true);
        } catch {
          message.error('加载 AI 预审任务失败');
          setTasks([]);
        }
      }
    } finally {
      setLoading(false);
    }
  }, [filter, keyword, message, view]);

  useEffect(() => {
    void loadTasks();
  }, [loadTasks]);

  const visibleTasks = useMemo(() => {
    const kw = keyword.trim().toLowerCase();
    return tasks.filter((t) => {
      if (t.source === 'ai' && filter !== 'all') {
        const count =
          filter === 'PASS'
            ? t.passCount
            : filter === 'REJECT'
              ? t.rejectCount
              : t.needHumanCount;
        if (count <= 0) return false;
      }
      if (kw && !`${t.taskTitle} ${t.taskType ?? ''}`.toLowerCase().includes(kw)) {
        return false;
      }
      return true;
    });
  }, [tasks, filter, keyword]);

  const totalAnnotations = useMemo(
    () => visibleTasks.reduce((sum, task) => sum + (view === 'pending' ? task.pending : task.total), 0),
    [view, visibleTasks],
  );

  /** 进入对应任务的工作台。已完成视图带 view=reviewed 切换为只读模式。 */
  const enterTask = useCallback(
    (task: ReviewQueueTask) => {
      const readOnly = view === 'reviewed' || (view === 'all' && task.pendingHuman <= 0);
      const target = readOnly
        ? `/reviewer/ai/${encodeURIComponent(task.taskId)}?view=reviewed`
        : `/reviewer/ai/${encodeURIComponent(task.taskId)}`;
      navigate(target);
    },
    [navigate, view],
  );

  /** 从工作概览带 taskId 进入时，仅当任务有 AI 预审结果才打开工作台。 */
  useEffect(() => {
    if (!requestedTaskId || loading) {
      return;
    }
    const task = tasks.find((item) => item.taskId === requestedTaskId);
    if (task) {
      enterTask(task);
      return;
    }
    message.warning('该任务暂无 AI 预审结果，请从列表中选择其他任务');
    navigate('/reviewer/ai', { replace: true });
  }, [enterTask, loading, message, navigate, requestedTaskId, tasks]);

  return (
    <Space direction="vertical" size="large" className="page-stack">
      <div className="page-title-row">
        <Space direction="vertical" size={4}>
          <Typography.Title level={3}>待审队列</Typography.Title>
          <Typography.Text type="secondary">
            按任务集中查看 AI 预审结果,点击「进入审核」逐条裁决并入库。
          </Typography.Text>
        </Space>
        {usingFallback && <Tag color="gold">演示模式 · 接口未连接</Tag>}
      </div>

      <Card>
        <Space size={12} wrap>
          <Input
            allowClear
            prefix={<SearchOutlined />}
            placeholder="搜索任务名称 / 类型"
            style={{ width: 280 }}
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
          />
          <Segmented
            options={[
              { label: '待审', value: 'pending' },
              { label: '已完成', value: 'reviewed' },
              { label: '全部', value: 'all' },
            ]}
            value={view}
            onChange={(v) => setView(v as ReviewerListView)}
          />
          {view !== 'pending' && (
            <Segmented
              options={[
                { label: '全部', value: 'all' },
                { label: 'PASS', value: 'PASS' },
                { label: '人工复核', value: 'NEED_HUMAN_REVIEW' },
                { label: 'REJECT', value: 'REJECT' },
              ]}
              value={filter}
              onChange={(v) => setFilter(v as DecisionFilter)}
            />
          )}
          <Tag icon={<AiAssistantIcon />} color="processing">
            {visibleTasks.length} 个任务 · {totalAnnotations} 条
            {view === 'pending' ? '待审' : ' AI 结果'}
          </Tag>
        </Space>
      </Card>

      <Spin spinning={loading}>
        {visibleTasks.length === 0 && !loading ? (
          <Card>
            <Empty
              description={
                view === 'reviewed'
                  ? '尚未审核过任何任务'
                  : view === 'all'
                    ? '暂无 AI 预审结果'
                    : '暂无待审任务'
              }
            />
          </Card>
        ) : (
          <div className="ai-review-card-grid">
            {visibleTasks.map((task) => (
              <AiReviewTaskCard
                key={`${view}-${task.taskId}`}
                task={task}
                view={view}
                onEnter={() => enterTask(task)}
              />
            ))}
          </div>
        )}
      </Spin>

      <Card>
        <Space size={6} wrap>
          <ExclamationCircleOutlined style={{ color: '#f59e0b' }} />
          <Typography.Text type="secondary">
            当 AI 结果与人工裁决出现分歧并升级时,会进入「争议样本」页;计划书 4.4 要求保留 prompt 与 response 快照。
          </Typography.Text>
        </Space>
      </Card>
    </Space>
  );
}

/* ============ 任务卡片 ============ */
function AiReviewTaskCard({
  task,
  view,
  onEnter,
}: {
  task: ReviewQueueTask;
  view: ReviewerListView;
  onEnter: () => void;
}) {
  const isBatch = task.source === 'batch';
  const reviewedCount = task.reviewedCount ?? 0;
  const isReviewedOnly = view === 'reviewed' || (view !== 'pending' && task.pendingHuman <= 0);
  const donePct = isBatch
    ? task.total > 0
      ? Math.round((task.reviewed / task.total) * 100)
      : 0
    : task.total > 0
      ? isReviewedOnly
        ? 100
        : Math.round(((task.total - task.pendingHuman) / task.total) * 100)
      : 0;
  const buttonText = isReviewedOnly ? '查看历史 →' : '进入审核 →';
  const progressText = isBatch
    ? `待审 ${task.pending} · 已审 ${task.reviewed} · 共 ${task.total} 条`
    : isReviewedOnly
      ? `已审 ${reviewedCount || task.total} · 共 ${task.total} 条`
      : `待审 ${task.pendingHuman} · 共 ${task.total} 条`;

  return (
    <Card className={`ai-review-card${isReviewedOnly ? ' is-reviewed' : ''}`} hoverable onClick={onEnter}>
      <div className="ai-review-card-head">
        <div className="ai-review-card-icon">
          <AiAssistantIcon />
        </div>
        <div className="ai-review-card-titles">
          <span className="ai-review-card-title">{task.taskTitle}</span>
          {task.taskType && <span className="ai-review-card-type">{task.taskType}</span>}
        </div>
        {isReviewedOnly && <Tag color="default">已完成</Tag>}
      </div>

      <div className="ai-review-card-stats">
        {isBatch ? (
          <>
            <div className="ai-review-stat is-human">
              <span className="ai-review-stat-num">{task.pending}</span>
              <span className="ai-review-stat-label">待审</span>
            </div>
            <div className="ai-review-stat is-reject">
              <span className="ai-review-stat-num">{task.needHumanReview}</span>
              <span className="ai-review-stat-label">AI 标记需人工</span>
            </div>
            <div className="ai-review-stat is-pass">
              <span className="ai-review-stat-num">{task.reviewed}</span>
              <span className="ai-review-stat-label">已审</span>
            </div>
          </>
        ) : (
          <>
            <div className="ai-review-stat is-pass">
              <span className="ai-review-stat-num">{task.passCount}</span>
              <span className="ai-review-stat-label">建议通过</span>
            </div>
            <div className="ai-review-stat is-human">
              <span className="ai-review-stat-num">{task.needHumanCount}</span>
              <span className="ai-review-stat-label">人工复核</span>
            </div>
            <div className="ai-review-stat is-reject">
              <span className="ai-review-stat-num">{task.rejectCount}</span>
              <span className="ai-review-stat-label">建议打回</span>
            </div>
          </>
        )}
      </div>

      <div className="ai-review-card-progress">
        <div className="ai-review-card-progress-bar">
          <span style={{ width: `${donePct}%` }} />
        </div>
        <span className="ai-review-card-progress-text">{progressText}</span>
      </div>

      <Button
        type={isReviewedOnly ? 'default' : 'primary'}
        block
        className="ai-review-card-enter"
        onClick={(e) => {
          e.stopPropagation();
          onEnter();
        }}
      >
        {buttonText}
      </Button>
    </Card>
  );
}

/* ============ 工具函数 ============ */

/** 把扁平标注列表按任务聚合成任务摘要(演示模式 / 无后端聚合接口时使用) */
export function groupTasksFromItems(items: AnnotationToReview[]): AiReviewTaskSummary[] {
  const map = new Map<string, AiReviewTaskSummary>();
  for (const it of items) {
    if (!it.aiResult) continue;
    const taskId = it.taskId ?? `schema-${it.schemaVersionId}`;
    const taskTitle = it.taskTitle ?? `Schema ${it.schemaVersionId} 任务`;
    let summary = map.get(taskId);
    if (!summary) {
      summary = {
        taskId,
        taskTitle,
        taskType: it.taskType,
        total: 0,
        passCount: 0,
        needHumanCount: 0,
        rejectCount: 0,
        pendingHuman: 0,
        reviewedCount: 0,
      };
      map.set(taskId, summary);
    }
    summary.total += 1;
    summary.pendingHuman += 1;
    if (it.aiResult.decision === 'PASS') summary.passCount += 1;
    if (it.aiResult.decision === 'REJECT') summary.rejectCount += 1;
    if (it.aiResult.decision === 'NEED_HUMAN_REVIEW') summary.needHumanCount += 1;
  }
  return Array.from(map.values());
}
