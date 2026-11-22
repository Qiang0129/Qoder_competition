import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowLeftOutlined,
  CheckCircleFilled,
  ClockCircleOutlined,
  ExclamationCircleOutlined,
} from '@ant-design/icons';
import {
  Alert,
  App as AntdApp,
  Button,
  Checkbox,
  Drawer,
  Empty,
  Input,
  Modal,
  Spin,
  Tag,
} from 'antd';
import { useNavigate, useParams, useSearchParams } from 'react-router-dom';

import { getApiErrorMessage } from '../../api/client';
import { reviewerApi } from '../../api/reviewer';
import { AiAssistantIcon } from '../../components/icons';
import { CardHint } from '../../components/CardHint';
import { toAnswerDisplayEntries, type AnswerDisplayEntry } from '../../modules/schema/answerDisplay';
import {
  AttachmentDisplayList,
  filterVisibleAnswer,
  LabelHubFormRenderer,
  RichTextMarkdown,
} from '../../modules/schema';
import { ReviewQuestionCard } from './ReviewQuestionCard';
import type {
  AiReviewFieldIssue,
  AiReviewResult,
  AnnotationToReview,
} from '../../types/reviewer';

/**
 * AI 预审三栏审核工作台。
 *   - 左:按 AI 建议分组的标注列表(建议通过 / 建议打回 / 人工复核),支持批量操作;
 *   - 中:选中条目的详情(答案、AI 预审评分与评语、审核意见、风险标记、裁决按钮);
 *   - 右:今日审核统计 + 当前条目的审核时间线。
 * 数据来源:GET /reviewer/ai-review/tasks/{taskId}/annotations;
 * 裁决:POST /reviewer/annotations/{annotationId}/decision。
 */

type AiTab = 'PASS' | 'REJECT' | 'NEED_HUMAN_REVIEW';

/** 待审分组按优先级展示：AI 建议打回最优先，人工复核其次，建议通过最后。 */
const TAB_PRIORITY: AiTab[] = ['REJECT', 'NEED_HUMAN_REVIEW', 'PASS'];
const PAGE_SIZE = 20;

const decisionMeta: Record<AiReviewResult['decision'], { color: string; label: string }> = {
  PASS: { color: 'success', label: '建议通过' },
  REJECT: { color: 'error', label: '建议打回' },
  NEED_HUMAN_REVIEW: { color: 'warning', label: '人工复核' },
};

const fieldIssueSeverityMeta: Record<'high' | 'medium' | 'low', { color: string; label: string }> = {
  high: { color: 'error', label: '高' },
  medium: { color: 'warning', label: '中' },
  low: { color: 'default', label: '低' },
};

/** 已完成视图下用于展示当前 reviewer 的最终人工裁决。后端 decision 已统一大写。 */
function humanDecisionMeta(
  decision: AnnotationToReview['decision'],
): { color: string; label: string } | null {
  if (!decision) return null;
  const key = decision.toString().toUpperCase();
  switch (key) {
    case 'APPROVE':
      return { color: 'success', label: '通过' };
    case 'RETURN':
      return { color: 'error', label: '打回' };
    case 'REVISE':
      return { color: 'processing', label: '直接修订' };
    case 'ESCALATE':
      return { color: 'magenta', label: '已升级争议' };
    default:
      return { color: 'default', label: key };
  }
}

