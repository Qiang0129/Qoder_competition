import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowLeftOutlined,
  ArrowRightOutlined,
  CheckCircleFilled,
  CloseOutlined,
  CloudSyncOutlined,
  ExclamationCircleFilled,
  FlagOutlined,
  PictureOutlined,
  SaveOutlined,
} from '@ant-design/icons';
import {
  Alert,
  App as AntdApp,
  Breadcrumb,
  Button,
  Card,
  Checkbox,
  Drawer,
  Empty,
  Form,
  Input,
  Modal,
  Radio,
  Select,
  Space,
  Tag,
  Typography,
} from 'antd';
import { useLocation, useNavigate, useParams } from 'react-router-dom';

import { ApiError, getApiErrorMessage, getAuthToken } from '../../api/client';
import { labelerApi } from '../../api/labeler';
import {
  filterVisibleAnswer,
  LabelHubFormRenderer,
  RichTextEditor,
  normalizeAttachmentValue,
  resolveRuntimeRules,
  resolveSemanticType,
} from '../../modules/schema';
import LabelerAssistantPanel from './LabelerAssistantPanel';
import { mergeDraft, sameAnswerValues, snapshotDraft } from './assistantDraftGuard';
import { createAnswerDraftSaveRuntime, safeDeepClone } from './answerDraftSaveQueue';
import type { AnswerDraftSaveSnapshot } from './answerDraftSaveQueue';
import { checkAnswerCompletion, isAssignmentSubmissionProgress, isCurrentAnswerPageContext, isCurrentSavedDraft, submissionProgressPercent } from './answerCompletion';
import type { AnswerPageContext } from './answerCompletion';
import type { AssistantDraftChange, AssistantDraftSnapshot } from './assistantDraftGuard';
import type {
  AssignmentItem,
  AssignmentSubmissionProgress,
  BatchSubmitInvalidItem,
  LabelerItemHistory,
  ReportIssueCategory,
  ReportIssueRequest,
} from '../../types/labeler';

/**
 * Labeler 答题页(Renderer)。
 * 计划书 4.3:
 *   - 进入页面拉取 raw + Schema + 草稿(GET /assignments/{id}/item)
 *   - 字段渲染按 Schema 类型(text / single-choice / multi / tags / json / show-item)
 *   - 草稿自动保存(节流到 PUT /assignments/{id}/draft)
 *   - 提交时按必填 / maxLength 校验,通过则 POST /assignments/{id}/submit
 *   - 上一题/下一题/跳过 按钮支持 prev/next assignment 跳转
 *   - 打回项进入时显示上一轮 returnReason
 */

/** 草稿保存节流(连续输入字段:文本 / 富文本 / JSON);
 *  离散选择(单选 / 多选 / tags / file)走另一路立即保存 */
const DRAFT_TYPING_DEBOUNCE_MS = 400;

// 同一标签页离开再进入仍等待旧保存；会话校验在队列真正发出请求时同步执行。
const answerDraftSaveRuntime = createAnswerDraftSaveRuntime(getAuthToken, async (snapshot) => {
  await labelerApi.saveDraft(snapshot.assignmentId, snapshot.answer, snapshot.schemaDigest);
});

/** 分栏左侧宽度持久化:键名与默认值 */
const SPLIT_STORAGE_KEY = 'labelhub:answer:split-left-percent';
const DEFAULT_SPLIT_PERCENT = 42;
type LabelerAnswerNavKey = '/labeler' | '/labeler/my-tasks' | '/labeler/drafts' | '/labeler/returned';

const LABELER_ANSWER_NAV_KEYS: readonly LabelerAnswerNavKey[] = [
  '/labeler',
  '/labeler/my-tasks',
  '/labeler/drafts',
  '/labeler/returned',
];

const LABELER_RAW_PAYLOAD_HIDDEN_KEYS = new Set([
  'preferred',
  'annotatornote',
  'answerkey',
  'correctanswer',
  'expectedanswer',
  'referenceanswer',
  'goldanswer',
  'goldlabel',
  'groundtruth',
  'targetlabel',
  'labelanswer',
  'rationale',
  'explanation',
  'margin',
  'safetyflag',
]);

/** 读取上次保存的左侧分栏占比,非法或越界时回退默认值 */
function loadSplitPercent(): number {
  try {
    const raw = localStorage.getItem(SPLIT_STORAGE_KEY);
    if (raw) {
      const value = Number(raw);
      if (Number.isFinite(value) && value >= 25 && value <= 70) {
        return value;
      }
    }
  } catch {
    /* localStorage 不可用时忽略,使用默认值 */
  }
  return DEFAULT_SPLIT_PERCENT;
}

/** 保存当前左侧分栏占比 */
function saveSplitPercent(percent: number) {
  try {
    localStorage.setItem(SPLIT_STORAGE_KEY, String(Math.round(percent)));
  } catch {
    /* localStorage 不可用时静默失败 */
  }
}

function sanitizeLabelerRawPayload(payload: AssignmentItem['rawPayload']): AssignmentItem['rawPayload'] {
  return sanitizeRawPayloadValue(payload) as AssignmentItem['rawPayload'];
}

function sanitizeRawPayloadValue(value: unknown): unknown {
  if (Array.isArray(value)) {
    return value.map((item) => sanitizeRawPayloadValue(item));
  }
  if (value && typeof value === 'object') {
    return Object.fromEntries(
      Object.entries(value as Record<string, unknown>)
        .filter(([key]) => !shouldHideRawPayloadKey(key))
        .map(([key, nestedValue]) => [key, sanitizeRawPayloadValue(nestedValue)]),
    );
  }
  return value;
}

function shouldHideRawPayloadKey(key: string) {
  return LABELER_RAW_PAYLOAD_HIDDEN_KEYS.has(normalizeRawPayloadKey(key));
}

function normalizeRawPayloadKey(key: string) {
  return key.trim().toLowerCase().replace(/[^a-z0-9]/g, '');
}

function resolveLabelerAnswerNavKey(state: unknown): LabelerAnswerNavKey {
  if (!state || typeof state !== 'object') return '/labeler/my-tasks';
  const navKey = (state as { labelerNavKey?: unknown }).labelerNavKey;
  return LABELER_ANSWER_NAV_KEYS.includes(navKey as LabelerAnswerNavKey)
    ? (navKey as LabelerAnswerNavKey)
    : '/labeler/my-tasks';
}

export default function AnswerPage() {
  const { assignmentId } = useParams<{ assignmentId: string }>();
  const location = useLocation();
  const navigate = useNavigate();
  const { message } = AntdApp.useApp();
  const labelerNavKey = useMemo(() => resolveLabelerAnswerNavKey(location.state), [location.state]);
  const navigateToAnswer = useCallback(
    (targetAssignmentId: string, options?: { replace?: boolean; resumeDraft?: boolean }) => {
      const currentState = location.state && typeof location.state === 'object'
        ? (location.state as Record<string, unknown>)
        : {};
      const { resumePendingAssignmentId: _consumedPendingId, ...baseState } = currentState;
      navigate(`/labeler/answer/${targetAssignmentId}`, {
        replace: options?.replace,
        state: {
          ...baseState,
          assignmentId: targetAssignmentId,
          labelerNavKey,
          ...(options?.resumeDraft ? { resumePendingAssignmentId: targetAssignmentId } : {}),
        },
      });
    },
    [labelerNavKey, location.state, navigate],
  );

  const [item, setItem] = useState<AssignmentItem | null>(null);
  const [loading, setLoading] = useState(true);
  const [usingFallback, setUsingFallback] = useState(false);
  const [answer, setAnswer] = useState<Record<string, unknown>>({});
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [savingDraft, setSavingDraft] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [activeOperation, setActiveOperation] = useState<'submit' | 'complete' | 'navigate' | null>(null);
  const [submissionProgress, setSubmissionProgress] = useState<AssignmentSubmissionProgress | null>(null);
  const [progressLoading, setProgressLoading] = useState(true);
  const [progressError, setProgressError] = useState<string | null>(null);
  const [pendingLockNotice, setPendingLockNotice] = useState<string | null>(null);
  const [draftSavedAt, setDraftSavedAt] = useState<string | null>(null);
  const [dirty, setDirty] = useState(false);
  const [editCurrentSchema, setEditCurrentSchema] = useState(false);
  const [batchInvalidItems, setBatchInvalidItems] = useState<BatchSubmitInvalidItem[]>([]);
  // 左右卡片分栏:左侧占比(百分比),通过中间拖拽条调节,并持久化到 localStorage
  const [leftPercent, setLeftPercent] = useState(loadSplitPercent);
  const splitRef = useRef<HTMLDivElement | null>(null);
  /**
   * 超窄屏(<480px)答题页 Tab 切换(对齐用户选择 2C):
   *   - 'raw' 显示原题,'form' 显示作答表单,两者占满宽度;
   *   - 480~768px 走 CSS 上下堆叠(两个 pane 都显示),此状态不生效;
   *   - >768px 桌面端左右分栏,此状态不生效。
   */
  const [mobilePane, setMobilePane] = useState<'raw' | 'form'>('raw');

  /**
   * 最近一次值变更是否来自「离散字段」(单选 / 多选 / tags / file / select)。
   * 离散字段 onChange 即代表一次明确的"提交动作",可立即保存草稿;
   * 连续字段(文本/富文本/JSON)需要节流防抖,避免边输入边发请求。
   * 默认为 true(初次只有离散字段的题,首次变更也按 fast 路径处理)。
   */
  const lastChangeIsDiscreteRef = useRef<boolean>(true);

  /**
   * 报告问题抽屉状态:
   *   - reportOpen 控制 Drawer 显隐;
   *   - reportSubmitting 锁住提交按钮,避免重复发请求;
   *   - reportForm 用 antd Form 实例承载分类与描述字段,便于校验和重置。
   */
  const [reportOpen, setReportOpen] = useState(false);
  const [reportSubmitting, setReportSubmitting] = useState(false);
  const [reportForm] = Form.useForm<ReportIssueRequest>();

  // 用 ref 把答案与页面身份同步给异步回调，避免切题后继续读写旧页面。
  const answerRef = useRef(answer);
  const draftRevisionRef = useRef(0);
  const draftIdentityRef = useRef('');
  const itemRef = useRef<AssignmentItem | null>(null);
  const editableRef = useRef(false);
  const dirtyRef = useRef(false);
  const pageContextRef = useRef<AnswerPageContext>({ assignmentId, locationKey: location.key, version: 0 });
  const operationRef = useRef<{ operation: NonNullable<typeof activeOperation>; context: AnswerPageContext } | null>(null);
  const draftTimerRef = useRef<number | undefined>(undefined);
  const mountedRef = useRef(true);
  const progressRequestRef = useRef(0);
  const pendingSaveCountRef = useRef(new Map<AnswerPageContext, number>());
  const flushDraftRef = useRef<() => Promise<boolean>>(async () => true);
  const restoredPendingLocationRef = useRef<string | null>(null);
  const skipReloadAfterRestoreRef = useRef<{ assignmentId: string; locationKey: string } | null>(null);
  const routePendingRef = useRef<{ key: string; assignmentId: string } | null>(null);
  const currentLocationKeyRef = useRef<string | null>(null);
  if (pageContextRef.current.assignmentId !== assignmentId || pageContextRef.current.locationKey !== location.key) {
    pageContextRef.current = { assignmentId, locationKey: location.key, version: pageContextRef.current.version + 1 };
    operationRef.current = null;
  }
  if (currentLocationKeyRef.current !== location.key) {
    currentLocationKeyRef.current = location.key;
    const target = location.state && typeof location.state === 'object'
      ? (location.state as { resumePendingAssignmentId?: unknown }).resumePendingAssignmentId
      : undefined;
    routePendingRef.current = typeof target === 'string' && target === assignmentId
      ? { key: location.key, assignmentId: target }
      : null;
  }
  const draftQueue = useMemo(() => answerDraftSaveRuntime.createSource(), []);
  const isCurrentPageContext = useCallback((context: AnswerPageContext) => (
    isCurrentAnswerPageContext(context, pageContextRef.current, mountedRef.current) && draftQueue.isCurrentSession()
  ), [draftQueue]);

  useEffect(() => {
    // busy 状态属于发起操作的历史项，旧请求结束时不得影响另一题的新操作。
    setActiveOperation(null);
    setSubmitting(false);
    setSavingDraft((pendingSaveCountRef.current.get(pageContextRef.current) ?? 0) > 0);
    setReportSubmitting(false);
    setReportOpen(false);
  }, [assignmentId, location.key]);
  /**
   * 记录已经完成"自动定位到第一道未完成题"的任务 ID。
   * 同一任务只在首次进入时自动跳转,避免用户随后手动点上一题 / 进度点 / 已完成题
   * 又被反复弹回到未完成题,影响主动浏览。
   */
  const entryRedirectedTaskRef = useRef<string | null>(null);
  const canEdit = item ? item.editable ?? isEditableStatus(item.status) : false;
  const submittedSnapshotFields = item?.latestAnnotation?.schemaSnapshot?.fields;
  const showSubmittedSnapshot =
    !!item?.latestAnnotation && !editCurrentSchema && item.status === 'submitted';
  const renderFields = showSubmittedSnapshot && submittedSnapshotFields?.length
    ? submittedSnapshotFields
    : item?.fields ?? [];
  const operationBusy = activeOperation !== null;
  const renderReadonly = !canEdit || showSubmittedSnapshot || operationBusy;
  const activeSchemaDigest = showSubmittedSnapshot ? undefined : item?.schemaDigest;
  const renderFieldsRef = useRef(renderFields);
  renderFieldsRef.current = renderFields;
  const hasPendingRevision = !!item?.draft && !!item.latestAnnotation
    && !sameAnswerValues(item.draft.answerJson, item.latestAnnotation.answerJson);
  const invalidIndexes = useMemo(
    () => new Set(batchInvalidItems.map((invalidItem) => invalidItem.index)),
    [batchInvalidItems],
  );
  const currentInvalidItem = item
    ? batchInvalidItems.find((invalidItem) => invalidItem.index === item.position.index)
    : undefined;
  const isReturnedAssignment = item?.status === 'returned' && !!item.resubmitDeadline;
  const showReworkSubmit = isReturnedAssignment && canEdit;
  const safeRawPayload = useMemo(
    () => (item ? sanitizeLabelerRawPayload(item.rawPayload) : null),
    [item],
  );
  const rawAnswerFallback = useMemo(() => {
    const submittedAnswer = item?.latestAnnotation?.answerJson;
    if (!item || !submittedAnswer || typeof submittedAnswer !== 'object') {
      return null;
    }
    const currentFieldNames = new Set(
      renderFields
        .filter((field) => field.kind !== 'show-item' && field.fieldName)
        .map((field) => field.fieldName),
    );
    const hasUnmatchedAnswerKey = Object.keys(submittedAnswer).some(
      (key) => !currentFieldNames.has(key),
    );
    return hasUnmatchedAnswerKey ? submittedAnswer : null;
  }, [item, renderFields]);
  const draftIdentity = `${item?.assignmentId ?? ''}:${item?.itemId ?? ''}:${activeSchemaDigest ?? ''}`;
  if (answerRef.current !== answer || draftIdentityRef.current !== draftIdentity) draftRevisionRef.current++;
  draftIdentityRef.current = draftIdentity;
  answerRef.current = answer;
  itemRef.current = item;
  // 提交快照虽然允许“重新修改”，查看时本身不能写草稿，否则会抹掉隐藏的修改。
  editableRef.current = canEdit && !showSubmittedSnapshot;
  dirtyRef.current = dirty;

  const applyAssignmentItem = useCallback((data: AssignmentItem) => {
    const normalized: AssignmentItem = {
      ...data,
      status: data.status ?? (data.latestAnnotation ? 'submitted' : 'claimed'),
    };
    setItem(normalized);
    const pendingRoute = routePendingRef.current;
    const resumeDraft = pendingRoute?.assignmentId === normalized.assignmentId;
    if (resumeDraft) {
      routePendingRef.current = null;
      restoredPendingLocationRef.current = pendingRoute.key;
      entryRedirectedTaskRef.current = normalized.taskId;
      setMobilePane('form');
    }
    const mayEdit = normalized.editable ?? isEditableStatus(normalized.status);
    setEditCurrentSchema(resumeDraft && mayEdit);
    setPendingLockNotice(resumeDraft && !mayEdit
      ? `${lockReasonText(normalized.lockReason)} 仍有未提交内容，请联系 Owner 或 Reviewer 处理；也可通过“退出”离开。`
      : null);
    if (itemRef.current?.taskId && itemRef.current.taskId !== normalized.taskId) {
      setBatchInvalidItems([]);
    }
    // 可编辑时优先恢复草稿;已锁定时优先展示正式提交答案。
    const initial = resumeDraft && mayEdit
      ? normalized.draft?.answerJson ?? normalized.latestAnnotation?.answerJson ?? {}
      : normalized.latestAnnotation && normalized.status === 'submitted'
      ? normalized.latestAnnotation.answerJson
      : normalized.editable === false
        ? normalized.latestAnnotation?.answerJson ?? normalized.draft?.answerJson ?? {}
        : normalized.draft?.answerJson ?? normalized.latestAnnotation?.answerJson ?? {};
    answerRef.current = initial;
    itemRef.current = normalized;
    editableRef.current = false;
    draftRevisionRef.current++;
    setAnswer(initial);
    setDraftSavedAt(normalized.draft?.updatedAt ?? null);
    setDirty(false);
    dirtyRef.current = false;
  }, []);

  /** 待办恢复标记只消费一次，避免浏览器后退再次把历史查看页变成编辑页。 */
  useEffect(() => {
    if (restoredPendingLocationRef.current !== location.key) return;
    restoredPendingLocationRef.current = null;
    const currentState = location.state as Record<string, unknown>;
    const { resumePendingAssignmentId: _consumedPendingId, ...state } = currentState;
    if (assignmentId) skipReloadAfterRestoreRef.current = { assignmentId, locationKey: location.key };
    navigate(location.pathname, { replace: true, state });
  }, [assignmentId, item?.assignmentId, location.key, location.pathname, location.state, navigate]);

  const refreshSubmissionProgress = useCallback(async (taskId: string) => {
    const context = pageContextRef.current;
    const current = itemRef.current;
    if (!isCurrentPageContext(context) || !current || current.assignmentId !== context.assignmentId
      || current.taskId !== taskId) return;
    const requestId = ++progressRequestRef.current;
    setProgressLoading(true);
    setProgressError(null);
    try {
      const result = await labelerApi.getTaskAssignmentProgress(taskId);
      if (!isAssignmentSubmissionProgress(result, taskId)) {
        throw new Error('提交进度返回异常，请刷新后重试');
      }
      if (isCurrentPageContext(context) && requestId === progressRequestRef.current
        && itemRef.current?.taskId === taskId && !dirtyRef.current) {
        setSubmissionProgress(result);
      }
    } catch (error) {
      if (isCurrentPageContext(context) && requestId === progressRequestRef.current) {
        setSubmissionProgress(null);
        setProgressError(getApiErrorMessage(error, '提交进度读取失败，请稍后重试'));
      }
    } finally {
      if (isCurrentPageContext(context) && requestId === progressRequestRef.current) setProgressLoading(false);
    }
  }, [isCurrentPageContext]);

  useEffect(() => {
    setSubmissionProgress(null);
    setProgressError(null);
    if (item?.assignmentId === assignmentId && item?.taskId && !usingFallback) void refreshSubmissionProgress(item.taskId);
    else setProgressLoading(false);
  }, [assignmentId, item?.assignmentId, location.key, usingFallback, refreshSubmissionProgress]);

  /** 拉取题目 */
  useEffect(() => {
    if (!assignmentId) return;
    const skipReload = skipReloadAfterRestoreRef.current;
    skipReloadAfterRestoreRef.current = null;
    // 消费一次性恢复标记只更新历史项，不能重新 GET 后把刚恢复的修改切回正式快照。
    if (skipReload?.assignmentId === assignmentId && skipReload.locationKey !== location.key
      && itemRef.current?.assignmentId === assignmentId) return;
    let cancelled = false;
    const context = pageContextRef.current;
    const isCurrentLoad = () => !cancelled && isCurrentPageContext(context);
    setLoading(true);
    setErrors({});

    (async () => {
      try {
        // 新实例与旧实例的保存共享时序，必须先落完旧 PUT 再读取可恢复的最新草稿。
        await draftQueue.settle();
        if (!isCurrentLoad()) return;
        const data = await labelerApi.getAssignmentItem(assignmentId);
        if (!isCurrentLoad()) return;
        applyAssignmentItem(data);
        setUsingFallback(false);
      } catch (error) {
        if (!isCurrentLoad()) return;
        if (error instanceof ApiError) {
          message.error(getApiErrorMessage(error, '加载题目失败'));
          setItem(null);
          setUsingFallback(false);
          return;
        }
        try {
          const res = await fetch('/sample-datasets/labeler-assignment.json');
          if (!isCurrentLoad()) return;
          const data = (await res.json()) as AssignmentItem;
          if (!isCurrentLoad()) return;
          applyAssignmentItem({ ...data, assignmentId });
          setUsingFallback(true);
        } catch {
          if (isCurrentLoad()) message.error('加载题目失败');
        }
      } finally {
        if (isCurrentLoad()) setLoading(false);
      }
    })();

    return () => {
      cancelled = true;
    };
  }, [applyAssignmentItem, assignmentId, draftQueue, isCurrentPageContext, location.key]);

  /**
   * 自动定位到第一道未完成题:
   *   - 仅在用户进入某任务的"第一道题"(无 prevAssignmentId)且当前题已完成时触发;
   *   - 在该任务的 `position.assignmentIds` 顺序中找到第一个 `empty / incomplete` 的题,
   *     用 `navigate(replace=true)` 静默跳过去,history 不会留痕,后退按钮行为不变;
   *   - 同一任务只跳一次:用 `entryRedirectedTaskRef` 记忆,避免用户主动点回首题或进度点又被弹走。
   *
   * 不重定位的场景:
   *   - 用户从「下一题/上一题/进度点」跳转到的题(必然有 prev 或 next),保持主动浏览意图;
   *   - 当前题尚未完成(empty / incomplete),用户就是要做这道题;
   *   - 该任务全部题都已完成,留在第一题作为"已完成回顾"入口;
   *   - 拉题失败 / 任务无 statuses 数据时静默跳过。
   */
  useEffect(() => {
    if (!item) return;
    if (!item.taskId) return;
    if (entryRedirectedTaskRef.current === item.taskId) return;
    if (showReworkSubmit) {
      entryRedirectedTaskRef.current = item.taskId;
      return;
    }
    // 只在该任务"第一题入口"做重定位,中途页面不再主动弹走用户
    if (item.position.prevAssignmentId) {
      entryRedirectedTaskRef.current = item.taskId;
      return;
    }
    const statuses = item.position.statuses;
    const ids = item.position.assignmentIds;
    if (!statuses || !ids || statuses.length !== ids.length) {
      entryRedirectedTaskRef.current = item.taskId;
      return;
    }
    const currentIdx = item.position.index - 1;
    const currentStatus = statuses[currentIdx];
    // 当前题未完成(empty / incomplete)说明用户就是要做这道,直接放行
    if (currentStatus !== 'completed') {
      entryRedirectedTaskRef.current = item.taskId;
      return;
    }
    // 在整批 statuses 顺序里找第一个未完成题,优先 empty(从未答),其次 incomplete(草稿不完整)
    const firstEmpty = statuses.indexOf('empty');
    const firstIncomplete = statuses.indexOf('incomplete');
    let target = -1;
    if (firstEmpty >= 0 && firstIncomplete >= 0) {
      target = Math.min(firstEmpty, firstIncomplete);
    } else if (firstEmpty >= 0) {
      target = firstEmpty;
    } else if (firstIncomplete >= 0) {
      target = firstIncomplete;
    }
    // 全部已完成 / 找不到目标 / 目标恰好就是当前题,无需跳转
    if (target < 0 || ids[target] === item.assignmentId) {
      entryRedirectedTaskRef.current = item.taskId;
      return;
    }
    entryRedirectedTaskRef.current = item.taskId;
    navigateToAnswer(ids[target], { replace: true });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [item?.taskId, item?.assignmentId, item?.position.statuses]);

  const cancelDraftTimer = useCallback(() => {
    if (draftTimerRef.current !== undefined) {
      window.clearTimeout(draftTimerRef.current);
      draftTimerRef.current = undefined;
    }
  }, []);

  /** 所有保存共用单条队列；只有当前身份的最新修订成功，才能清除待保存标记。 */
  const saveCurrentDraft = useCallback(async () => {
    cancelDraftTimer();
    const context = pageContextRef.current;
    const current = itemRef.current;
    if (!current || current.assignmentId !== context.assignmentId) return false;
    const snapshot: AnswerDraftSaveSnapshot | null = editableRef.current && dirtyRef.current
      ? {
          assignmentId: current.assignmentId,
          itemId: current.itemId,
          schemaDigest: current.schemaDigest,
          revision: draftRevisionRef.current,
          answer: filterVisibleAnswer(renderFieldsRef.current, answerRef.current),
        }
      : null;
    const saveCounts = pendingSaveCountRef.current;
    saveCounts.set(context, (saveCounts.get(context) ?? 0) + 1);
    if (isCurrentPageContext(context)) setSavingDraft(true);
    try {
      if (snapshot) await draftQueue.enqueue(snapshot);
      await draftQueue.drain(current);
      if (!isCurrentPageContext(context)) return false;
      if (snapshot && itemRef.current
        && isCurrentSavedDraft(snapshot, {
          assignmentId: itemRef.current.assignmentId,
          itemId: itemRef.current.itemId,
          schemaDigest: itemRef.current.schemaDigest,
          revision: draftRevisionRef.current,
        })) {
        const updatedAt = new Date().toISOString();
        const updated = { ...itemRef.current, draft: { answerJson: safeDeepClone(snapshot.answer), updatedAt } };
        itemRef.current = updated;
        dirtyRef.current = false;
        setItem(updated);
        setDraftSavedAt(new Date(updatedAt).toLocaleTimeString());
        setDirty(false);
        void refreshSubmissionProgress(updated.taskId);
      }
      if (dirtyRef.current) {
        // 保存期间又有修改时，调用方必须再次等待最新值；不能带着未落库内容跳转。
        if (!editableRef.current) throw new Error('当前修改尚未保存，题目已锁定，请联系 Owner 或 Reviewer 处理');
        return false;
      }
      return true;
    } catch (error) {
      if (isCurrentPageContext(context) && itemRef.current?.assignmentId === current.assignmentId
        && itemRef.current.itemId === current.itemId && itemRef.current.schemaDigest === current.schemaDigest) {
        message.error(getApiErrorMessage(error, '保存草稿失败，请重试后再继续'));
        setSubmissionProgress(null);
        setProgressLoading(false);
        setProgressError('草稿尚未保存，提交进度暂不可确认');
        const lockCodes = new Set(['ASSIGNMENT_NOT_EDITABLE', 'ASSIGNMENT_VOIDED', 'TASK_DELETED',
          'TASK_EXPIRED', 'TASK_NOT_PUBLISHED', 'RETURN_REWORK_EXPIRED', 'SCHEMA_WITHDRAWN']);
        if (error instanceof ApiError && error.code && lockCodes.has(error.code)) {
          editableRef.current = false;
          setItem((previous) => previous && current && previous.assignmentId === current.assignmentId
            ? { ...previous, editable: false, lockReason: error.code }
            : previous);
        }
      }
      return false;
    } finally {
      const remaining = (saveCounts.get(context) ?? 1) - 1;
      if (remaining > 0) saveCounts.set(context, remaining);
      else saveCounts.delete(context);
      if (isCurrentPageContext(context)) setSavingDraft(remaining > 0);
    }
  }, [cancelDraftTimer, draftQueue, isCurrentPageContext, message, refreshSubmissionProgress]);
  flushDraftRef.current = saveCurrentDraft;

  /** 输入只负责标记新修订；自动保存与离开操作在同一队列中消费它。 */
  function markDraftChanged(next: Record<string, unknown>, revision = draftRevisionRef.current + 1) {
    answerRef.current = next;
    draftRevisionRef.current = revision;
    dirtyRef.current = true;
    progressRequestRef.current++;
    setAnswer(next);
    setDirty(true);
    setSubmissionProgress(null);
    setProgressLoading(true);
    setProgressError(null);
  }

  useEffect(() => {
    if (!assignmentId || item?.assignmentId !== assignmentId || !editableRef.current || !dirty || operationRef.current) return;
    const delay = lastChangeIsDiscreteRef.current ? 0 : DRAFT_TYPING_DEBOUNCE_MS;
    draftTimerRef.current = window.setTimeout(() => {
      draftTimerRef.current = undefined;
      void saveCurrentDraft();
    }, delay);
    return cancelDraftTimer;
  }, [answer, assignmentId, canEdit, dirty, item?.assignmentId, cancelDraftTimer, saveCurrentDraft]);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      cancelDraftTimer();
      // 外部导航卸载时仍复用队列，不能另发并行 PUT 覆盖正在保存的修订。
      if (dirtyRef.current && editableRef.current) void flushDraftRef.current();
    };
  }, [cancelDraftTimer]);

  function beginOperation(operation: Exclude<typeof activeOperation, null>) {
    const context = pageContextRef.current;
    if (operationRef.current || !isCurrentPageContext(context)
      || itemRef.current?.assignmentId !== context.assignmentId) return null;
    operationRef.current = { operation, context };
    setActiveOperation(operation);
    cancelDraftTimer();
    return context;
  }

  function endOperation(context: AnswerPageContext) {
    if (!isCurrentPageContext(context) || operationRef.current?.context !== context) return;
    operationRef.current = null;
    setActiveOperation(null);
  }

  function updateField(fieldName: string, value: unknown) {
    if (!editableRef.current || operationRef.current) return;
    markDraftChanged({ ...answerRef.current, [fieldName]: value });
    // 编辑后清掉该字段的旧报错
    setErrors((prev) => {
      if (!prev[fieldName]) return prev;
      const next = { ...prev };
      delete next[fieldName];
      return next;
    });
  }

  /** 校验:必填 + maxLength + JSON 解析 */
  function restoreCurrentDraft(current: AssignmentItem) {
    setEditCurrentSchema(true);
    answerRef.current = current.draft?.answerJson ?? current.latestAnnotation?.answerJson ?? {};
    draftRevisionRef.current++;
    setAnswer(answerRef.current);
    setDirty(false);
    dirtyRef.current = false;
    editableRef.current = true;
    setErrors({});
    setMobilePane('form');
  }

  function handleEditCurrentSchema() {
    if (!item || !canEdit || operationRef.current) return;
    restoreCurrentDraft(item);
  }

  function validate(): boolean {
    const next = collectValidationErrors();
    setErrors(next);
    return Object.keys(next).length === 0;
  }

  function collectValidationErrors(): Record<string, string> {
    if (!item) return {};
    const next: Record<string, string> = {};
    const runtimeRules = resolveRuntimeRules(renderFields, answer);
    renderFields.forEach((field) => {
      const semanticType = resolveSemanticType(field);
      if (semanticType === 'display' || semanticType === 'layout') return;
      if (runtimeRules.visible[field.fieldName] === false) return;
      const value = answer[field.fieldName];
      if (runtimeRules.required[field.fieldName]) {
        const empty =
          value === undefined ||
          value === null ||
          value === '' ||
          (Array.isArray(value) && value.length === 0);
        if (empty) {
          next[field.fieldName] = `${field.label} 必填`;
          return;
        }
      }
      if (
        field.maxLength &&
        typeof value === 'string' &&
        value.length > field.maxLength
      ) {
        next[field.fieldName] = `不能超过 ${field.maxLength} 字符`;
      }
      if (semanticType === 'json' && typeof value === 'string' && value.trim()) {
        try {
          JSON.parse(value);
        } catch {
          next[field.fieldName] = 'JSON 格式不合法';
        }
      }
      if (semanticType === 'file' && value !== undefined && value !== null && value !== '') {
        const { attachments, legacyText } = normalizeAttachmentValue(value);
        if (legacyText || !Array.isArray(value)) {
          next[field.fieldName] = '请上传文件或图片';
        } else if (attachments.length > 5) {
          next[field.fieldName] = '每个字段最多上传 5 个附件';
        }
      }
    });
    return next;
  }

  async function handleSubmit() {
    if (!item || operationRef.current) return;
    if (!canEdit) {
      message.info('当前题目已锁定，只能查看答案。');
      return;
    }
    if (showSubmittedSnapshot) {
      message.info('请先点击“重新修改”，再提交修改后的答案。');
      return;
    }
    const context = beginOperation('submit');
    if (!context) return;
    setSubmitting(true);
    let sent = false;
    try {
      const currentErrors = collectValidationErrors();
      setErrors(currentErrors);
      markCurrentValidation(Object.keys(currentErrors).length === 0, currentErrors);
      if (!await saveCurrentDraft()) return;
      if (!isCurrentPageContext(context)) return;
      if (Object.keys(currentErrors).length > 0) {
        message.warning('当前题还有未完成项，请修正后再提交审核。');
        return;
      }
      const annotation = await labelerApi.submitAnnotation(item.assignmentId, {
        schemaVersionId: item.schemaVersionId,
        schemaDigest: item.schemaDigest,
        answerJson: filterVisibleAnswer(renderFields, answerRef.current),
      });
      sent = true;
      if (!isCurrentPageContext(context)) return;
      // 先更新本地正式快照，后续详情刷新失败也不能把已经送审的答案误当作未提交。
      applyAssignmentItem({ ...item, status: 'submitted', draft: undefined, latestAnnotation: annotation });
      setBatchInvalidItems([]);
      message.success(showReworkSubmit ? '返修已提交，等待 AI 预审与人工审核' : '当前题已提交审核');
      await refreshSubmissionProgress(item.taskId);
      if (!isCurrentPageContext(context)) return;
      if (item.position.nextAssignmentId) {
        navigateToAnswer(item.position.nextAssignmentId);
      } else {
        const refreshed = await labelerApi.getAssignmentItem(item.assignmentId);
        if (!isCurrentPageContext(context)) return;
        applyAssignmentItem(refreshed);
        setUsingFallback(false);
        await refreshSubmissionProgress(refreshed.taskId);
      }
    } catch (error) {
      if (!isCurrentPageContext(context)) return;
      if (sent) {
        message.warning('答案已提交，页面刷新失败，请刷新页面确认最新状态。');
      } else {
        const invalidItems = getBatchInvalidItems(error);
        if (invalidItems.length > 0) {
          setBatchInvalidItems(invalidItems);
          const firstInvalid = invalidItems[0];
          message.error(firstInvalid.reason || getSubmitErrorMessage(error));
          if (firstInvalid.assignmentId && firstInvalid.assignmentId !== item.assignmentId) {
            navigateToAnswer(firstInvalid.assignmentId);
          }
        } else message.error(getSubmitErrorMessage(error));
      }
    } finally {
      if (isCurrentPageContext(context)) setSubmitting(false);
      endOperation(context);
    }
  }

  async function handleSkip() {
    if (!item?.position.nextAssignmentId) return;
    const context = beginOperation('navigate');
    if (!context) return;
    try {
      let valid = true;
      if (editableRef.current) {
        const currentErrors = collectValidationErrors();
        valid = Object.keys(currentErrors).length === 0;
        setErrors(currentErrors);
        markCurrentValidation(valid, currentErrors);
      }
      if (!await saveCurrentDraft()) return;
      if (!isCurrentPageContext(context)) return;
      if (!valid) message.warning('当前题还有未完成项，已保存草稿，可稍后回来修正。');
      navigateToAnswer(item.position.nextAssignmentId);
    } finally {
      endOperation(context);
    }
  }

  async function handlePrev() {
    if (!item?.position.prevAssignmentId) return;
    const context = beginOperation('navigate');
    if (!context) return;
    try {
      if (!await saveCurrentDraft()) return;
      if (!isCurrentPageContext(context)) return;
      navigateToAnswer(item.position.prevAssignmentId);
    } finally {
      endOperation(context);
    }
  }

  /** 切题前只冲刷真实编辑；查看提交快照不会把旧答案覆盖到修改草稿。 */
  async function handleJump(targetAssignmentId: string) {
    if (!item || targetAssignmentId === item.assignmentId) return;
    const context = beginOperation('navigate');
    if (!context) return;
    try {
      if (!await saveCurrentDraft()) return;
      if (!isCurrentPageContext(context)) return;
      navigateToAnswer(targetAssignmentId);
    } finally {
      endOperation(context);
    }
  }

  async function handleComplete() {
    if (!item) return;
    const context = beginOperation('complete');
    if (!context) return;
    try {
      if (usingFallback) throw new Error('当前为演示数据，无法确认真实提交状态，请恢复连接后重试。');
      const progress = await checkAnswerCompletion(item.taskId, saveCurrentDraft, labelerApi.getTaskAssignmentProgress);
      if (!progress) return;
      if (!isCurrentPageContext(context)) return;
      progressRequestRef.current++;
      setSubmissionProgress(progress);
      setProgressLoading(false);
      setProgressError(null);
      if (progress.pendingCount > 0) {
        message.warning(`还有 ${progress.pendingCount} 题未提交或修改后未重新提交`);
        if (progress.firstPendingAssignmentId === item.assignmentId) {
          entryRedirectedTaskRef.current = item.taskId;
          setMobilePane('form');
          if (canEdit) restoreCurrentDraft(itemRef.current ?? item);
          else setPendingLockNotice(`${lockReasonText(item.lockReason)} 仍有未提交内容，请联系 Owner 或 Reviewer 处理；也可通过“退出”离开。`);
        } else if (progress.firstPendingAssignmentId) {
          navigateToAnswer(progress.firstPendingAssignmentId, { resumeDraft: true });
        }
        return;
      }
      message.success('当前已领取题目均已提交');
      navigate('/labeler/my-tasks');
    } catch (error) {
      if (!isCurrentPageContext(context)) return;
      setSubmissionProgress(null);
      setProgressLoading(false);
      setProgressError(getApiErrorMessage(error, '完成检查失败，请重试'));
      message.error(getApiErrorMessage(error, '完成检查失败，请重试'));
    } finally {
      endOperation(context);
    }
  }

  function markCurrentValidation(valid: boolean, fieldErrors: Record<string, string>) {
    if (!item) return;
    setBatchInvalidItems((prev) => {
      const next = prev.filter((invalidItem) => invalidItem.index !== item.position.index);
      if (valid) {
        return next;
      }
      return [
        ...next,
        {
          assignmentId: item.assignmentId,
          itemId: item.itemId,
          index: item.position.index,
          reason: '当前题还有未完成项',
          fieldErrors,
        },
      ];
    });
  }

  function handleClose() {
    const openedContext = pageContextRef.current;
    if (operationRef.current || !isCurrentPageContext(openedContext)) return;
    if (!editableRef.current) {
      // 已锁定题的修改只能由管理员处理；退出始终可用，且不覆盖服务端草稿。
      navigate('/labeler/my-tasks');
      return;
    }
    Modal.confirm({
      title: '退出答题？',
      content: '退出前会保存当前修改；尚未提交的答案可在“草稿箱”继续作答。',
      okText: '保存并退出',
      cancelText: '继续答题',
      onOk: async () => {
        if (!isCurrentPageContext(openedContext)) return;
        const context = beginOperation('navigate');
        if (!context) return;
        try {
          const saved = await saveCurrentDraft();
          if (!isCurrentPageContext(context)) return;
          if (!saved) throw new Error('草稿保存失败，已保留当前页面');
          navigate('/labeler/my-tasks');
        } finally {
          endOperation(context);
        }
      },
    });
  }

  /** 打开「报告问题」Drawer:重置表单并展示当前 assignment 信息 */
  function openReportDialog() {
    if (!item || operationRef.current) return;
    reportForm.resetFields();
    reportForm.setFieldsValue({ category: 'data_error', description: '' });
    setReportOpen(true);
  }

  /**
   * 提交「报告问题」:
   *   - 校验通过后 POST /assignments/{id}/issues,后端落库 issues + audit_logs;
   *   - 接口失败时保留抽屉,展示真实错误,不再做演示成功兜底。
   */
  async function submitReport() {
    if (!item || operationRef.current) return;
    const context = pageContextRef.current;
    if (!isCurrentPageContext(context) || item.assignmentId !== context.assignmentId) return;
    let values: ReportIssueRequest;
    try {
      values = await reportForm.validateFields();
    } catch {
      return;
    }
    if (!isCurrentPageContext(context)) return;
    setReportSubmitting(true);
    try {
      await labelerApi.reportIssue(item.assignmentId, {
        category: values.category,
        description: values.description.trim(),
      });
      if (!isCurrentPageContext(context)) return;
      message.success('问题已上报,Owner 将尽快处理');
      setReportOpen(false);
    } catch (error) {
      if (isCurrentPageContext(context)) message.error(getApiErrorMessage(error, '上报失败,请稍后重试'));
    } finally {
      if (isCurrentPageContext(context)) setReportSubmitting(false);
    }
  }

  /** 拖拽中间分隔条调节左右卡片宽度,限制在 25%~70% 之间 */
  function handleSplitDrag(startEvent: React.MouseEvent) {
    startEvent.preventDefault();
    const container = splitRef.current;
    if (!container) return;
    const rect = container.getBoundingClientRect();

    const onMove = (event: MouseEvent) => {
      const ratio = ((event.clientX - rect.left) / rect.width) * 100;
      setLeftPercent(Math.min(70, Math.max(25, ratio)));
    };
    const onUp = () => {
      document.removeEventListener('mousemove', onMove);
      document.removeEventListener('mouseup', onUp);
      document.body.style.cursor = '';
      document.body.style.userSelect = '';
      // 拖拽结束后持久化当前宽度,下次进入答题页沿用
      setLeftPercent((current) => {
        saveSplitPercent(current);
        return current;
      });
    };
    document.addEventListener('mousemove', onMove);
    document.addEventListener('mouseup', onUp);
    document.body.style.cursor = 'col-resize';
    document.body.style.userSelect = 'none';
  }

  if (loading) {
    return (
      <Card>
        <div className="market-loading">加载题目...</div>
      </Card>
    );
  }

  if (!item) {
    return (
      <Card>
        <Empty description="题目不存在或已被回收" />
      </Card>
    );
  }

  const visibleProgress = submissionProgress?.taskId === item.taskId
    && !progressLoading && !savingDraft && !dirty
    ? submissionProgress
    : null;
  const progressPct = visibleProgress ? submissionProgressPercent(visibleProgress) : null;
  const progressText = visibleProgress
    ? `提交进度 ${visibleProgress.submittedCount}/${visibleProgress.total} · ${progressPct}%`
    : progressLoading || savingDraft || dirty ? '提交进度同步中…' : '提交进度 —';
  const statusLabel = assignmentStatusText(item.status);
  const submitReviewText =
    showReworkSubmit || item.status === 'submitted' ? '重新提交审核' : '提交审核';

  return (
    <Space direction="vertical" size="large" className="page-stack answer-page">
      {/* 顶部:面包屑 + 进度 + 操作 */}
      <div className="answer-topbar">
        <Space size={12} wrap>
          <Button icon={<CloseOutlined />} onClick={handleClose} disabled={operationBusy}>
            退出
          </Button>
          <Breadcrumb
            items={[
              { title: '我的任务' },
              { title: <span>{item.taskTitle}</span> },
              {
                title: (
                  <span>
                    第 {item.position.index} / {item.position.total} 题
                  </span>
                ),
              },
            ]}
          />
          {usingFallback && <Tag color="gold">演示模式</Tag>}
          <Tag color={canEdit ? 'processing' : 'blue'}>{statusLabel}</Tag>
        </Space>

        {/* 中间留白处:分段圆点进度条,点击任意题跳转 */}
        <SegmentedProgress
          index={item.position.index}
          total={item.position.total}
          percent={progressPct}
          progressText={progressText}
          progressTitle={progressError ?? '圆点表示填写完整度，百分比表示正式提交完成度；修改后尚未重新提交的题目不计为完成。'}
          disabled={operationBusy}
          invalidIndexes={invalidIndexes}
          assignmentIds={item.position.assignmentIds}
          statuses={item.position.statuses}
          onJump={handleJump}
        />

        <Space size={12} wrap>
          <span className="answer-draft-tip">
            {!canEdit ? (
              <>
                <CheckCircleFilled style={{ color: 'var(--lh-primary)' }} /> 已锁定,当前为查看模式
              </>
            ) : savingDraft ? (
              <>
                <CloudSyncOutlined spin /> 草稿保存中...
              </>
            ) : draftSavedAt ? (
              <>
                <CheckCircleFilled style={{ color: '#22c55e' }} /> 已保存于 {draftSavedAt}
              </>
            ) : item.status === 'submitted' ? (
              <>
                <SaveOutlined /> 截止前可修改,编辑后将自动保存
              </>
            ) : (
              <>
                <SaveOutlined /> 编辑后将自动保存
              </>
            )}
          </span>
          {/* 报告问题:在草稿状态右侧,题目数据 / 模板异常时主动上报给 Owner。
              查看模式下隐藏,避免对已锁定题做无效报告。 */}
          {canEdit && (
            <Button
              size="middle"
              icon={<FlagOutlined />}
              onClick={openReportDialog}
              className="answer-report-btn"
              disabled={operationBusy}
            >
              报告问题
            </Button>
          )}
          {showSubmittedSnapshot && (
            <Button
              type="primary"
              disabled={!canEdit || operationBusy}
              onClick={handleEditCurrentSchema}
            >
              {canEdit ? '重新修改' : '已锁定'}
            </Button>
          )}
        </Space>
      </div>

      {pendingLockNotice ? (
        <Alert type="warning" showIcon message="仍有未提交内容，暂不能完成标注" description={pendingLockNotice} />
      ) : hasPendingRevision ? (
        <Alert
          type="info"
          showIcon
          message="修改已保存，尚未重新提交审核"
          description={canEdit
            ? '正式审核仍使用上次提交的答案，请重新提交修改后再完成标注。'
            : '该题已锁定，未提交的修改尚未生效。请联系 Owner 或 Reviewer 处理；也可通过“退出”离开。'}
        />
      ) : null}

      {currentInvalidItem && (
        <Alert
          type="error"
          showIcon
          message={`第 ${currentInvalidItem.index} 题尚未完成`}
          description={currentInvalidItem.reason || '请修正红色提示字段后再最终提交。'}
        />
      )}

      {/* 打回原因 */}
      {item.returnReason && (
        <Alert
          type="warning"
          showIcon
          icon={<ExclamationCircleFilled />}
          message="该条目曾被打回,以下是上一轮审核意见"
          description={item.returnReason}
        />
      )}

      {item.status === 'returned' && item.resubmitDeadline ? (
        <Alert
          type={canEdit ? 'info' : 'warning'}
          showIcon
          message={canEdit ? '人工审核打回返修中' : '返修已锁定'}
          description={
            canEdit
              ? `请在 ${item.resubmitDeadline} 前完成修改并重新提交。`
              : lockReasonText(item.lockReason)
          }
        />
      ) : null}

      <div className={`answer-split answer-split-mobile-${mobilePane}`} ref={splitRef}>
        {/* 超窄屏(<480px)Tab 切换条:在原题/作答间切换,仅移动端 CSS 显示 */}
        <div className="answer-mobile-tabs" role="tablist">
          <button
            type="button"
            role="tab"
            aria-selected={mobilePane === 'raw'}
            className={`answer-mobile-tab${mobilePane === 'raw' ? ' is-active' : ''}`}
            onClick={() => setMobilePane('raw')}
          >
            原题
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={mobilePane === 'form'}
            className={`answer-mobile-tab${mobilePane === 'form' ? ' is-active' : ''}`}
            onClick={() => setMobilePane('form')}
          >
            作答
          </button>
        </div>

        {/* 左:原题数据 */}
        <div className="answer-split-pane answer-split-pane-raw" style={{ width: `${leftPercent}%` }}>
          <div className="answer-raw-stack">
            <Card
              title={<RawPayloadTitle payload={safeRawPayload ?? item.rawPayload} />}
              className="answer-section answer-raw-card"
            >
              <RawPayloadView payload={safeRawPayload ?? item.rawPayload} />
            </Card>
            <LabelerAnswerInsights item={item} />
          </div>
        </div>

        {/* 中间可拖拽分隔条 */}
        <div
          className="answer-split-handle"
          role="separator"
          aria-orientation="vertical"
          onMouseDown={handleSplitDrag}
        >
          <span className="answer-split-handle-bar" />
        </div>

        {/* 右:Schema 渲染表单 */}
        <div className="answer-split-pane answer-split-pane-form" style={{ width: `${100 - leftPercent}%` }}>
          <Card
            title={
              <Space>
                <span>请填写</span>
                <Tag>Schema {item.schemaVersionId}</Tag>
              </Space>
            }
            className="answer-section answer-form-card"
          >
            <div className="answer-form-content">
              <Space direction="vertical" size={20} style={{ width: '100%' }}>
                {/* Formily 会保留字段的禁用状态；权限切换时重建表单，并从受控答案恢复当前值。 */}
                <LabelHubFormRenderer
                  key={JSON.stringify([item.assignmentId, activeSchemaDigest ?? null, renderReadonly])}
                  schema={renderFields}
                  tabs={item.tabs}
                  rawPayload={safeRawPayload ?? item.rawPayload}
                  value={answer}
                  readonly={renderReadonly}
                  assignmentId={item.assignmentId}
                  previewMode={false}
                  onChange={(next) => {
                    if (!editableRef.current || operationRef.current) return;
                    const nextAnswer = filterVisibleAnswer(renderFields, next);
                    // diff 出本次变更的字段名,根据 semanticType 决定走"立即保存"还是"节流保存"。
                    // 离散字段(单选 / 多选 / tags / file)→ 立即保存(0ms);
                    // 连续字段(text / json / display)→ 400ms 节流保存。
                    lastChangeIsDiscreteRef.current = isDiscreteFieldChange(
                      renderFields,
                      answer,
                      nextAnswer,
                    );
                    markDraftChanged(nextAnswer);
                    setErrors({});
                  }}
                />
                {rawAnswerFallback ? (
                  <Alert
                    type="warning"
                    showIcon
                    message="当前模板字段与已提交答案不完全匹配"
                    description={
                      <pre className="answer-json">
                        {JSON.stringify(rawAnswerFallback, null, 2)}
                      </pre>
                    }
                  />
                ) : null}
              </Space>
            </div>

            {/* 页内导航条固定在填写卡底部,不随字段数量上下漂移。 */}
            <div className="answer-pager">
              <div className="answer-pager-side answer-pager-side-left">
                <Button
                  size="middle"
                  onClick={handlePrev}
                  disabled={!item.position.prevAssignmentId || operationBusy}
                >
                  <ArrowLeftOutlined /> 上一题
                </Button>
              </div>
              <div className="answer-pager-center">
                <Button
                  size="middle"
                  type="primary"
                  loading={submitting}
                  disabled={!canEdit || showSubmittedSnapshot || operationBusy}
                  onClick={() => void handleSubmit()}
                >
                  {submitReviewText}
                </Button>
              </div>
              <div className="answer-pager-side answer-pager-side-right">
                {item.position.nextAssignmentId ? (
                  <Button size="middle" type="primary" onClick={() => void handleSkip()} disabled={operationBusy}>
                    下一题 <ArrowRightOutlined />
                  </Button>
                ) : (
                  <Button
                    size="middle"
                    type="primary"
                    onClick={() => void handleComplete()}
                    loading={activeOperation === 'complete'}
                    disabled={operationBusy}
                  >
                    {activeOperation === 'complete' ? '检查中…' : '完成标注'}
                  </Button>
                )}
              </div>
            </div>
          </Card>
        </div>
      </div>

      {/* 报告问题 Drawer:从右侧滑出,与系统其他抽屉(任务发布 / 审核详情)风格一致。
          antd Form 收集分类 + 描述,提交后调用 reportIssue API。 */}
      <Drawer
        title="报告题目问题"
        open={reportOpen}
        onClose={() => setReportOpen(false)}
        width={420}
        destroyOnClose
        maskClosable={!reportSubmitting}
        footer={
          <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
            <Button onClick={() => setReportOpen(false)}>取消</Button>
            <Button
              type="primary"
              loading={reportSubmitting}
              onClick={() => void submitReport()}
            >
              提交报告
            </Button>
          </div>
        }
      >
        <Typography.Paragraph type="secondary" style={{ marginBottom: 16 }}>
          当前作业 <Tag color="blue">{item.taskTitle}</Tag>
          {' · '}
          题目 <Tag color="blue">第 {item.position.index} / {item.position.total} 题</Tag>
        </Typography.Paragraph>
        <Form<ReportIssueRequest>
          form={reportForm}
          layout="vertical"
          initialValues={{ category: 'data_error', description: '' }}
        >
          <Form.Item
            name="category"
            label="问题分类"
            rules={[{ required: true, message: '请选择问题分类' }]}
          >
            <Select<ReportIssueCategory>
              options={[
                { label: '数据错误(原题字段缺失 / 内容乱码)', value: 'data_error' },
                { label: '模板与题目不匹配', value: 'schema_mismatch' },
                { label: '多模态资源加载失败', value: 'media_broken' },
                { label: '题目重复', value: 'duplicate' },
                { label: '敏感 / 不当内容', value: 'sensitive' },
                { label: '其它(请在描述中说明)', value: 'other' },
              ]}
            />
          </Form.Item>
          <Form.Item
            name="description"
            label="问题描述"
            rules={[
              { required: true, message: '请描述具体问题,便于 Owner 处理' },
              { min: 5, message: '描述至少 5 个字符' },
              { max: 500, message: '描述不超过 500 字符' },
            ]}
          >
            <Input.TextArea
              rows={5}
              maxLength={500}
              showCount
              placeholder="例:原题 prompt 字段缺失,无法判断质量;或图片地址 404 加载失败"
            />
          </Form.Item>
        </Form>
      </Drawer>

      {/*
        AI 标注助手:仅在当前题可编辑时渲染。
        Owner 任务级开关关闭或题目锁定时,不展示任何助手入口。
        字段建议由标注员在面板里确认,确认后(且后端审计先落盘)才合入当前表单:
        这里只负责把值写进 answer,草稿保存仍走页面原有链路。
      */}
      {item.llmAssistEnabled === true && canEdit ? (
        <LabelerAssistantPanel
          item={item}
          getDraftSnapshot={() => snapshotDraft({
            assignmentId: itemRef.current?.assignmentId ?? '',
            itemId: itemRef.current?.itemId ?? '',
            schemaDigest: itemRef.current?.schemaDigest,
            version: draftRevisionRef.current,
            values: answerRef.current,
          })}
          onApplyPatches={(changes: AssistantDraftChange[], expected: AssistantDraftSnapshot) => {
            if (!editableRef.current || !itemRef.current || operationRef.current) return null;
            if (changes.some((change) => !itemRef.current?.fields.some((field) => field.fieldName === change.fieldPath))) return null;
            const next = mergeDraft({ assignmentId: itemRef.current.assignmentId, itemId: itemRef.current.itemId,
              schemaDigest: itemRef.current.schemaDigest, version: draftRevisionRef.current, values: answerRef.current }, expected, changes);
            if (!next) return null;
            markDraftChanged(next.values, next.version);
            setErrors({});
            return snapshotDraft(next);
          }}
        />
      ) : null}
    </Space>
  );
}