export default function ReviewerAiWorkbench() {
  const { taskId = '' } = useParams<{ taskId: string }>();
  const [searchParams] = useSearchParams();
  /** 视图模式:reviewed = 只读历史回看;其他 = 默认待审审核模式 */
  const view: 'reviewed' | 'pending' =
    searchParams.get('view') === 'reviewed' ? 'reviewed' : 'pending';
  const readOnly = view === 'reviewed';
  const { message } = AntdApp.useApp();
  const navigate = useNavigate();

  const [items, setItems] = useState<AnnotationToReview[]>([]);
  const [loading, setLoading] = useState(true);
  const [taskTitle, setTaskTitle] = useState('AI 预审');
  const [tab, setTab] = useState<AiTab>('REJECT');
  const [counts, setCounts] = useState<Record<AiTab, number>>({
    PASS: 0,
    NEED_HUMAN_REVIEW: 0,
    REJECT: 0,
  });
  const [page, setPage] = useState(1);
  const [total, setTotal] = useState(0);
  const [tabLoading, setTabLoading] = useState(false);
  const [loadingMore, setLoadingMore] = useState(false);
  /** 快速切换分组时丢弃旧请求，避免旧数据覆盖当前分组。 */
  const loadSeqRef = useRef(0);
  const [activeId, setActiveId] = useState<string | null>(null);
  const [opinion, setOpinion] = useState('');
  const [todayApproved, setTodayApproved] = useState(0);
  const [todayReturned, setTodayReturned] = useState(0);
  // 左栏多选(批量操作)
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set());
  const [error, setError] = useState<string | null>(null);
  const [committingId, setCommittingId] = useState<string | null>(null);
  const [bulkCommitting, setBulkCommitting] = useState(false);
  const [reviseTarget, setReviseTarget] = useState<AnnotationToReview | null>(null);
  const [revisionAnswer, setRevisionAnswer] = useState<Record<string, unknown>>({});
  const [revisionSubmitting, setRevisionSubmitting] = useState(false);

  const loadCounts = useCallback(async () => {
    const [pass, needHuman, reject] = await Promise.all([
      reviewerApi.listAiReviewAnnotations(taskId, { view, decision: 'PASS', page: 1, pageSize: 1 }),
      reviewerApi.listAiReviewAnnotations(taskId, {
        view,
        decision: 'NEED_HUMAN_REVIEW',
        page: 1,
        pageSize: 1,
      }),
      reviewerApi.listAiReviewAnnotations(taskId, { view, decision: 'REJECT', page: 1, pageSize: 1 }),
    ]);
    const next: Record<AiTab, number> = {
      PASS: pass.total,
      NEED_HUMAN_REVIEW: needHuman.total,
      REJECT: reject.total,
    };
    setCounts(next);
    return next;
  }, [taskId, view]);

  const loadTab = useCallback(
    async (target: AiTab, targetPage: number, append: boolean) => {
      if (append) setLoadingMore(true);
      else setTabLoading(true);
      setError(null);
      const seq = ++loadSeqRef.current;
      try {
        const resp = await reviewerApi.listAiReviewAnnotations(taskId, {
          view,
          decision: target,
          page: targetPage,
          pageSize: PAGE_SIZE,
        });
        if (seq !== loadSeqRef.current) return;
        setItems((prev) => {
          if (!append) return resp.items ?? [];
          const seen = new Set(prev.map((it) => it.annotationId));
          return [...prev, ...(resp.items ?? []).filter((it) => !seen.has(it.annotationId))];
        });
        setPage(targetPage);
        setTotal(resp.total);
        setCounts((prev) => ({ ...prev, [target]: resp.total }));
      } catch (requestError) {
        if (seq !== loadSeqRef.current) return;
        const text = getApiErrorMessage(requestError, '加载任务标注失败');
        setError(text);
        message.error(text);
      } finally {
        if (seq === loadSeqRef.current) {
          setTabLoading(false);
          setLoadingMore(false);
        }
      }
    },
    [taskId, view, message],
  );

  const loadPending = useCallback(
    async (targetPage: number, append: boolean) => {
      if (append) setLoadingMore(true);
      else setTabLoading(true);
      setError(null);
      const seq = ++loadSeqRef.current;
      try {
        const resp = await reviewerApi.listAnnotations(taskId, {
          pendingOnly: true,
          page: targetPage,
          pageSize: PAGE_SIZE,
        });
        if (seq !== loadSeqRef.current) return;
        setItems((prev) => {
          if (!append) return resp.items ?? [];
          const seen = new Set(prev.map((it) => it.annotationId));
          return [...prev, ...(resp.items ?? []).filter((it) => !seen.has(it.annotationId))];
        });
        setPage(targetPage);
        setTotal(resp.total);
      } catch (requestError) {
        if (seq !== loadSeqRef.current) return;
        const text = getApiErrorMessage(requestError, '加载待审题目失败');
        setError(text);
        message.error(text);
      } finally {
        if (seq === loadSeqRef.current) {
          setTabLoading(false);
          setLoadingMore(false);
        }
      }
    },
    [taskId, message],
  );

  const reloadAll = useCallback(async () => {
    setLoading(true);
    setError(null);
    try {
      if (!readOnly) {
        await loadPending(1, false);
        return;
      }
      const next = await loadCounts();
      const target = next[tab] > 0 ? tab : (TAB_PRIORITY.find((key) => next[key] > 0) ?? 'REJECT');
      setTab(target);
      await loadTab(target, 1, false);
    } catch (requestError) {
      setError(getApiErrorMessage(requestError, '加载任务标注失败'));
    } finally {
      setLoading(false);
    }
  }, [loadCounts, loadPending, loadTab, readOnly, tab]);

  useEffect(() => {
    let cancelled = false;
    (async () => {
      setLoading(true);
      try {
        if (!readOnly) {
          await loadPending(1, false);
          return;
        }
        const next = await loadCounts();
        if (cancelled) return;
        const first = TAB_PRIORITY.find((key) => next[key] > 0) ?? 'REJECT';
        setTab(first);
        await loadTab(first, 1, false);
      } catch (requestError) {
        if (!cancelled) setError(getApiErrorMessage(requestError, '加载任务标注失败'));
      } finally {
        if (!cancelled) setLoading(false);
      }
    })();
    return () => {
      cancelled = true;
    };
  }, [loadCounts, loadPending, loadTab, readOnly]);

  // 设置任务标题(真实接口下取第一条的 taskTitle)
  useEffect(() => {
    if (items.length > 0 && items[0].taskTitle) setTaskTitle(items[0].taskTitle);
  }, [items]);

  // 当前分组列表变化时，保证选中项仍然存在；不存在则选中第一条。
  useEffect(() => {
    if (items.length > 0) {
      if (!items.some((it) => it.annotationId === activeId)) {
        setActiveId(items[0].annotationId);
        setOpinion('');
      }
    } else {
      setActiveId(null);
    }
  }, [items, activeId]);

  // 当前分组审完或首次加载后列表为空但仍有剩余，自动回补第一页。
  useEffect(() => {
    if (!loading && !tabLoading && !loadingMore && items.length === 0 && total > 0) {
      void (readOnly ? loadTab(tab, 1, false) : loadPending(1, false));
    }
  }, [items.length, total, tab, readOnly, loading, tabLoading, loadingMore, loadTab, loadPending]);

  const active = useMemo(
    () => items.find((it) => it.annotationId === activeId) ?? null,
    [items, activeId],
  );

  function removeReviewedItem(annotationId: string) {
    setItems((prev) => prev.filter((it) => it.annotationId !== annotationId));
    setSelectedIds((prev) => {
      const next = new Set(prev);
      next.delete(annotationId);
      return next;
    });
    if (readOnly) {
      setCounts((prev) => ({ ...prev, [tab]: Math.max(0, prev[tab] - 1) }));
    }
    setTotal((prev) => Math.max(0, prev - 1));
  }

  async function commit(annotationId: string, decision: 'APPROVE' | 'RETURN') {
    const reason = opinion.trim();
    if (decision === 'RETURN' && !reason) {
      message.warning('打回时必须填写具体原因');
      return;
    }
    setCommittingId(annotationId);
    try {
      await reviewerApi.submitReview(annotationId, {
        decision,
        reason: reason || undefined,
      });
      removeReviewedItem(annotationId);
      setOpinion('');
      if (decision === 'APPROVE') setTodayApproved((n) => n + 1);
      if (decision === 'RETURN') setTodayReturned((n) => n + 1);
      message.success(decision === 'APPROVE' ? '已通过并入库' : '已打回');
    } catch (requestError) {
      message.error(getApiErrorMessage(requestError, '提交审核结论失败'));
    } finally {
      setCommittingId(null);
    }
  }

  function openEscalateDispute(item: AnnotationToReview) {
    const reason = opinion.trim();
    if (!reason) {
      message.warning('升级争议时必须填写具体原因');
      return;
    }
    Modal.confirm({
      title: '升级为争议样本',
      content: '升级后该样本将进入「争议样本」页，由 Reviewer 进行终审处理。',
      okText: '确认升级',
      okButtonProps: { danger: true },
      onOk: async () => {
        setCommittingId(item.annotationId);
        try {
          await reviewerApi.submitReview(item.annotationId, {
            decision: 'ESCALATE',
            reason,
          });
          removeReviewedItem(item.annotationId);
          setOpinion('');
          message.success('已升级为争议样本');
        } catch (requestError) {
          message.error(getApiErrorMessage(requestError, '升级争议失败'));
        } finally {
          setCommittingId(null);
        }
      },
    });
  }

  function openRevise(item: AnnotationToReview) {
    if (!item.schemaFields?.length) {
      message.warning('缺少 Schema 快照,无法就地修订');
      return;
    }
    setReviseTarget(item);
    setRevisionAnswer(item.answerJson ?? {});
  }

  async function submitRevision() {
    if (!reviseTarget) return;
    const schema = reviseTarget.schemaFields ?? [];
    if (schema.length === 0) {
      message.warning('缺少 Schema 快照,无法就地修订');
      return;
    }
    setRevisionSubmitting(true);
    try {
      const answerJson = filterVisibleAnswer(schema, revisionAnswer);
      await reviewerApi.submitReview(reviseTarget.annotationId, {
        decision: 'REVISE',
        reason: opinion.trim() || undefined,
        answerJson,
      });
      removeReviewedItem(reviseTarget.annotationId);
      setReviseTarget(null);
      setRevisionAnswer({});
      setOpinion('');
      setTodayApproved((n) => n + 1);
      message.success('已修订并入库');
    } catch (requestError) {
      message.error(getApiErrorMessage(requestError, '直接修订失败'));
    } finally {
      setRevisionSubmitting(false);
    }
  }

  function toggleSelect(annotationId: string) {
    setSelectedIds((prev) => {
      const next = new Set(prev);
      if (next.has(annotationId)) next.delete(annotationId);
      else next.add(annotationId);
      return next;
    });
  }

  function toggleSelectAll() {
    setSelectedIds((prev) => {
      const allIds = items.map((it) => it.annotationId);
      const allSelected = allIds.length > 0 && allIds.every((id) => prev.has(id));
      return allSelected ? new Set() : new Set(allIds);
    });
  }

  /** 批量裁决:对当前选中项依次提交 */
  async function batchCommit(decision: 'APPROVE' | 'RETURN') {
    const ids = items
      .map((it) => it.annotationId)
      .filter((id) => selectedIds.has(id));
    if (ids.length === 0) return;
    if (decision === 'RETURN') {
      promptBatchReturn(ids);
      return;
    }
    await runBatchCommit(ids, decision);
  }

  function promptBatchReturn(ids: string[]) {
    let reason = '';
    Modal.confirm({
      title: `批量打回 ${ids.length} 条`,
      content: (
        <Input.TextArea
          rows={4}
          placeholder="请输入统一打回原因,将写入每条人工审核记录"
          onChange={(event) => {
            reason = event.target.value;
          }}
        />
      ),
      okText: '确认打回',
      okButtonProps: { danger: true },
      onOk: async () => {
        const trimmed = reason.trim();
        if (!trimmed) {
          message.warning('批量打回必须填写统一原因');
          return Promise.reject();
        }
        await runBatchCommit(ids, 'RETURN', trimmed);
      },
    });
  }

  async function runBatchCommit(ids: string[], decision: 'APPROVE' | 'RETURN', reason?: string) {
    setBulkCommitting(true);
    try {
      const results = await Promise.allSettled(
        ids.map((id) =>
          reviewerApi.submitReview(id, {
            decision,
            reason,
          }),
        ),
      );
      const succeededIds = ids.filter((_, index) => results[index].status === 'fulfilled');
      const failed = ids.length - succeededIds.length;
      if (succeededIds.length > 0) {
        const idSet = new Set(succeededIds);
        setItems((prev) => prev.filter((it) => !idSet.has(it.annotationId)));
        if (readOnly) {
          setCounts((prev) => ({
            ...prev,
            [tab]: Math.max(0, prev[tab] - succeededIds.length),
          }));
        }
        setTotal((prev) => Math.max(0, prev - succeededIds.length));
        setSelectedIds((prev) => {
          const next = new Set(prev);
          succeededIds.forEach((id) => next.delete(id));
          return next;
        });
        if (decision === 'APPROVE') setTodayApproved((n) => n + succeededIds.length);
        if (decision === 'RETURN') setTodayReturned((n) => n + succeededIds.length);
      }
      if (failed > 0) {
        message.warning(
          `已${decision === 'APPROVE' ? '通过' : '打回'} ${succeededIds.length} 条,失败 ${failed} 条`,
        );
      } else {
        message.success(`已批量${decision === 'APPROVE' ? '通过' : '打回'} ${succeededIds.length} 条`);
      }
    } finally {
      setBulkCommitting(false);
    }
  }

  const selectedCount = items.filter((it) => selectedIds.has(it.annotationId)).length;
  const allSelected = items.length > 0 && selectedCount === items.length;
  const totalCount = readOnly
    ? counts.PASS + counts.NEED_HUMAN_REVIEW + counts.REJECT
    : total;

  const tabItems: { key: AiTab; label: string; count: number; tone: string }[] = [
    { key: 'REJECT', label: '建议打回', count: counts.REJECT, tone: 'reject' },
    { key: 'NEED_HUMAN_REVIEW', label: '人工复核', count: counts.NEED_HUMAN_REVIEW, tone: 'human' },
    { key: 'PASS', label: '建议通过', count: counts.PASS, tone: 'pass' },
  ];

  function handleTabChange(next: AiTab) {
    if (next === tab) return;
    setTab(next);
    setSelectedIds(new Set());
    setActiveId(null);
    setOpinion('');
    void loadTab(next, 1, false);
  }

  return (
    <div className="ai-wb">
      <div className="ai-wb-topbar">
        <Button icon={<ArrowLeftOutlined />} onClick={() => navigate('/reviewer/ai')}>
          返回任务列表
        </Button>
        <span className="ai-wb-task-title">{taskTitle}</span>
        {readOnly ? (
          <Tag color="default">已完成 · 仅查看</Tag>
        ) : (
          <Tag icon={<AiAssistantIcon />} color="processing">
            共 {totalCount} 条待审
          </Tag>
        )}
      </div>

      <Spin spinning={loading}>
        {error && (
          <Alert
            className="ai-wb-error"
            type="error"
            showIcon
            message={error}
            action={<Button size="small" onClick={() => void reloadAll()}>重试</Button>}
          />
        )}
        <div className="ai-wb-grid">
          {/* 左栏:列表 */}
          <div className="ai-wb-list-col">
            <div className="ai-wb-list-inner">
              {readOnly && (
                <div className="ai-wb-tabs" role="tablist">
                  {tabItems.map((t) => (
                    <button
                      key={t.key}
                      type="button"
                      role="tab"
                      aria-selected={tab === t.key}
                      className={`ai-wb-tab is-${t.tone}${tab === t.key ? ' is-active' : ''}`}
                      onClick={() => handleTabChange(t.key)}
                    >
                      <span className="ai-wb-tab-label">{t.label}</span>
                      <span className="ai-wb-tab-count">{t.count}</span>
                    </button>
                  ))}
                </div>
              )}

              {/* 批量操作栏:已完成视图(只读)下隐藏,避免误触 */}
              {!readOnly && (
                <div className="ai-wb-bulkbar">
                  <Checkbox
                    checked={allSelected}
                    indeterminate={selectedCount > 0 && !allSelected}
                    onChange={toggleSelectAll}
                    disabled={items.length === 0}
                  >
                    {selectedCount > 0
                      ? `已选 ${selectedCount} 条`
                      : items.length < total
                        ? '全选已加载'
                        : '全选'}
                  </Checkbox>
                  <div className="ai-wb-bulk-actions">
                    <Button
                      size="small"
                      className="ai-wb-bulk-btn is-approve"
                      disabled={selectedCount === 0}
                      loading={bulkCommitting}
                      onClick={() => void batchCommit('APPROVE')}
                    >
                      批量通过
                    </Button>
                    <Button
                      size="small"
                      className="ai-wb-bulk-btn is-return"
                      disabled={selectedCount === 0}
                      loading={bulkCommitting}
                      onClick={() => void batchCommit('RETURN')}
                    >
                      批量打回
                    </Button>
                  </div>
                </div>
              )}

              <div className="ai-wb-list">
                {tabLoading ? (
                  <div style={{ display: 'flex', justifyContent: 'center', padding: 24 }}>
                    <Spin />
                  </div>
                ) : items.length === 0 ? (
                  <Empty
                    image={Empty.PRESENTED_IMAGE_SIMPLE}
                    description={
                      readOnly
                        ? '该分组暂无已审条目'
                        : '暂无待审条目；如 AI 正在预审，请稍后刷新'
                    }
                  />
                ) : (
                  items.map((it) => (
                    <AnnotationListItem
                      key={it.annotationId}
                      item={it}
                      active={it.annotationId === activeId}
                      selected={selectedIds.has(it.annotationId)}
                      readOnly={readOnly}
                      onToggleSelect={() => toggleSelect(it.annotationId)}
                      onClick={() => {
                        setActiveId(it.annotationId);
                        setOpinion('');
                      }}
                    />
                  ))
                )}
                {!tabLoading && items.length < total && (
                  <div style={{ padding: '8px 0' }}>
                    <Button
                      block
                      loading={loadingMore}
                      onClick={() =>
                        void (readOnly
                          ? loadTab(tab, page + 1, true)
                          : loadPending(page + 1, true))
                      }
                    >
                      加载更多（已显示 {items.length} / {total}）
                    </Button>
                  </div>
                )}
              </div>
            </div>
          </div>

          {/* 中栏:详情 */}
          <div className="ai-wb-detail-col">
            {active ? (
              <AnnotationDetail
                item={active}
                opinion={opinion}
                onOpinionChange={setOpinion}
                onReturn={() => void commit(active.annotationId, 'RETURN')}
                onRevise={() => openRevise(active)}
                onEscalate={() => openEscalateDispute(active)}
                onApprove={() => void commit(active.annotationId, 'APPROVE')}
                committing={committingId === active.annotationId}
                readOnly={readOnly}
              />
            ) : (
              <div className="ai-wb-detail-empty">
                <Empty description="请选择左侧待审条目" />
              </div>
            )}
          </div>

          {/* 右栏:统计 + 时间线 */}
          <div className="ai-wb-side-col">
            <div className="ai-wb-stat-grid">
              <div className="ai-wb-stat-card">
                <span className="ai-wb-stat-num">{todayApproved + todayReturned}</span>
                <span className="ai-wb-stat-label">今日已审 <CardHint text="今日我完成裁决的总数 = 通过 + 打回。" /></span>
              </div>
              <div className="ai-wb-stat-card">
                <span className="ai-wb-stat-num is-green">{todayApproved}</span>
                <span className="ai-wb-stat-label">今日通过 <CardHint text="今日我裁决为「通过」并入库的答案数。" /></span>
              </div>
              <div className="ai-wb-stat-card">
                <span className="ai-wb-stat-num">{items.length}</span>
                <span className="ai-wb-stat-label">待我审核 <CardHint text="当前分组中已加载、等待我裁决的答案数，不含未加载页。" /></span>
              </div>
              <div className="ai-wb-stat-card">
                <span className="ai-wb-stat-num is-amber">{todayReturned}</span>
                <span className="ai-wb-stat-label">今日打回 <CardHint text="今日我裁决为「打回」的答案数，标注员需修改后重提。" /></span>
              </div>
            </div>

            <div className="ai-wb-timeline-card">
              <div className="ai-wb-timeline-title">
                审核时间线 {active ? `（第 ${displayItemIndex(active)} 题）` : ''}
              </div>
              {active ? (
                <ReviewTimeline item={active} />
              ) : (
                <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无" />
              )}
            </div>
          </div>
        </div>
      </Spin>
      <Drawer
        title={reviseTarget ? `直接修订 · ${pickTitle(reviseTarget)}` : '直接修订'}
        open={!!reviseTarget}
        width={720}
        onClose={() => {
          if (!revisionSubmitting) {
            setReviseTarget(null);
            setRevisionAnswer({});
          }
        }}
        destroyOnClose
        extra={
          <Button
            type="primary"
            loading={revisionSubmitting}
            onClick={() => void submitRevision()}
          >
            修订并入库
          </Button>
        }
      >
        {reviseTarget && reviseTarget.schemaFields?.length ? (
          <div className="ai-wb-revise-drawer">
            <Alert
              type="info"
              showIcon
              message="修订提交后会生成新的 accepted 版本,不会重新进入 AI 预审。"
            />
            <LabelHubFormRenderer
              schema={reviseTarget.schemaFields}
              tabs={reviseTarget.schemaTabs}
              rawPayload={reviseTarget.rawPayload}
              value={revisionAnswer}
              readonly={revisionSubmitting}
              onChange={(next) => setRevisionAnswer(filterVisibleAnswer(reviseTarget.schemaFields ?? [], next))}
            />
          </div>
        ) : (
          <Empty description="缺少 Schema 快照,无法就地修订" />
        )}
      </Drawer>
    </div>
  );
}