/* ============ 分段圆点进度条 ============ */
/**
 * 进度条圆点数量固定上限,避免题量过大时圆点过密:
 *   - 题数 <= 上限:一题一点,点击跳到该题,悬停气泡显示「第 N 题」;
 *   - 题数 > 上限:每个点代表一段连续题目,点击跳到该段首题。
 * 逐题着色:已提交或有草稿且必填齐全为绿,必填缺失为黄,未作答为灰;
 * 当前题所在点高亮,批量提交失败的题标红(优先级最高)。
 */
function SegmentedProgress({
  index,
  total,
  percent,
  progressText,
  progressTitle,
  disabled,
  invalidIndexes,
  assignmentIds,
  statuses,
  onJump,
}: {
  index: number;
  total: number;
  percent: number | null;
  progressText: string;
  progressTitle: string;
  disabled: boolean;
  invalidIndexes: Set<number>;
  assignmentIds?: string[];
  statuses?: Array<'completed' | 'incomplete' | 'empty'>;
  onJump?: (assignmentId: string) => void;
}) {
  const [hovered, setHovered] = useState<number | null>(null);

  const clickable = !disabled && !!assignmentIds && assignmentIds.length > 0 && !!onJump;
  const dots = buildProgressDots(total, assignmentIds);

  // 距悬停点的距离 -> 缩放与上浮量,实现波浪效果(幅度较克制,避免拥挤)。
  function waveStyle(i: number): React.CSSProperties {
    if (hovered === null) return {};
    const distance = Math.abs(i - hovered);
    const scale = distance === 0 ? 1.55 : distance === 1 ? 1.25 : distance === 2 ? 1.1 : 1;
    const lift = distance === 0 ? 4 : distance === 1 ? 2 : 0;
    return { transform: `translateY(${-lift}px) scale(${scale})` };
  }

  return (
    <div
      className="answer-progress"
      role="progressbar"
      aria-label="正式提交进度"
      aria-valuenow={percent ?? undefined}
      aria-valuetext={progressText}
      aria-busy={percent === null}
      aria-valuemin={0}
      aria-valuemax={100}
    >
      <div
        className={clickable ? 'answer-progress-dots is-clickable' : 'answer-progress-dots'}
        onMouseLeave={() => setHovered(null)}
      >
        {dots.map((dot, i) => {
          const isCurrent = index >= dot.startQ && index <= dot.endQ;
          const isInvalid = rangeHasInvalid(dot.startQ, dot.endQ, invalidIndexes);
          // 段内聚合状态:全完成绿,含必填缺失黄,否则灰。
          const segStatus = resolveSegmentStatus(dot.startQ, dot.endQ, statuses);
          // 区间用于无障碍/title 文案;气泡只展示单个数字(段首题号)。
          const rangeLabel = dot.startQ === dot.endQ ? `${dot.startQ}` : `${dot.startQ}-${dot.endQ}`;
          const numLabel = `${dot.startQ}`;
          const className = [
            'answer-progress-dot',
            `is-${segStatus}`,
            isCurrent ? 'is-current' : '',
            isInvalid ? 'is-invalid' : '',
          ]
            .filter(Boolean)
            .join(' ');

          const handleClick = () => {
            if (clickable && dot.assignmentId) onJump!(dot.assignmentId);
          };

          return (
            <button
              key={i}
              type="button"
              className={className}
              disabled={!clickable}
              aria-label={`第 ${rangeLabel} 题`}
              title={clickable ? `跳转到第 ${rangeLabel} 题` : `第 ${rangeLabel} 题`}
              onMouseEnter={() => setHovered(i)}
              onFocus={() => setHovered(i)}
              onClick={handleClick}
            >
              <span className="answer-progress-dot-core" style={waveStyle(i)} />
              <span className="answer-progress-dot-num">{numLabel}</span>
            </button>
          );
        })}
      </div>
      <span className="answer-progress-pct" title={progressTitle}>{progressText}</span>
    </div>
  );
}

interface ProgressDot {
  /** 该点覆盖的题号区间(1-based, 闭区间) */
  startQ: number;
  endQ: number;
  /** 段首题的 assignmentId(有列表时可点击跳转) */
  assignmentId?: string;
}

/**
 * 把 total 道题映射到至多 MAX_DOTS 个圆点。
 * 题数不超过上限时一题一点;否则按段均分,每段覆盖若干连续题。
 */
function buildProgressDots(total: number, assignmentIds?: string[]): ProgressDot[] {
  const MAX_DOTS = 21;
  if (total <= 0) return [];
  const dotCount = Math.min(total, MAX_DOTS);
  return Array.from({ length: dotCount }, (_, i) => {
    const startQ = Math.floor((i * total) / dotCount) + 1;
    const endQ = Math.floor(((i + 1) * total) / dotCount);
    return {
      startQ,
      endQ,
      assignmentId: assignmentIds?.[startQ - 1],
    };
  });
}

/**
 * 聚合区间 [startQ, endQ] 的着色状态:
 *   全部 completed -> completed(绿);
 *   含 incomplete(必填缺失) -> incomplete(黄);
 *   其余(全 empty 或无状态数据) -> empty(灰)。
 */
function resolveSegmentStatus(
  startQ: number,
  endQ: number,
  statuses?: Array<'completed' | 'incomplete' | 'empty'>,
): 'completed' | 'incomplete' | 'empty' {
  if (!statuses || statuses.length === 0) return 'empty';
  let allCompleted = true;
  let hasIncomplete = false;
  for (let q = startQ; q <= endQ; q += 1) {
    const s = statuses[q - 1];
    if (s !== 'completed') allCompleted = false;
    if (s === 'incomplete') hasIncomplete = true;
  }
  if (allCompleted) return 'completed';
  if (hasIncomplete) return 'incomplete';
  return 'empty';
}