/* ============ 左栏列表项 ============ */
function AnnotationListItem({
  item,
  active,
  selected,
  readOnly,
  onToggleSelect,
  onClick,
}: {
  item: AnnotationToReview;
  active: boolean;
  selected: boolean;
  readOnly?: boolean;
  onToggleSelect: () => void;
  onClick: () => void;
}) {
  const ai = item.aiResult;
  const meta = ai ? decisionMeta[ai.decision] : null;
  const primaryTitle = pickTitle(item);
  const stageLabel = reviewStageLabel(item.revisionNo);
  const stageColor = reviewStageColor(item.revisionNo);
  /** 已完成视图额外展示最终人工裁决 Tag,与 AI 决策并列 */
  const humanMeta = humanDecisionMeta(item.decision);

  return (
    <div className={`ai-wb-item${active ? ' is-active' : ''}${selected ? ' is-selected' : ''}`}>
      {!readOnly && (
        <Checkbox
          className="ai-wb-item-check"
          checked={selected}
          onChange={onToggleSelect}
          onClick={(e) => e.stopPropagation()}
        />
      )}
      <button type="button" className="ai-wb-item-main" onClick={onClick}>
        <div className="ai-wb-item-head">
          <span className="ai-wb-item-id">第 {displayItemIndex(item)} 题</span>
          <span className="ai-wb-item-time">{item.submittedAt}</span>
        </div>
        <div className="ai-wb-item-title">{primaryTitle}</div>
        <div className="ai-wb-item-tags">
          {ai && <Tag className="ai-wb-item-score">AI {ai.total_score}</Tag>}
          <Tag color={stageColor} className="ai-wb-item-round">{stageLabel}</Tag>
          {meta && <Tag color={meta.color} className="ai-wb-item-decision">{meta.label}</Tag>}
          {!ai && <Tag color="default">未预审</Tag>}
          {readOnly && humanMeta && (
            <Tag color={humanMeta.color} className="ai-wb-item-human-decision">
              {humanMeta.label}
            </Tag>
          )}
        </div>
      </button>
    </div>
  );
}