/** 判断题号区间 [startQ, endQ] 内是否存在无效题 */
function rangeHasInvalid(startQ: number, endQ: number, invalidIndexes: Set<number>): boolean {
  for (let q = startQ; q <= endQ; q += 1) {
    if (invalidIndexes.has(q)) return true;
  }
  return false;
}

function getBatchInvalidItems(error: unknown): BatchSubmitInvalidItem[] {
  if (!(error instanceof ApiError)) return [];
  if (!error.payload || typeof error.payload !== 'object') return [];
  const invalidItems = (error.payload as { invalidItems?: unknown }).invalidItems;
  return Array.isArray(invalidItems)
    ? invalidItems.filter(isBatchSubmitInvalidItem)
    : [];
}

function isBatchSubmitInvalidItem(value: unknown): value is BatchSubmitInvalidItem {
  if (!value || typeof value !== 'object') return false;
  const item = value as Partial<BatchSubmitInvalidItem>;
  return typeof item.assignmentId === 'string'
    && typeof item.itemId === 'string'
    && typeof item.index === 'number'
    && typeof item.reason === 'string';
}

function getSubmitErrorMessage(error: unknown) {
  if (error instanceof ApiError && error.code === 'RETURN_REWORK_EXPIRED') {
    return '返修期限已过，请联系 Owner 或 Reviewer 处理。';
  }
  if (error instanceof ApiError && error.code === 'TASK_EXPIRED') {
    return '任务已截止，当前题目不能继续提交。';
  }
  if (typeof error === 'object' && error !== null && 'payload' in error) {
    const payload = (error as { payload?: unknown }).payload;
    if (typeof payload === 'object' && payload !== null && 'message' in payload) {
      const message = (payload as { message?: unknown }).message;
      if (typeof message === 'string' && message.trim()) {
        return message;
      }
    }
    if (typeof payload === 'string' && payload.trim()) {
      return payload;
    }
  }

  if (error instanceof Error && error.message) {
    return error.message;
  }

  return '提交失败,请稍后重试。';
}