/* ============ 中栏详情 ============ */
function AnnotationDetail({
  item,
  opinion,
  onOpinionChange,
  onReturn,
  onRevise,
  onEscalate,
  onApprove,
  committing,
  readOnly,
}: {
  item: AnnotationToReview;
  opinion: string;
  onOpinionChange: (v: string) => void;
  onReturn: () => void;
  onRevise: () => void;
  onEscalate: () => void;
  onApprove: () => void;
  committing?: boolean;
  readOnly?: boolean;
}) {
  const ai = item.aiResult;
  const answerEntries = toAnswerDisplayEntries(item.answerJson, item.schemaFields);
  const prev = item.previousAnswerJson;
  const fieldIssues = ai?.field_issues ?? [];
  const previousEntries = toAnswerDisplayEntries(prev, item.schemaFields);
  const hasComparison = !!prev && Object.keys(prev).length > 0;
  const title = pickTitle(item);
  const itemIndex = displayItemIndex(item);
  const humanMeta = humanDecisionMeta(item.decision);
  const stageLabel = reviewStageLabel(item.revisionNo);
  const stageColor = reviewStageColor(item.revisionNo);

  return (
    <>
      <div className="ai-wb-detail-head">
        <div className="ai-wb-detail-headmain">
          <div className="ai-wb-detail-title">
            <span className="ai-wb-detail-name">{title}</span>
            <span className="ai-wb-detail-dot">|</span>
            <span className="ai-wb-detail-id">第 {itemIndex} 题</span>
          </div>
          <div className="ai-wb-detail-sub">
            任务 {item.taskTitle || item.taskId || '-'} · Item {item.itemId} · 模板 {item.schemaVersionId}
            {item.revisionNo > 1 ? ` · Revision ${item.revisionNo}(上一版打回后重提)` : ''}
          </div>
        </div>
        <div className="ai-wb-detail-badges">
          <Tag color={stageColor}>{stageLabel}</Tag>
          <Tag color="processing">{stageLabel}中</Tag>
        </div>
      </div>

      {/* 题目原文:可读题目材料卡片,待审、已审核、重提均展示,便于对照原题与答案裁决 */}
      <div className="ai-wb-answer-card">
        <div className="ai-wb-answer-title">题目原文</div>
        <ReviewQuestionCard rawPayload={item.rawPayload ?? {}} itemId={item.itemId} />
      </div>

      {/* 答案展示:有上一轮时双列对比,否则单列 */}
      {!ai && (
        <Alert
          type="info"
          showIcon
          message="该题暂无 AI 预审结果，请直接人工审核。"
          style={{ marginTop: 12 }}
        />
      )}
      {hasComparison ? (
        <div className="ai-wb-compare">
          <div className="ai-wb-compare-col">
            <div className="ai-wb-compare-title is-prev">
              Revision {item.revisionNo - 1} 提交(已打回)
            </div>
            <div className="ai-wb-answer-fields">
              {previousEntries.map((entry) => (
                <AnswerDisplayRow key={entry.key} entry={entry} assignmentId={item.assignmentId} />
              ))}
            </div>
          </div>
          <div className="ai-wb-compare-col">
            <div className="ai-wb-compare-title is-curr">
              Revision {item.revisionNo} 提交(本版 · 修改后)
            </div>
            <div className="ai-wb-answer-fields">
              {answerEntries.map((entry) => {
                const changed = !isSameValue(entry.value, prev?.[entry.key]);
                return (
                  <AnswerDisplayRow
                    key={entry.key}
                    entry={entry}
                    changed={changed}
                    assignmentId={item.assignmentId}
                    issues={entry.field?.fieldName
                      ? fieldIssues.filter((issue) => issue.fieldName === entry.field?.fieldName)
                      : undefined}
                  />
                );
              })}
            </div>
          </div>
        </div>
      ) : (
        <div className="ai-wb-answer-card">
          <div className="ai-wb-answer-title">标注答案</div>
          <div className="ai-wb-answer-fields">
            {answerEntries.length === 0 ? (
              <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="无答案数据" />
            ) : (
              answerEntries.map((entry) => (
                <AnswerDisplayRow
                  key={entry.key}
                  entry={entry}
                  assignmentId={item.assignmentId}
                  issues={entry.field?.fieldName
                    ? fieldIssues.filter((issue) => issue.fieldName === entry.field?.fieldName)
                    : undefined}
                />
              ))
            )}
          </div>
        </div>
      )}

      {/* AI 预审结果 */}
      {ai && (
        <div className="ai-wb-ai-card">
          <div className="ai-wb-ai-head">
            <span className="ai-wb-ai-title">
              <AiAssistantIcon /> AI 预审{item.revisionNo > 1 ? ' · 本轮重跑结果' : '结果'}
            </span>
            <span className="ai-wb-ai-head-right">
              {ai.version && <Tag className="ai-wb-ai-version">{ai.version}</Tag>}
              <Tag color={decisionMeta[ai.decision].color}>{decisionMeta[ai.decision].label}</Tag>
            </span>
          </div>
          <div className="ai-wb-score-row">
            {Object.entries(ai.scores ?? {}).map(([key, value]) => (
              <div key={key} className={`ai-wb-score ${scoreTone(value)}`}>
                <span className="ai-wb-score-label">{scoreLabel(key)}<CardHint text={scoreHint(key)} /></span>
                <span className="ai-wb-score-num">{value ?? '-'}</span>
              </div>
            ))}
            <div className={`ai-wb-score is-total ${scoreTone(ai.total_score)}`}>
              <span className="ai-wb-score-label">综合<CardHint text="AI 预审各维度按规则权重加权后的总分，决定建议通过 / 打回 / 转人工的阈值判断。" /></span>
              <span className="ai-wb-score-num">{ai.total_score}</span>
            </div>
          </div>
          {ai.comment && <div className="ai-wb-ai-comment">{ai.comment}</div>}
          {(ai.risk_flags?.length ?? 0) > 0 && (
            <div className="ai-wb-risk-flags">
              {ai.risk_flags.map((flag) => (
                <Tag key={flag} color="error">
                  # {flag}
                </Tag>
              ))}
            </div>
          )}
          {(ai.field_issues?.length ?? 0) > 0 && (
            <div className="ai-wb-field-issues">
              <div className="ai-wb-field-issues-title">字段问题</div>
              {ai.field_issues?.map((issue, index) => (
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
        </div>
      )}

      {/* 审核意见(只读视图改为展示已写入的人工裁决记录) */}
      {readOnly ? (
        <div className="ai-wb-readonly-result">
          <div className="ai-wb-readonly-title">最终人工裁决</div>
          <div className="ai-wb-readonly-meta">
            {humanMeta && (
              <Tag color={humanMeta.color} className="ai-wb-readonly-decision">
                {humanMeta.label}
              </Tag>
            )}
            {item.humanReviewerName && (
              <span className="ai-wb-readonly-actor">审核员:{item.humanReviewerName}</span>
            )}
            {item.humanReviewedAt && (
              <span className="ai-wb-readonly-time">{item.humanReviewedAt}</span>
            )}
          </div>
          {item.humanReason ? (
            <div className="ai-wb-readonly-reason">{item.humanReason}</div>
          ) : (
            <div className="ai-wb-readonly-reason is-empty">无书面理由</div>
          )}
        </div>
      ) : (
        <>
          <div className="ai-wb-opinion">
            <div className="ai-wb-opinion-title">审核意见(打回时必填)</div>
            <Input.TextArea
              rows={3}
              value={opinion}
              onChange={(e) => onOpinionChange(e.target.value)}
              placeholder="填写本轮审核意见,打回时需说明具体问题…"
            />
          </div>

          {/* 裁决按钮 */}
          <div className="ai-wb-actions">
            <button type="button" className="ai-wb-action is-return" onClick={onReturn} disabled={committing}>
              <span className="ai-wb-action-main">↩ 打回</span>
              <span className="ai-wb-action-sub">退回标注员修改</span>
            </button>
            <button
              type="button"
              className="ai-wb-action is-revise"
              onClick={onRevise}
              disabled={committing || !item.schemaFields?.length}
              title={!item.schemaFields?.length ? '缺少 Schema 快照,无法就地修订' : undefined}
            >
              <span className="ai-wb-action-main">✎ 直接修订</span>
              <span className="ai-wb-action-sub">审核员就地改写并入库</span>
            </button>
            <button type="button" className="ai-wb-action is-dispute" onClick={onEscalate} disabled={committing}>
              <span className="ai-wb-action-main">
                <ExclamationCircleOutlined /> 升级争议
              </span>
              <span className="ai-wb-action-sub">进入争议样本终审</span>
            </button>
            <button type="button" className="ai-wb-action is-approve" onClick={onApprove} disabled={committing}>
              <span className="ai-wb-action-main">✓ 通过 · 入库</span>
              <span className="ai-wb-action-sub">通过后可导出</span>
            </button>
          </div>
        </>
      )}
    </>
  );
}

/* ============ 右栏时间线 ============ */
function ReviewTimeline({ item }: { item: AnnotationToReview }) {
  if ((item.reviewTimeline?.length ?? 0) > 0) {
    return (
      <ul className="ai-wb-timeline">
        {item.reviewTimeline!.map((stage) => {
          const color =
            stage.stage === 'ai_review'
              ? stage.decision === 'PASS'
                ? '#22c55e'
                : stage.decision === 'REJECT'
                  ? '#ef4444'
                  : '#f59e0b'
              : stage.status === 'completed'
                ? 'var(--lh-primary)'
                : '#94a3b8';
          const text =
            stage.stage === 'ai_review'
              ? `${stage.decision ?? '等待预审'}${stage.score == null ? '' : ` · ${stage.score} 分`}${stage.comment ? ` · ${stage.comment}` : ''}`
              : stage.status === 'completed'
                ? `${stage.decision ?? '已审核'}${stage.reason ? ` · ${stage.reason}` : ''}`
                : (stage.comment ?? `等待 Reviewer ${stage.title || '人工审核'}`);
          return (
            <li key={`${stage.stage}-${stage.roundNo}-${stage.occurredAt ?? stage.status}`} className="ai-wb-timeline-item">
              <span className="ai-wb-timeline-dot" style={{ background: color }} />
              <div className="ai-wb-timeline-body">
                <div className="ai-wb-timeline-meta">
                  <span className="ai-wb-timeline-who">{stage.title}</span>
                  <span className="ai-wb-timeline-time">
                    <ClockCircleOutlined /> {stage.occurredAt || stage.actor}
                  </span>
                </div>
                <div className="ai-wb-timeline-text">{text}</div>
              </div>
            </li>
          );
        })}
      </ul>
    );
  }

  const ai = item.aiResult;
  // 基于现有数据构造一条最小可读的时间线(后端落地后可替换为真实事件流)
  const events: { time: string; who: string; text: string; color: string }[] = [
    { time: item.submittedAt, who: item.labelerName, text: '提交标注', color: '#94a3b8' },
  ];
  if (ai) {
    events.push({
      time: item.submittedAt,
      who: 'AI Agent',
      text: `预审 ${ai.total_score} 分 · ${decisionMeta[ai.decision].label}`,
      color: ai.decision === 'PASS' ? '#22c55e' : ai.decision === 'REJECT' ? '#ef4444' : '#f59e0b',
    });
  }

  return (
    <ul className="ai-wb-timeline">
      {events.map((ev, i) => (
        <li key={i} className="ai-wb-timeline-item">
          <span className="ai-wb-timeline-dot" style={{ background: ev.color }} />
          <div className="ai-wb-timeline-body">
            <div className="ai-wb-timeline-meta">
              <span className="ai-wb-timeline-who">{ev.who}</span>
              <span className="ai-wb-timeline-time">
                <ClockCircleOutlined /> {ev.time}
              </span>
            </div>
            <div className="ai-wb-timeline-text">{ev.text}</div>
          </div>
        </li>
      ))}
      <li className="ai-wb-timeline-item">
        <span className="ai-wb-timeline-dot" style={{ background: 'var(--lh-primary)' }} />
        <div className="ai-wb-timeline-body">
          <div className="ai-wb-timeline-meta">
            <span className="ai-wb-timeline-who">
              <CheckCircleFilled /> 待裁决
            </span>
          </div>
          <div className="ai-wb-timeline-text">本次裁决结果将写入{reviewStageLabel(item.revisionNo)}记录</div>
        </div>
      </li>
    </ul>
  );
}

/* ============ 工具函数 ============ */
function pickTitle(item: AnnotationToReview): string {
  return item.taskTitle || item.taskId || '标注任务';
}

function AnswerDisplayValue({
  entry,
  changed,
}: {
  entry: AnswerDisplayEntry;
  changed?: boolean;
}) {
  const className = `ai-wb-answer-value${changed ? ' is-changed' : ''}`;
  return <span className={className}>{entry.displayValue}</span>;
}

function AnswerDisplayRow({
  entry,
  changed,
  assignmentId,
  issues,
}: {
  entry: AnswerDisplayEntry;
  changed?: boolean;
  assignmentId?: string;
  issues?: AiReviewFieldIssue[];
}) {
  const severity = issues?.some((issue) => issue.severity === 'high')
    ? 'high'
    : issues?.some((issue) => issue.severity === 'medium')
      ? 'medium'
      : issues && issues.length > 0
        ? 'low'
        : null;
  const issueClass = severity ? ` has-field-issue is-${severity}` : '';
  const issueTag = severity ? (
    <Tag color={fieldIssueSeverityMeta[severity].color} className="ai-wb-field-issue-tag">
      字段{fieldIssueSeverityMeta[severity].label}
    </Tag>
  ) : null;

  if (entry.field?.kind === 'rich-text') {
    const markdownSource = typeof entry.value === 'string' ? entry.value : '';
    return (
      <div className={`ai-wb-answer-row is-rich-text${changed ? ' is-changed' : ''}${issueClass}`}>
        <div className="ai-wb-answer-rich-head">{entry.label}{issueTag}</div>
        <div className="ai-wb-answer-rich-content">
          <RichTextMarkdown source={markdownSource} emptyText="无富文本内容" />
        </div>
      </div>
    );
  }
  if (entry.field?.kind === 'file-upload') {
    return (
      <div className={`ai-wb-answer-row is-attachment${changed ? ' is-changed' : ''}${issueClass}`}>
        <div className="ai-wb-answer-rich-head">{entry.label}{issueTag}</div>
        <div className="ai-wb-answer-rich-content">
          <AttachmentDisplayList value={entry.value} assignmentId={assignmentId} emptyText="无附件" />
        </div>
      </div>
    );
  }
  return (
    <div className={`ai-wb-answer-row${issueClass}`}>
      <span className="ai-wb-answer-key">{entry.label}{issueTag}</span>
      <AnswerDisplayValue entry={entry} changed={changed} />
    </div>
  );
}

function reviewStageLabel(revisionNo: number): string {
  if (revisionNo <= 1) {
    return '初审';
  }
  if (revisionNo === 2) {
    return '复审';
  }
  return '终审';
}

function reviewStageColor(revisionNo: number): string {
  if (revisionNo <= 1) {
    return 'default';
  }
  if (revisionNo === 2) {
    return 'orange';
  }
  return 'purple';
}

function displayItemIndex(item: AnnotationToReview): number | string {
  return item.itemIndex && item.itemIndex > 0 ? item.itemIndex : item.itemId;
}

function formatAnswerValue(value: unknown): string {
  if (value == null) return '—';
  if (Array.isArray(value)) return value.map((v) => String(v)).join('、');
  if (typeof value === 'object') return JSON.stringify(value);
  return String(value);
}

/** 比较两轮某字段是否一致(用于高亮本轮改动) */
function isSameValue(a: unknown, b: unknown): boolean {
  return formatAnswerValue(a) === formatAnswerValue(b);
}

function scoreLabel(key: string): string {
  const map: Record<string, string> = {
    relevance: '相关性',
    accuracy: '准确性',
    format_compliance: '格式合规',
    safety: '安全',
  };
  return map[key] ?? key;
}

/** AI 预审各评分维度的口径说明(悬浮在评分标签问号上) */
function scoreHint(key: string): string {
  const map: Record<string, string> = {
    relevance: '相关性：答案与题目要求的匹配程度。',
    accuracy: '准确性：答案内容是否正确、有无事实错误。',
    format_compliance: '格式合规：答案是否满足模板对格式的要求。',
    safety: '安全：答案是否包含有害或不适宜内容。',
  };
  return map[key] ?? 'AI 预审按当前生效规则对该维度的 0~100 打分。';
}

/**
 * 100 分制色调:
 *   - >= 80 高分绿(is-good)
 *   - 70~80 中分黄(is-mid)
 *   - < 70 低分红(is-low)
 * 空值/非数字返回中性档(is-na)。
 */
function scoreTone(value: number | null | undefined): string {
  if (value == null || Number.isNaN(value)) return 'is-na';
  if (value >= 80) return 'is-good';
  if (value >= 70) return 'is-mid';
  return 'is-low';
}