function lockReasonText(reason?: string) {
  switch (reason) {
    case 'RETURN_REWORK_EXPIRED':
      return '返修期限已过，请联系 Owner 或 Reviewer 处理。';
    case 'TASK_EXPIRED':
      return '任务已截止，当前为查看模式。';
    case 'TASK_NOT_PUBLISHED':
      return '任务当前未发布，当前为查看模式。';
    default:
      return '当前题目已锁定，当前为查看模式。';
  }
}

function isEditableStatus(status?: string) {
  return status === 'claimed' || status === 'returned' || status === 'submitted';
}

/**
 * 判断本次 onChange 的变更字段是不是「离散字段」(单选 / 多选 / tags / file 等点选式)。
 *
 * 实现思路:
 *   - 把 prev / next 两个 answer 对象按字段名做浅 diff,挑出第一个变化的字段;
 *   - 通过 `resolveSemanticType` 取该字段的语义类型;
 *   - `single_choice / multi_choice / tags / file` 视为离散字段,体感"点完即落库 + 短延迟跳题";
 *   - 其余(`text / json` 等)视为连续输入,走节流保存 + 较长延迟跳题以留缓冲;
 *   - 找不到变化字段(理论上不应发生)时保守按"连续输入"处理。
 *
 * 这里只 diff 浅层值,够用:多选 / tags 数组也是整体替换,数组身份变化即可识别。
 */
const DISCRETE_SEMANTIC_TYPES = new Set([
  'single_choice',
  'multi_choice',
  'tags',
  'file',
]);

function isDiscreteFieldChange(
  fields: AssignmentItem['fields'],
  prev: Record<string, unknown>,
  next: Record<string, unknown>,
): boolean {
  // 收集所有变更字段名:next 中与 prev 不一致的 key,以及 prev 独有的 key
  const changedKeys = new Set<string>();
  Object.keys(next).forEach((key) => {
    if (next[key] !== prev[key]) changedKeys.add(key);
  });
  Object.keys(prev).forEach((key) => {
    if (!(key in next)) changedKeys.add(key);
  });
  if (changedKeys.size === 0) return false;

  // 任一变更字段命中离散语义类型即按 fast 路径处理;
  // 避免单题里同时存在文本和单选时被误判到节流路径。
  for (const key of changedKeys) {
    const field = fields.find((f) => f.fieldName === key);
    if (!field) continue;
    const semantic = resolveSemanticType(field);
    if (DISCRETE_SEMANTIC_TYPES.has(semantic)) return true;
  }
  return false;
}

function assignmentStatusText(status?: string) {
  switch (status) {
    case 'claimed':
      return '进行中';
    case 'returned':
      return '已打回';
    case 'submitted':
      return '已提交';
    case 'accepted':
      return '已通过';
    case 'voided':
      return '已作废';
    default:
      return status || '未知状态';
  }
}

/* ============ 原题渲染 ============ */

/** 左卡片标题:题目 ID + 分类/难度/标签胶囊 */
function RawPayloadTitle({ payload }: { payload: AssignmentItem['rawPayload'] }) {
  const id = payload.id ?? payload.item_id ?? payload.qid;
  const category = payload.category;
  const difficulty = payload.difficulty;
  const tags = normalizeStringList(payload.tags);

  return (
    <div className="answer-raw-title">
      <span className="answer-raw-title-id">{id != null ? String(id) : '题目数据'}</span>
      <div className="answer-raw-title-caps">
        {category != null && String(category).trim() && (
          <Tag className="answer-cap answer-cap-category">{String(category)}</Tag>
        )}
        {difficulty != null && String(difficulty).trim() && (
          <Tag className={`answer-cap ${difficultyClass(String(difficulty))}`}>
            {String(difficulty)}
          </Tag>
        )}
        {tags.map((tag) => (
          <Tag key={tag} className="answer-cap answer-cap-tag">
            {tag}
          </Tag>
        ))}
      </div>
    </div>
  );
}

/** 难度 -> 颜色类名,兼容中英文常见写法 */
function difficultyClass(difficulty: string): string {
  const d = difficulty.trim().toLowerCase();
  if (['简单', 'easy', 'low', '低', '初级'].includes(d)) return 'answer-cap-easy';
  if (['困难', '难', 'hard', 'high', '高', '高级'].includes(d)) return 'answer-cap-hard';
  if (['中等', '中', 'medium', 'mid', 'normal', '中级'].includes(d)) return 'answer-cap-medium';
  return 'answer-cap-medium';
}

/** 把任意值规整成字符串数组(用于 tags / expected_dimensions) */
function normalizeStringList(value: unknown): string[] {
  if (value == null) return [];
  if (Array.isArray(value)) {
    return value.filter((v) => v != null).map((v) => String(v));
  }
  if (typeof value === 'string') {
    return value.trim() ? [value] : [];
  }
  return [String(value)];
}

function RawPayloadView({ payload }: { payload: AssignmentItem['rawPayload'] }) {
  const {
    media_type,
    media_url,
    content_markdown,
    // 标题区已展示,正文不再重复
    id: _id,
    item_id: _itemId,
    qid: _qid,
    category: _category,
    difficulty: _difficulty,
    tags: _tags,
    // 按需求去掉 lang / source
    lang: _lang,
    source: _source,
    // 单独排版的字段
    prompt,
    question,
    model_answer,
    reference,
    expected_dimensions,
    ...rest
  } = payload as Record<string, unknown> & AssignmentItem['rawPayload'];

  const promptValue = prompt ?? question;
  const dimensions = normalizeStringList(expected_dimensions);
  const hasAnything =
    media_url ||
    content_markdown ||
    promptValue != null ||
    model_answer != null ||
    reference != null ||
    dimensions.length > 0 ||
    Object.keys(rest).length > 0;

  return (
    <Space direction="vertical" size={14} style={{ width: '100%' }}>
      {media_type === 'image' && media_url && (
        <img src={media_url} alt="原题" className="answer-media" />
      )}
      {media_type === 'video' && media_url && (
        <video controls preload="metadata" className="answer-media-video" src={media_url}>
          您的浏览器不支持 video 标签。
        </video>
      )}
      {media_type === 'markdown' && content_markdown && (
        <pre className="answer-markdown">{content_markdown}</pre>
      )}

      {/* 题目正文:独占一行 */}
      {promptValue != null && (
        <div className="answer-raw-field">
          <div className="answer-raw-key">题目</div>
          <div className="answer-raw-value">{formatValue(promptValue)}</div>
        </div>
      )}

      {/* model_answer 与 reference:同一行两列 */}
      {(model_answer != null || reference != null) && (
        <div className="answer-raw-cols">
          {model_answer != null && (
            <div className="answer-raw-field">
              <div className="answer-raw-key">MODEL_ANSWER</div>
              <div className="answer-raw-value">{formatValue(model_answer)}</div>
            </div>
          )}
          {reference != null && (
            <div className="answer-raw-field">
              <div className="answer-raw-key">REFERENCE</div>
              <div className="answer-raw-value">{formatValue(reference)}</div>
            </div>
          )}
        </div>
      )}

      {/* expected_dimensions:独占一行,胶囊展示 */}
      {dimensions.length > 0 && (
        <div className="answer-raw-field">
          <div className="answer-raw-key">EXPECTED_DIMENSIONS</div>
          <div className="answer-raw-value">
            <Space wrap size={[6, 6]} className="answer-raw-tags">
              {dimensions.map((d, index) => (
                <Tag key={`${d}-${index}`} className="answer-raw-tag">
                  {d}
                </Tag>
              ))}
            </Space>
          </div>
        </div>
      )}

      {/* 其余未单独排版的字段 */}
      {Object.entries(rest).map(([key, value]) => (
        <div key={key} className="answer-raw-field">
          <div className="answer-raw-key">{key}</div>
          <div className="answer-raw-value">{formatValue(value)}</div>
        </div>
      ))}

      {!hasAnything && (
        <Empty
          image={Empty.PRESENTED_IMAGE_SIMPLE}
          description="该题暂无展示数据"
        />
      )}
    </Space>
  );
}

function LabelerAnswerInsights({ item }: { item: AssignmentItem }) {
  const [historyDrawerOpen, setHistoryDrawerOpen] = useState(false);
  const contribution = item.contribution ?? {
    submittedCount: 0,
    approvedCount: 0,
    returnedCount: 0,
    rejectedCount: 0,
    disputedCount: 0,
  };
  const contributionItems = [
    { key: 'submitted', label: '已提交', tone: 'blue', value: contribution.submittedCount },
    { key: 'approved', label: '通过', tone: 'green', value: contribution.approvedCount },
    { key: 'returned', label: '打回', tone: 'red', value: contribution.returnedCount },
    { key: 'rejected', label: '拒绝', tone: 'rose', value: contribution.rejectedCount ?? 0 },
    { key: 'disputed', label: '争议', tone: 'orange', value: contribution.disputedCount ?? 0 },
  ];
  const maxContribution = Math.max(1, ...contributionItems.map((entry) => entry.value));
  const history = item.itemHistory ?? [];
  const historyPreview = history.slice(0, 3);

  return (
    <Card className="answer-section answer-insights-card">
      <div className="answer-insights-grid">
        <div className="answer-insights-block">
          <Typography.Title level={5} className="answer-insights-title">
            我的贡献（本任务）
          </Typography.Title>
          <div className="answer-contribution-grid">
            {contributionItems.map((entry) => {
              const circumference = 144.5;
              const ringOffset = circumference * (1 - Math.min(entry.value / maxContribution, 1));
              return (
                <div key={entry.key} className={`answer-contribution-item is-${entry.tone}`}>
                  <span className="answer-contribution-label">{entry.label}</span>
                  <svg
                    className="answer-contribution-ring"
                    viewBox="0 0 60 60"
                    role="img"
                    aria-label={`${entry.label} ${entry.value}`}
                  >
                    <circle className="answer-contribution-ring-track" cx="30" cy="30" r="23" />
                    <circle
                      className="answer-contribution-ring-value"
                      cx="30"
                      cy="30"
                      r="23"
                      style={{ strokeDashoffset: ringOffset }}
                    />
                    <text x="30" y="35" textAnchor="middle" className="answer-contribution-ring-text">
                      {entry.value}
                    </text>
                  </svg>
                </div>
              );
            })}
          </div>
        </div>

        <div className="answer-insights-block">
          <div className="answer-insights-title-row">
            <Typography.Title level={5} className="answer-insights-title">
              本题历史
            </Typography.Title>
            <Button type="link" size="small" className="answer-history-all" onClick={() => setHistoryDrawerOpen(true)}>
              全部
            </Button>
          </div>
          <div className="answer-history-preview">
            <AnswerHistoryTimeline entries={historyPreview} compact />
          </div>
        </div>
      </div>

      <Drawer
        title="本题历史"
        open={historyDrawerOpen}
        onClose={() => setHistoryDrawerOpen(false)}
        width={420}
        className="answer-history-drawer"
      >
        <Typography.Paragraph type="secondary" className="answer-history-drawer-meta">
          {item.taskTitle} · 第 {item.position.index} / {item.position.total} 题
        </Typography.Paragraph>
        <AnswerHistoryTimeline entries={history} />
      </Drawer>
    </Card>
  );
}

function AnswerHistoryTimeline({
  entries,
  compact = false,
}: {
  entries: LabelerItemHistory[];
  compact?: boolean;
}) {
  if (entries.length === 0) {
    return (
      <div className="answer-history-empty">
        <Typography.Text type="secondary">
          暂无本题历史记录
        </Typography.Text>
      </div>
    );
  }

  return (
    <ol className={`answer-history-timeline${compact ? ' is-compact' : ''}`}>
      {entries.map((entry) => (
        <li key={entry.id} className={`answer-history-item is-${resolveHistoryTone(entry)}`}>
          <span className="answer-history-dot" />
          <div className="answer-history-content">
            <div className="answer-history-meta">
              <span className="answer-history-title">{formatLabelerHistoryTitle(entry.title)}</span>
              <span className="answer-history-time">{entry.occurredAt || '当前'}</span>
            </div>
            <div className="answer-history-main">
              <span>{entry.actor}</span>
              {entry.decision ? (
                <Tag className="answer-history-tag">{historyDecisionLabel(entry.decision)}</Tag>
              ) : null}
              {typeof entry.score === 'number' ? (
                <Tag className="answer-history-score">AI {entry.score}</Tag>
              ) : null}
            </div>
            {entry.reason || entry.comment ? (
              <div className="answer-history-reason">{entry.reason || entry.comment}</div>
            ) : null}
          </div>
        </li>
      ))}
    </ol>
  );
}

function resolveHistoryTone(entry: LabelerItemHistory): 'blue' | 'green' | 'red' | 'orange' | 'gray' {
  const decision = entry.decision?.toUpperCase();
  if (entry.status === 'current') return 'blue';
  if (decision === 'APPROVE' || decision === 'APPROVED' || decision === 'REVISE' || decision === 'REVISED' || decision === 'PASS') {
    return 'green';
  }
  if (decision === 'RETURN' || decision === 'RETURNED' || decision === 'REJECT' || decision === 'REJECTED') {
    return 'red';
  }
  if (decision === 'ESCALATE' || decision === 'NEED_HUMAN_REVIEW') {
    return 'orange';
  }
  if (entry.type === 'submit') return 'blue';
  return 'gray';
}

function formatLabelerHistoryTitle(title: string) {
  return title.replace(/AI\s*预审（Revision\s+(\d+)）/i, '第 $1 轮 AI预审');
}

function historyDecisionLabel(decision: string): string {
  const normalized = decision.toUpperCase();
  const labels: Record<string, string> = {
    SUBMIT: '提交',
    PASS: '通过',
    APPROVE: '通过',
    APPROVED: '通过',
    REVISE: '修订通过',
    REVISED: '修订通过',
    RETURN: '打回',
    RETURNED: '打回',
    REJECT: '打回',
    REJECTED: '打回',
    ESCALATE: '升级争议',
    NEED_HUMAN_REVIEW: '需人工',
    REWORKING: '修改中',
  };
  return labels[normalized] ?? decision;
}

function formatValue(value: unknown, semanticType?: string): React.ReactNode {
  if (value == null) return <Typography.Text type="secondary">—</Typography.Text>;
  if (semanticType === 'tags' || semanticType === 'multi_choice') {
    const list = Array.isArray(value) ? value : [value];
    if (list.length === 0) return <Typography.Text type="secondary">—</Typography.Text>;
    return (
      <Space wrap size={[6, 6]} className="answer-raw-tags">
        {list.map((item, index) => (
          <Tag key={`${String(item)}-${index}`} className="answer-raw-tag">
            {String(item)}
          </Tag>
        ))}
      </Space>
    );
  }
  if (semanticType === 'json') {
    if (typeof value === 'string') {
      try {
        return <pre className="answer-json">{JSON.stringify(JSON.parse(value), null, 2)}</pre>;
      } catch {
        return <pre className="answer-json">{value}</pre>;
      }
    }
    return <pre className="answer-json">{JSON.stringify(value, null, 2)}</pre>;
  }
  if (typeof value === 'string') return value;
  // 数组:基本类型(string/number/boolean)渲染成 Tag 标签组,比 JSON 文本更易读;
  // 含对象/嵌套数组的复杂数组仍回退到 JSON 展示。
  if (Array.isArray(value)) {
    if (value.length === 0) return <Typography.Text type="secondary">—</Typography.Text>;
    const allPrimitive = value.every(
      (item) =>
        item != null &&
        (typeof item === 'string' || typeof item === 'number' || typeof item === 'boolean'),
    );
    if (allPrimitive) {
      return (
        <Space wrap size={[6, 6]} className="answer-raw-tags">
          {value.map((item, index) => (
            <Tag key={`${String(item)}-${index}`} className="answer-raw-tag">
              {String(item)}
            </Tag>
          ))}
        </Space>
      );
    }
  }
  return <pre className="answer-json">{JSON.stringify(value, null, 2)}</pre>;
}

/* ============ Schema 字段渲染器 ============ */
function FieldRenderer({
  field,
  value,
  error,
  readOnly,
  onChange,
}: {
  field: AssignmentItem['fields'][number];
  value: unknown;
  error?: string;
  readOnly: boolean;
  onChange: (value: unknown) => void;
}) {
  if (field.kind === 'show-item') {
    return (
      <div className="answer-field answer-field-show">
        <div className="answer-field-label">
          <PictureOutlined /> {field.label}
          <Tag className="answer-show-tag">仅展示</Tag>
        </div>
        <div className="answer-show-text">{field.showText ?? '(展示项内容)'}</div>
      </div>
    );
  }

  return (
    <div className="answer-field">
      <div className="answer-field-label">
        {field.label}
        {field.required && <span className="field-required">*</span>}
        {field.maxLength && (
          <span className="answer-field-len">
            {(typeof value === 'string' ? value.length : 0)} / {field.maxLength}
          </span>
        )}
      </div>

      {(() => {
        switch (field.kind) {
          case 'text-single':
            return (
              <Input
                placeholder={field.placeholder}
                value={(value as string) ?? ''}
                onChange={(event) => onChange(event.target.value)}
                maxLength={field.maxLength}
                status={error ? 'error' : undefined}
                disabled={readOnly}
              />
            );
          case 'text-multi':
            return (
              <Input.TextArea
                rows={3}
                placeholder={field.placeholder}
                value={(value as string) ?? ''}
                onChange={(event) => onChange(event.target.value)}
                maxLength={field.maxLength}
                status={error ? 'error' : undefined}
                disabled={readOnly}
              />
            );
          case 'rich-text':
            return (
              <RichTextEditor
                rows={6}
                placeholder={field.placeholder}
                value={(value as string) ?? ''}
                onChange={(next) => onChange(next)}
                maxLength={field.maxLength}
                status={error ? 'error' : undefined}
                readOnly={readOnly}
              />
            );
          case 'single-choice':
            return (
              <Radio.Group
                value={value as string}
                onChange={(event) => onChange(event.target.value)}
                className="answer-radio-group"
                disabled={readOnly}
              >
                <Space wrap>
                  {(field.options ?? []).map((opt) => (
                    <Radio.Button key={opt.value} value={opt.value}>
                      {opt.label}
                    </Radio.Button>
                  ))}
                </Space>
              </Radio.Group>
            );
          case 'multi-choice':
            return (
              <Checkbox.Group
                value={(value as string[]) ?? []}
                onChange={(values) => onChange(values)}
                disabled={readOnly}
              >
                <Space wrap size={[8, 8]}>
                  {(field.options ?? []).map((opt) => (
                    <Checkbox key={opt.value} value={opt.value}>
                      {opt.label}
                    </Checkbox>
                  ))}
                </Space>
              </Checkbox.Group>
            );
          case 'tags':
            return (
              <Space wrap size={[8, 8]} className="answer-tag-group">
                {(field.options ?? []).map((opt) => {
                  const list = (value as string[]) ?? [];
                  const active = list.includes(opt.value);
                  return (
                    <Tag.CheckableTag
                      key={opt.value}
                      checked={active}
                      className={readOnly ? 'answer-tag-readonly' : undefined}
                      onChange={(checked) => {
                        if (readOnly) return;
                        const next = checked
                          ? Array.from(new Set([...list, opt.value]))
                          : list.filter((v) => v !== opt.value);
                        onChange(next);
                      }}
                    >
                      {opt.label}
                    </Tag.CheckableTag>
                  );
                })}
              </Space>
            );
          case 'json-editor':
            return (
              <Input.TextArea
                rows={6}
                placeholder='{ "key": "value" }'
                value={(value as string) ?? ''}
                onChange={(event) => onChange(event.target.value)}
                style={{ fontFamily: 'monospace' }}
                status={error ? 'error' : undefined}
                disabled={readOnly}
              />
            );
          default:
            return null;
        }
      })()}

      {error && <div className="answer-field-error">{error}</div>}
    </div>
  );
}
