import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { MouseEvent, PointerEvent } from 'react';
import { createPortal } from 'react-dom';
import {
  ArrowLeftOutlined,
  CheckOutlined,
  CloseOutlined,
  CopyOutlined,
  DeleteOutlined,
  DownOutlined,
  EllipsisOutlined,
  HistoryOutlined,
  MessageOutlined,
  PlusOutlined,
  ReadOutlined,
  SearchOutlined,
  SendOutlined,
  ThunderboltFilled,
} from '@ant-design/icons';
import {
  App as AntdApp,
  Button,
  Drawer,
  Dropdown,
  Input,
  Popconfirm,
  Spin,
  Tooltip,
  Typography,
} from 'antd';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';

import { getStoredAuthUser } from '../../api/auth';
import { getApiErrorMessage } from '../../api/client';
import { labelerApi } from '../../api/labeler';
import { matchesDraft, reverseChanges, snapshotDraft } from './assistantDraftGuard';
import type { AssistantDraftChange, AssistantDraftSnapshot } from './assistantDraftGuard';
import { AiAssistantIcon } from '../../components/icons';
import type {
  AssignmentItem,
  AssistantAnswerItem,
  AssistantSubagentNotice,
  AssistantConversation,
  AssistantConversationSummary,
  AssistantInboxEvent,
  AssistantPatchEvent,
  AssistantQuestionEvent,
  AssistantQuestionItem,
  AssistantSkillDetail,
  AssistantSkillEvent,
  AssistantSkillProposalEvent,
  AssistantSkillSummary,
  AssistantToolActivity,
  AssistantUsageEvent,
} from '../../types/labeler';

/**
 * Labeler 答题页的 LLM 助手面板。
 *
 * 设计要点(对齐 AGENTS.md 决议):
 *   - 入口:右下角浮动按钮(只在 item.llmAssistEnabled === true 时渲染);
 *   - 展开:antd Drawer 从右滑入,360px 宽,与系统其它 Drawer(报告问题 / 任务发布)风格一致;
 *   - 数据流:调用后端 LLM 助手接口,后端负责模型配置、上下文裁剪与审计。
 *   - 会话:历史存在服务端,按标注员隔离、跨作业共享;打开面板即拉取当前会话,
 *     切换作业不会清空对话,只有点「新建对话」才会换一条新会话。
 *   - 安全边界:助手不能直接写答案;字段建议只推待确认卡片,
 *     标注员点「应用到草稿」并经过后端审计后才合入当前表单。
 *   - 上下文:把 raw_payload 的非媒体字段 + 当前 schema 字段名作为系统提示发给 LLM(后端落地时实现)。
 *
 * 之所以做成独立组件而不是直接塞 AnswerPage:
 *   1. AnswerPage 已经超过 1500 行,继续堆积会增加维护成本;
 *   2. 组件级隔离便于后续做单元测试和样式回归。
 */

interface AssistantMessage {
  /** 本地自增 ID,用于 React key */
  id: number;
  role: 'user' | 'assistant';
  content: string;
  /** ISO 时间戳,展示时格式化为 HH:mm */
  createdAt: string;
  /** 当前 AI 消息是否仍在接收流式 token */
  streaming?: boolean;
  /** 流式请求失败时标记,用于样式提示 */
  failed?: boolean;
  /** 本轮调用过的工具;同一 callId 的 running / 终态事件合并成一项 */
  tools?: AssistantToolActivity[];
  /** 等待标注员回答的提问;回答后清空 */
  question?: AssistantQuestionEvent | null;
  /** 已提交回答的摘要,用于回答后保留一行痕迹 */
  answeredSummary?: string;
  /** 本轮显式加载的标注规范 */
  skills?: AssistantSkillEvent[];
  /** 本轮提交的字段建议卡片 */
  patches?: AssistantPatchEvent[];
  /** 每条建议的决策结果,用于把卡片置为已应用/已忽略 */
  patchDecisions?: Record<string, 'applied' | 'rejected' | 'undone'>;
  /** 本轮助手提交的规范草稿 */
  skillProposals?: AssistantSkillProposalEvent[];
  /** 规范草稿的决策结果,用于把卡片置为已保存/已忽略 */
  skillProposalDecisions?: Record<string, 'saved' | 'dismissed'>;
  /** 本轮 token 用量;done 之前下发,只用于展示 */
  usage?: AssistantUsageEvent;
  /** 本轮的补充指令状态;同一 messageId 合并成一条 */
  inbox?: AssistantInboxEvent[];
  notices?: AssistantSubagentNotice[];
  contextRefreshes?: number;
}

/** 几条引导问题,标注员卡壳时点击直接发送,降低开口成本 */
const SUGGESTED_PROMPTS = [
  '帮我用一句话解释当前题目要做什么',
  '当前 Schema 字段分别表示什么意思?',
  '我应该从哪些维度判断这条标注的好坏?',
];
const BUILTIN_SKILL_SHORTCUTS = new Set(['preference-compare', 'qa-quality']);
const ASSISTANT_STREAM_TIMEOUT_MS = 300_000;
const ASSISTANT_TRIGGER_SIZE = 48;
const ASSISTANT_TRIGGER_EDGE_MARGIN = 0;
const ASSISTANT_TRIGGER_DEFAULT_RIGHT_GAP = 32;
const ASSISTANT_TRIGGER_DEFAULT_BOTTOM_GAP = 36;
const ASSISTANT_TRIGGER_STORAGE_KEY = 'labelhub:labeler-assistant-trigger-position';
const ASSISTANT_TRIGGER_DRAG_THRESHOLD = 6;
/** 记住当前选中的会话键(按用户区分),换作业重新挂载时能接回同一个对话 */
const ASSISTANT_SESSION_STORAGE_PREFIX = 'labelhub:labeler-assistant-session:';

function selectedSessionStorageKey(): string | null {
  const user = getStoredAuthUser();
  return user ? `${ASSISTANT_SESSION_STORAGE_PREFIX}${user.id}` : null;
}

function readSelectedSessionKey(): string | null {
  if (typeof window === 'undefined') return null;
  try {
    const storageKey = selectedSessionStorageKey();
    return storageKey ? window.localStorage.getItem(storageKey) : null;
  } catch {
    return null;
  }
}

function writeSelectedSessionKey(sessionKey: string | null) {
  try {
    const storageKey = selectedSessionStorageKey();
    if (storageKey) {
      if (sessionKey) window.localStorage.setItem(storageKey, sessionKey);
      else window.localStorage.removeItem(storageKey);
    }
  } catch {
    /* localStorage 不可用时忽略:只影响下次打开时的默认会话 */
  }
}

interface TriggerPosition {
  x: number;
  y: number;
}

interface TriggerDragState {
  pointerId: number;
  startClientX: number;
  startClientY: number;
  startX: number;
  startY: number;
  moved: boolean;
}

function getTriggerViewportBounds() {
  if (typeof window === 'undefined') {
    return {
      minX: ASSISTANT_TRIGGER_EDGE_MARGIN,
      minY: ASSISTANT_TRIGGER_EDGE_MARGIN,
      maxX: ASSISTANT_TRIGGER_EDGE_MARGIN,
      maxY: ASSISTANT_TRIGGER_EDGE_MARGIN,
    };
  }

  const viewport = window.visualViewport;
  const viewportWidth = viewport?.width ?? window.innerWidth;
  const viewportHeight = viewport?.height ?? window.innerHeight;

  const minX = ASSISTANT_TRIGGER_EDGE_MARGIN;
  const minY = ASSISTANT_TRIGGER_EDGE_MARGIN;

  return {
    minX,
    minY,
    maxX: Math.max(minX, viewportWidth - ASSISTANT_TRIGGER_SIZE - ASSISTANT_TRIGGER_EDGE_MARGIN),
    maxY: Math.max(minY, viewportHeight - ASSISTANT_TRIGGER_SIZE - ASSISTANT_TRIGGER_EDGE_MARGIN),
  };
}

function defaultTriggerPosition(): TriggerPosition {
  if (typeof window === 'undefined') {
    return { x: 0, y: 0 };
  }
  const bounds = getTriggerViewportBounds();
  return {
    x: Math.max(bounds.minX, bounds.maxX - ASSISTANT_TRIGGER_DEFAULT_RIGHT_GAP),
    y: Math.max(bounds.minY, bounds.maxY - ASSISTANT_TRIGGER_DEFAULT_BOTTOM_GAP),
  };
}

function clampTriggerPosition(position: TriggerPosition): TriggerPosition {
  if (typeof window === 'undefined') return position;
  const bounds = getTriggerViewportBounds();
  return {
    x: Math.min(Math.max(position.x, bounds.minX), bounds.maxX),
    y: Math.min(Math.max(position.y, bounds.minY), bounds.maxY),
  };
}

function loadTriggerPosition(): TriggerPosition {
  if (typeof window === 'undefined') {
    return { x: 0, y: 0 };
  }
  try {
    const raw = window.localStorage.getItem(ASSISTANT_TRIGGER_STORAGE_KEY);
    if (raw) {
      const parsed = JSON.parse(raw) as Partial<TriggerPosition>;
      if (Number.isFinite(parsed.x) && Number.isFinite(parsed.y)) {
        return clampTriggerPosition({ x: Number(parsed.x), y: Number(parsed.y) });
      }
    }
  } catch {
    /* localStorage 不可用或数据损坏时回到默认位置 */
  }
  return clampTriggerPosition(defaultTriggerPosition());
}

function saveTriggerPosition(position: TriggerPosition) {
  try {
    window.localStorage.setItem(ASSISTANT_TRIGGER_STORAGE_KEY, JSON.stringify(position));
  } catch {
    /* localStorage 不可用时忽略,不影响按钮拖动 */
  }
}

export default function LabelerAssistantPanel({
  item,
  onApplyPatches,
  getDraftSnapshot,
}: {
  item: AssignmentItem;
  /** 把已确认的字段建议写入草稿;未提供时只能拒绝,不能应用 */
  onApplyPatches?: (items: AssistantDraftChange[], expected: AssistantDraftSnapshot) => AssistantDraftSnapshot | null;
  getDraftSnapshot?: () => AssistantDraftSnapshot;
}) {
  const { message, modal } = AntdApp.useApp();
  const [open, setOpen] = useState(false);
  const [input, setInput] = useState('');
  const [pending, setPending] = useState(false);
  /** 正在提交补充指令;不影响本轮 SSE 的 pending 状态 */
  const [steering, setSteering] = useState(false);
  const [messages, setMessages] = useState<AssistantMessage[]>([]);
  /** 当前会话键;为空时后端会使用该标注员的当前会话 */
  const [sessionKey, setSessionKey] = useState<string | null>(null);
  /** 首次加载历史期间禁用发送,避免服务端历史覆盖刚发出的消息 */
  const [historyLoading, setHistoryLoading] = useState(true);
  const [creatingConversation, setCreatingConversation] = useState(false);
  /** 历史会话列表(下拉展示),打开下拉时才刷新 */
  const [conversations, setConversations] = useState<AssistantConversationSummary[]>([]);
  const [conversationListLoading, setConversationListLoading] = useState(false);
  const [conversationListOpen, setConversationListOpen] = useState(false);
  const [deletingConversation, setDeletingConversation] = useState<string | null>(null);
  const conversationListVersion = useRef(0);
  /** 正在提交主动提问的答案,期间禁用卡片按钮避免重复提交 */
  const [submittingQuestion, setSubmittingQuestion] = useState(false);
  /** 正在提交字段建议决策的 proposalId,期间禁用该卡片按钮 */
  const liveContext = useRef({ item, getDraftSnapshot });
  liveContext.current = { item, getDraftSnapshot };
  const activeStream = useRef<AbortController | null>(null);
  useEffect(() => () => activeStream.current?.abort(), [item.assignmentId, item.itemId]);
  const undoPatches = useRef(new Map<string, { before: AssistantDraftSnapshot; after: AssistantDraftSnapshot }>());
  const applyingPatch = useRef(false);
  const [decidingPatch, setDecidingPatch] = useState<string | null>(null);
  /** 服务端提供的规范目录;拉取失败时保持为空,界面自动隐藏规范库 */
  const [skillLibrary, setSkillLibrary] = useState<AssistantSkillSummary[]>([]);
  /** 当前视图:对话或规范库。规范库只是一个入口,不影响对话状态 */
  const [view, setView] = useState<'chat' | 'library'>('chat');
  /** 规范库搜索词:只过滤本地目录,不发请求 */
  const [skillQuery, setSkillQuery] = useState('');
  /** 正在查看详情的规范名;为空时展示列表 */
  const [skillDetailName, setSkillDetailName] = useState<string | null>(null);
  const [skillDetail, setSkillDetail] = useState<AssistantSkillDetail | null>(null);
  const [skillDetailLoading, setSkillDetailLoading] = useState(false);
  const [editingSkill, setEditingSkill] = useState(false);
  /** 正在删除的个人规范名,期间禁用删除按钮 */
  const [deletingSkill, setDeletingSkill] = useState<string | null>(null);
  /** 正在保存的规范草稿 proposalId,期间禁用卡片按钮 */
  const [savingSkill, setSavingSkill] = useState<string | null>(null);
  const [triggerPosition, setTriggerPosition] = useState<TriggerPosition>(() => loadTriggerPosition());
  const [triggerDragging, setTriggerDragging] = useState(false);
  /** 是否处于「跟随最新」状态:手动上翻阅读时暂停自动滚动 */
  const [followLatest, setFollowLatest] = useState(true);
  const followLatestRef = useRef(true);
  const idSeed = useRef(1);
  const listRef = useRef<HTMLDivElement | null>(null);
  const chatScrollSnapshot = useRef<{
    top: number;
    followLatest: boolean;
    sessionKey: string | null;
  } | null>(null);
  const dragStateRef = useRef<TriggerDragState | null>(null);

  useEffect(() => {
    const handleResize = () => {
      setTriggerPosition((prev) => {
        const next = clampTriggerPosition(prev);
        saveTriggerPosition(next);
        return next;
      });
    };
    const viewport = window.visualViewport;

    window.addEventListener('resize', handleResize);
    viewport?.addEventListener('resize', handleResize);

    return () => {
      window.removeEventListener('resize', handleResize);
      viewport?.removeEventListener('resize', handleResize);
    };
  }, []);

  /**
   * 滚动到底部。
   *
   * 默认遵守跟随模式:标注员手动上翻阅读历史时不再强行拉回;
   * 主动发消息、打开面板或切换会话(force)时无条件定位到最新。
   */
  const scrollToBottom = useCallback((force = false) => {
    if (force) {
      followLatestRef.current = true;
      setFollowLatest(true);
    } else if (!followLatestRef.current) {
      return;
    }

    requestAnimationFrame(() => {
      const el = listRef.current;
      if (el) el.scrollTop = el.scrollHeight;
    });
  }, []);

  /**
   * 根据滚动位置更新跟随状态。
   *
   * 32px 容差吸收亚像素滚动与内容高度抖动;只在状态翻转时 setState,
   * 避免滚动过程中反复重渲染整棵消息列表。
   */
  const handleMessagesScroll = useCallback(() => {
    const el = listRef.current;
    if (!el) return;
    const atBottom = el.scrollHeight - el.scrollTop - el.clientHeight <= 32;
    if (followLatestRef.current !== atBottom) {
      followLatestRef.current = atBottom;
      setFollowLatest(atBottom);
    }
  }, []);

  /** 用服务端会话覆盖本地消息:打开面板、新建会话时都以服务端为准 */
  const applyConversation = useCallback(
    (conversation: AssistantConversation) => {
      setSessionKey(conversation.sessionKey);
      writeSelectedSessionKey(conversation.sessionKey);
      setMessages(buildMessagesFromConversation(conversation, idSeed));
      scrollToBottom(true);
    },
    [scrollToBottom],
  );

  /**
   * 打开面板即拉取该标注员的会话。
   *
   * 依赖为空数组:同一面板在多个作业之间切换时不重新拉取,
   * 保证「切换作业不切换消息」。优先打开上次选中的会话:
   * 服务端可能已删除或不属于当前账号,失败时退回当前会话。
   * 加载失败也不阻断提问:不带 sessionKey 时后端会自动使用当前会话。
   */
  useEffect(() => {
    let cancelled = false;
    setHistoryLoading(true);
    const storedKey = readSelectedSessionKey();
    const request = storedKey
      ? labelerApi
        .getAssistantConversationByKey(storedKey)
        .catch(() => labelerApi.getAssistantConversation())
      : labelerApi.getAssistantConversation();
    request
      .then((conversation) => {
        if (!cancelled) applyConversation(conversation);
      })
      .catch((error) => {
        if (!cancelled) console.warn('labeler assistant history load failed', error);
      })
      .finally(() => {
        if (!cancelled) setHistoryLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [applyConversation]);

  /** 刷新规范目录;失败时静默保留旧数据,不影响对话 */
  const refreshSkillLibrary = useCallback(async () => {
    try {
      setSkillLibrary(await labelerApi.listAssistantSkills());
    } catch {
      /* 规范库不可用时保持原值 */
    }
  }, []);

  /**
   * 规范库在每次打开面板、切到规范库视图时刷新一次。
   *
   * 规范是运营内容,改完 SKILL.md 不需要重启 agent;拉取失败时静默隐藏,
   * 不影响正常对话(对话链路会另行报错)。
   */
  useEffect(() => {
    if (!open) return;
    void refreshSkillLibrary();
  }, [open, refreshSkillLibrary]);

  /**
   * 打开面板时定位到最新消息。
   *
   * 历史在页面挂载时就已拉取，那时 Drawer 还没展开、容器高度为 0，
   * 设置 scrollTop 不生效；这里在展开后的第一帧再滚到底部。
   */
  useEffect(() => {
    if (!open) return;
    const frame = requestAnimationFrame(() => scrollToBottom(true));
    return () => cancelAnimationFrame(frame);
  }, [open, scrollToBottom]);

  // 规范库会卸载消息容器；重新挂载后、绘制前恢复阅读位置，避免先闪到首条。
  useLayoutEffect(() => {
    if (view !== 'chat' || !listRef.current || !chatScrollSnapshot.current) return;
    const snapshot = chatScrollSnapshot.current;
    chatScrollSnapshot.current = null;
    const follow = snapshot.sessionKey !== sessionKey || snapshot.followLatest;
    followLatestRef.current = follow;
    setFollowLatest(follow);
    listRef.current.scrollTop = follow ? listRef.current.scrollHeight : snapshot.top;
  }, [view, sessionKey]);

  /**
   * 运行中补充指令。
   *
   * 本轮 SSE 连接不能复用来发新请求：这里只把一句话排队，
   * agent 在下一个步骤边界领取，并在当前 SSE 上回传 inbox 状态。
   */
  const steer = useCallback(
    async (text: string) => {
      if (!sessionKey) {
        message.error('会话还未就绪，请关闭面板重新打开后再试。');
        return;
      }

      setSteering(true);

      try {
        await labelerApi.steerAssistant({ sessionKey, message: text });
        // 服务端在领取时才写用户消息，这里先本地挂一条，保证发完立刻可见。
        setMessages((prev) => [
          ...prev,
          {
            id: idSeed.current++,
            role: 'user',
            content: text,
            createdAt: new Date().toISOString(),
          },
        ]);
        setInput('');
        scrollToBottom(true);
      } catch (error) {
        // 409 表示本轮已结束或已收尾：提示改用普通发送，不重试。
        message.error(
          getApiErrorMessage(error, '补充指令没有被接收，请等本轮结束后重新发送。'),
        );
      } finally {
        setSteering(false);
      }
    },
    [message, scrollToBottom, sessionKey],
  );

  const send = useCallback(
    async (raw?: string) => {
      const text = (raw ?? input).trim();
      if (!text || historyLoading) return;

      // 本轮还在跑：作为补充指令排队，不新开一轮，也不打断当前 SSE。
      if (pending) {
        await steer(text);
        return;
      }
      let draftBaseline = getDraftSnapshot?.();
      const now = new Date();
      const time = now.toISOString();
      const userMsg: AssistantMessage = {
        id: idSeed.current++,
        role: 'user',
        content: text,
        createdAt: time,
      };
      const assistantId = idSeed.current++;
      const assistantMsg: AssistantMessage = {
        id: assistantId,
        role: 'assistant',
        content: '',
        createdAt: new Date().toISOString(),
        streaming: true,
      };
      const history = messages.map((msg) => ({ role: msg.role, content: msg.content }));
      setMessages((prev) => [...prev, userMsg, assistantMsg]);
      setInput('');
      setPending(true);
      scrollToBottom(true);
      const controller = new AbortController();
      activeStream.current = controller;
      const timeoutId = window.setTimeout(() => controller.abort(), ASSISTANT_STREAM_TIMEOUT_MS);
      try {
        await labelerApi.streamAssistant(
          item.assignmentId,
          { question: text, history, sessionKey: sessionKey ?? undefined },
          {
            signal: controller.signal,
            onContextRequest: (event) => {
              const current = liveContext.current;
              const draft = current.getDraftSnapshot?.();
              if (!draft || current.item.assignmentId !== event.assignmentId || current.item.itemId !== event.itemId
                  || draft.assignmentId !== event.assignmentId || draft.itemId !== event.itemId
                  || draft.schemaDigest !== item.schemaDigest) {
                message.error('作业或模板已切换，请在当前作业重新提问。');
                controller.abort();
                return;
              }
              const captured = snapshotDraft(draft);
              // 先绑定工具组使用的版本，后续编辑仍由字段应用冲突检查拦截。
              draftBaseline = captured;
              void labelerApi.refreshAssistantContext({ requestId: event.requestId, sessionKey: event.sessionKey,
                assignmentId: event.assignmentId, draftAnswer: captured.values, schemaDigest: captured.schemaDigest }, controller.signal)
                .catch((error: unknown) => {
                  if (!controller.signal.aborted) message.error(getApiErrorMessage(error, '上下文刷新失败，请重新提问。'));
                  controller.abort();
                });
            },
            onContextRefreshed: () => setMessages(prev => prev.map(msg => msg.id === assistantId
              ? { ...msg, contextRefreshes: (msg.contextRefreshes ?? 0) + 1 } : msg)),
            onSubagentNotice: (event) => {
              setMessages(prev => prev.map(msg => msg.id === assistantId
                ? { ...msg, notices: [...(msg.notices ?? []).filter(n => n.taskId !== event.taskId || n.activation !== event.activation), event] }
                : msg));
              scrollToBottom();
            },
            onDelta: (delta) => {
              setMessages((prev) =>
                prev.map((msg) =>
                  msg.id === assistantId
                    ? { ...msg, content: msg.content + delta, streaming: false }
                    : msg,
                ),
              );
              scrollToBottom();
            },
            onDone: () => {
              setMessages((prev) =>
                prev.map((msg) =>
                  msg.id === assistantId ? { ...msg, streaming: false } : msg,
                ),
              );
            },
            onTool: (event) => {
              setMessages((prev) =>
                prev.map((msg) => {
                  if (msg.id !== assistantId) return msg;
                  const next: AssistantMessage = {
                    ...msg,
                    tools: upsertToolActivity(msg.tools, event),
                  };
                  // 工具结束时同步关闭它的问答卡片（超时/中断也走这条路径）。
                  if (event.status !== 'running' && msg.question?.callId === event.callId) {
                    next.question = null;
                  }
                  return next;
                }),
              );
              scrollToBottom();
            },
            onQuestion: (event) => {
              setMessages((prev) =>
                prev.map((msg) =>
                  msg.id === assistantId ? { ...msg, question: event } : msg,
                ),
              );
              scrollToBottom();
            },
            onSkill: (event) => {
              setMessages((prev) =>
                prev.map((msg) =>
                  msg.id === assistantId
                    ? { ...msg, skills: [...(msg.skills ?? []), event] }
                    : msg,
                ),
              );
            },
            onSkillProposal: (event) => {
              setMessages((prev) =>
                prev.map((msg) =>
                  msg.id === assistantId
                    ? { ...msg, skillProposals: [...(msg.skillProposals ?? []), event] }
                    : msg,
                ),
              );
              scrollToBottom();
            },
            onPatch: (event) => {
              setMessages((prev) =>
                prev.map((msg) =>
                  msg.id === assistantId
                    ? { ...msg, patches: [...(msg.patches ?? []), { ...event, draftBaseline: draftBaseline ? snapshotDraft(draftBaseline) : undefined }] }
                    : msg,
                ),
              );
              scrollToBottom();
            },
            onUsage: (event) => {
              setMessages((prev) =>
                prev.map((msg) =>
                  msg.id === assistantId ? { ...msg, usage: event } : msg,
                ),
              );
            },
            onInbox: (event) => {
              setMessages((prev) =>
                prev.map((msg) =>
                  msg.id === assistantId
                    ? { ...msg, inbox: mergeInboxEvent(msg.inbox, event) }
                    : msg,
                ),
              );
              scrollToBottom();
            },
          },
        );
      } catch (error) {
        const isAbort = error instanceof DOMException && error.name === 'AbortError';
        const fallbackText = isAbort ? 'AI 助手响应超时,请重新发送。' : 'AI 助手请求失败,请稍后重试。';
        message.error(error instanceof Error && !isAbort ? error.message : fallbackText);
        setMessages((prev) =>
          prev.map((msg) =>
            msg.id === assistantId
              ? {
                ...msg,
                content: msg.content || fallbackText,
                streaming: false,
                failed: true,
              }
              : msg,
          ),
        );
      } finally {
        window.clearTimeout(timeoutId);
        if (activeStream.current === controller) activeStream.current = null;
        setMessages((prev) =>
          prev.map((msg) =>
            msg.id === assistantId ? { ...msg, streaming: false } : msg,
          ),
        );
        setPending(false);
        scrollToBottom();
      }
    },
    [getDraftSnapshot, historyLoading, input, item.assignmentId, item.itemId, item.schemaDigest, message, messages, pending, scrollToBottom, sessionKey, steer],
  );

  /**
   * 提交主动提问的答案。
   *
   * 本轮回答仍在同一个 SSE 流上生成，因此答案必须走独立接口；
   * 提交成功后把卡片收起，并在气泡里留一行已答摘要，方便回看。
   */
  const answerQuestion = useCallback(
    async (messageId: number, answers: AssistantAnswerItem[], skipped: boolean) => {
      const target = messages.find((msg) => msg.id === messageId);
      const question = target?.question;

      if (!question) return;

      if (!sessionKey) {
        message.error('会话还未就绪，请关闭面板重新打开后再试。');
        return;
      }

      setSubmittingQuestion(true);

      try {
        await labelerApi.answerAssistantQuestion({
          sessionKey,
          requestId: question.requestId,
          answers,
          skipped,
        });
        setMessages((prev) =>
          prev.map((msg) =>
            msg.id === messageId
              ? {
                ...msg,
                question: null,
                answeredSummary: skipped ? '已跳过这次提问' : summarizeAnswers(question, answers),
              }
              : msg,
          ),
        );
      } catch (error) {
        message.error(getApiErrorMessage(error, '提交回答失败，请重试。'));
      } finally {
        setSubmittingQuestion(false);
        scrollToBottom();
      }
    },
    [message, messages, scrollToBottom, sessionKey],
  );

  /**
   * 处理一组字段建议。
   *
   * 先让后端写审计，拿到成功响应后才合入草稿：agent 没有写权限，
   * 真正的写入发生在这里，并由 annotation 页的重保存链路处理校验。
   */
  const decidePatch = useCallback(
    async (messageId: number, patch: AssistantPatchEvent, decision: 'apply' | 'reject' | 'undo') => {
      if (!sessionKey || applyingPatch.current) return;
      const transaction = undoPatches.current.get(patch.proposalId);
      const expected = decision === 'undo' ? transaction?.after : patch.draftBaseline;
      if (decision !== 'reject' && (!onApplyPatches || !expected || !matchesDraft(getDraftSnapshot?.(), expected))) {
        message.warning('草稿、题目或模板已变化，无法安全应用或撤销，请重新让助手检查当前草稿。');
        return;
      }
      applyingPatch.current = true;
      setDecidingPatch(patch.proposalId);
      try {
        await labelerApi.decideAssistantPatch({ assignmentId: item.assignmentId, sessionKey,
          proposalId: patch.proposalId, callId: patch.callId, decision,
          fieldPaths: patch.items.map((entry) => entry.fieldPath) });
        if (decision !== 'reject' && expected && onApplyPatches) {
          const changes = decision === 'undo' && transaction
            ? reverseChanges(transaction.before, patch.items.map((entry) => entry.fieldPath)) : patch.items;
          // 网络等待期间仍允许人工编辑，因此审计返回后必须在答题页再次原子校验。
          const applied = onApplyPatches(changes, expected);
          if (!applied) {
            await labelerApi.decideAssistantPatch({ assignmentId: item.assignmentId, sessionKey,
              proposalId: patch.proposalId, callId: patch.callId, decision: 'conflict',
              fieldPaths: patch.items.map((entry) => entry.fieldPath) });
            message.warning('等待确认时草稿发生变化，本次未覆盖任何字段，请重新检查。');
            return;
          }
          if (decision === 'apply') undoPatches.current.set(patch.proposalId, { before: snapshotDraft(expected), after: applied });
          else undoPatches.current.delete(patch.proposalId);
          message.success(decision === 'undo' ? '已撤销本组建议，草稿沿用原有保存流程。' : '已应用本组建议，可撤销；草稿沿用原有保存流程。');
        }
        setMessages((prev) => prev.map((msg) => msg.id === messageId ? {
          ...msg, patchDecisions: { ...(msg.patchDecisions ?? {}), [patch.proposalId]: decision === 'apply' ? 'applied' : decision === 'undo' ? 'undone' : 'rejected' },
        } : msg));
      } catch (error) {
        message.error(getApiErrorMessage(error, '字段建议决策失败，请核实后重试。'));
      } finally { applyingPatch.current = false; setDecidingPatch(null); scrollToBottom(); }
    },
    [getDraftSnapshot, item.assignmentId, message, onApplyPatches, scrollToBottom, sessionKey],
  );

  /**
   * 新建对话:在服务端创建一条新会话,旧会话仍然保留。
   * 不删除旧数据,避免标注员误点后丢失历史。
   */
  const startNewConversation = useCallback(async () => {
    if (pending || creatingConversation || deletingConversation) return;
    setCreatingConversation(true);
    try {
      const conversation = await labelerApi.createAssistantConversation();
      writeSelectedSessionKey(conversation.sessionKey);
      setSessionKey(conversation.sessionKey);
      setMessages([]);
    } catch (error) {
      message.error(getApiErrorMessage(error, '新建对话失败,请稍后重试。'));
    } finally {
      setCreatingConversation(false);
    }
  }, [creatingConversation, deletingConversation, message, pending]);

  /** 历史对话列表:只在打开下拉时刷新,避免面板每次渲染都打一次接口 */
  const refreshConversations = useCallback(async () => {
    const version = ++conversationListVersion.current;
    setConversationListLoading(true);
    try {
      const records = await labelerApi.listAssistantConversations();
      if (version === conversationListVersion.current) setConversations(records);
    } catch (error) {
      console.warn('labeler assistant conversation list load failed', error);
    } finally {
      if (version === conversationListVersion.current) setConversationListLoading(false);
    }
  }, []);

  const handleConversationListOpenChange = useCallback(
    (next: boolean) => {
      setConversationListOpen(next);
      if (next) void refreshConversations();
    },
    [refreshConversations],
  );

  /** 切到另一条历史会话;同一标注员的不同作业共享同一条会话 */
  const openConversation = useCallback(
    async (key: string) => {
      setConversationListOpen(false);
      if (pending || historyLoading || deletingConversation || key === sessionKey) return;
      setHistoryLoading(true);
      try {
        applyConversation(await labelerApi.getAssistantConversationByKey(key));
      } catch (error) {
        message.error(getApiErrorMessage(error, '打开历史对话失败,请稍后重试。'));
      } finally {
        setHistoryLoading(false);
      }
    },
    [applyConversation, deletingConversation, historyLoading, message, pending, sessionKey],
  );

  const deleteConversation = useCallback(async (key: string) => {
    if (pending || historyLoading || creatingConversation || deletingConversation) return;
    const current = key === sessionKey;
    setDeletingConversation(key);
    if (current) setHistoryLoading(true);
    try {
      await labelerApi.deleteAssistantConversation(key);
      // 使删除前发出的列表请求失效，避免旧响应把已删除会话重新填回列表。
      conversationListVersion.current++;
      setConversationListLoading(false);
      setConversations((prev) => prev.filter((entry) => entry.sessionKey !== key));
      if (current) {
        writeSelectedSessionKey(null);
        setSessionKey(null);
        setMessages([]);
        undoPatches.current.clear();
        try {
          applyConversation(await labelerApi.getAssistantConversation());
        } catch (error) {
          message.warning(getApiErrorMessage(error, '对话已删除，加载新对话失败，请重新打开助手。'));
        }
      }
      message.success('对话已删除');
    } catch (error) {
      message.error(getApiErrorMessage(error, '删除对话失败，请稍后重试。'));
      throw error; // 保持确认框打开，不把请求失败伪装成已删除。
    } finally {
      setDeletingConversation(null);
      if (current) setHistoryLoading(false);
    }
  }, [applyConversation, creatingConversation, deletingConversation, historyLoading, message, pending, sessionKey]);

  const conversationMenuItems = useMemo(() => {
    if (conversations.length === 0) {
      return [
        {
          key: '__placeholder__',
          disabled: true,
          label: conversationListLoading ? '正在加载历史对话…' : '暂无历史对话',
        },
      ];
    }
    return conversations.map((conversation) => {
      const text =
        conversation.title?.trim() ||
        conversation.lastMessagePreview?.trim() ||
        '未命名对话';
      const active = conversation.sessionKey === sessionKey;
      return {
        key: conversation.sessionKey,
        label: (
          <div className={`labeler-assistant-history-item${active ? ' is-active' : ''}`}>
            <div className="labeler-assistant-history-content">
              <span className="labeler-assistant-history-title">{text}</span>
              <span className="labeler-assistant-history-meta">
                {active ? '当前 · ' : ''}
                {formatConversationTime(conversation.updatedAt)} · {conversation.turnCount} 轮
              </span>
            </div>
            <Button
              type="text"
              size="small"
              danger
              className="labeler-assistant-history-delete"
              icon={<DeleteOutlined />}
              aria-label={`删除对话：${text}`}
              title="删除对话"
              disabled={pending || historyLoading || creatingConversation || !!deletingConversation || !!decidingPatch || !!savingSkill || submittingQuestion}
              onKeyDown={(event) => event.stopPropagation()}
              onClick={(event) => {
                event.stopPropagation();
                setConversationListOpen(false);
                modal.confirm({
                  title: '删除这段对话？',
                  content: '删除后将从历史记录和历史检索中移除，不影响标注草稿或个人规范。',
                  okText: '删除',
                  cancelText: '取消',
                  okButtonProps: { danger: true },
                  onOk: () => deleteConversation(conversation.sessionKey),
                });
              }}
            />
          </div>
        ),
      };
    });
  }, [conversationListLoading, conversations, creatingConversation, decidingPatch, deleteConversation,
    deletingConversation, historyLoading, modal, pending, savingSkill, sessionKey, submittingQuestion]);

  /** 切到对话/规范库;进入规范库时刷新一次目录 */
  const toggleView = useCallback(() => {
    if (view === 'library') {
      setSkillDetailName(null);
      setView('chat');
      return;
    }
    chatScrollSnapshot.current = {
      top: listRef.current?.scrollTop ?? 0,
      followLatest: followLatestRef.current,
      sessionKey,
    };
    void refreshSkillLibrary();
    setView('library');
  }, [refreshSkillLibrary, sessionKey, view]);

  /** 规范库分组:个人规范与团队规范分开,搜索词只匹配名称/说明/适用场景 */
  const skillGroups = useMemo(() => {
    const keyword = skillQuery.trim().toLowerCase();
    const matches = (skill: AssistantSkillSummary) => {
      if (!keyword) return true;
      return [skill.name, skill.description ?? '', skill.whenToUse ?? ''].some((text) =>
        text.toLowerCase().includes(keyword),
      );
    };
    return {
      mine: skillLibrary.filter((skill) => skill.source === 'mine' && matches(skill)),
      team: skillLibrary.filter((skill) => skill.source !== 'mine' && matches(skill)),
    };
  }, [skillLibrary, skillQuery]);

  // 快捷栏固定展示两个系统规范，个人规范统一从完整规范库进入。
  const quickSkills = useMemo(() => skillLibrary.filter((skill) =>
    skill.source !== 'mine' && BUILTIN_SKILL_SHORTCUTS.has(skill.name)), [skillLibrary]);

  const headerExtra = useMemo(
    () => (
      <div className="labeler-assistant-header-extra">
        <Tooltip title={view === 'library' ? '返回对话' : '规范库'}>
          <Button
            type="text"
            size="small"
            className={view === 'library' ? 'is-active' : undefined}
            icon={view === 'library' ? <MessageOutlined /> : <ReadOutlined />}
            onClick={toggleView}
          />
        </Tooltip>
        <Dropdown
          open={conversationListOpen}
          onOpenChange={handleConversationListOpenChange}
          trigger={['click']}
          placement="bottomRight"
          menu={{
            items: conversationMenuItems,
            onClick: ({ key }) => {
              if (key.startsWith('__')) return;
              void openConversation(key);
            },
          }}
        >
          <Tooltip title="历史对话">
            <Button
              type="text"
              size="small"
              icon={<HistoryOutlined />}
              disabled={pending || creatingConversation || !!deletingConversation}
            />
          </Tooltip>
        </Dropdown>
        <Tooltip title="新建对话">
          <Button
            type="text"
            size="small"
            icon={<PlusOutlined />}
            disabled={pending || creatingConversation || historyLoading || !!deletingConversation}
            onClick={() => void startNewConversation()}
          />
        </Tooltip>
      </div>
    ),
    [
      conversationListOpen,
      conversationMenuItems,
      creatingConversation,
      deletingConversation,
      handleConversationListOpenChange,
      historyLoading,
      openConversation,
      pending,
      startNewConversation,
      toggleView,
      view,
    ],
  );

  /** 点规范库:把 /规范名 插到问题最前面,用户补充问题后发送 */
  const insertSkill = useCallback((name: string) => {
    setInput((prev) => (prev.trimStart().startsWith('/') ? prev : `/${name} ${prev}`));
  }, []);

  /** 打开规范详情;详情只用于预览,不会写进对话上下文 */
  const openSkillDetail = useCallback(
    async (name: string) => {
      setSkillDetailName(name);
      setEditingSkill(false);
      setSkillDetail(null);
      setSkillDetailLoading(true);
      try {
        setSkillDetail(await labelerApi.getAssistantSkill(name));
      } catch (error) {
        setSkillDetailName(null);
        message.error(getApiErrorMessage(error, '加载规范详情失败,请重试。'));
      } finally {
        setSkillDetailLoading(false);
      }
    },
    [message],
  );

  /** 在对话中使用某条规范:切回对话并把 /规范名 插进输入框 */
  const useSkillInChat = useCallback(
    (name: string) => {
      setView('chat');
      setSkillDetailName(null);
      setSkillDetail(null);
      insertSkill(name);
    },
    [insertSkill],
  );

  /** 删除个人规范;团队规范不会渲染删除入口,后端也会再拦一次 */
  const removeSkill = useCallback(
    async (name: string) => {
      if (!sessionKey) {
        message.error('会话还未就绪，请关闭面板重新打开后再试。');
        return;
      }
      setDeletingSkill(name);
      try {
        await labelerApi.deleteAssistantSkill(name, item.assignmentId, sessionKey);
        message.success(`已删除规范 /${name}`);
        setSkillDetailName(null);
        setSkillDetail(null);
        await refreshSkillLibrary();
      } catch (error) {
        message.error(getApiErrorMessage(error, '删除规范失败,请重试。'));
      } finally {
        setDeletingSkill(null);
      }
    },
    [item.assignmentId, message, refreshSkillLibrary, sessionKey],
  );

  /**
   * 保存规范草稿。
   *
   * 助手只提交草稿;真正写盘发生在这里,由后端校验会话与作业归属后发起,
   * 写入成功后刷新规范库,让新规范立刻可用。
   */
  const saveSkillProposal = useCallback(
    async (messageId: number, proposal: AssistantSkillProposalEvent) => {
      if (!sessionKey) {
        message.error('会话还未就绪，请关闭面板重新打开后再试。');
        return;
      }
      if (!proposal.baseVersion) {
        message.error('旧规范草稿缺少基础版本，请重新生成。');
        return;
      }
      setSavingSkill(proposal.proposalId);
      try {
        await labelerApi.saveAssistantSkill({
          assignmentId: item.assignmentId,
          sessionKey,
          name: proposal.name,
          description: proposal.description,
          whenToUse: proposal.whenToUse ?? undefined,
          content: proposal.content,
          baseVersion: proposal.baseVersion ?? '',
        });
        setMessages((prev) =>
          prev.map((msg) =>
            msg.id === messageId
              ? {
                ...msg,
                skillProposalDecisions: {
                  ...(msg.skillProposalDecisions ?? {}),
                  [proposal.proposalId]: 'saved',
                },
              }
              : msg,
          ),
        );
        message.success(`已保存到我的规范库：/${proposal.name}`);
        await refreshSkillLibrary();
      } catch (error) {
        message.error(getApiErrorMessage(error, '保存规范失败,请重试。'));
      } finally {
        setSavingSkill(null);
        scrollToBottom();
      }
    },
    [item.assignmentId, message, refreshSkillLibrary, scrollToBottom, sessionKey],
  );

  /** 忽略规范草稿:只在本地置灰,不调接口也不写审计 */
  const dismissSkillProposal = useCallback((messageId: number, proposalId: string) => {
    setMessages((prev) =>
      prev.map((msg) =>
        msg.id === messageId
          ? {
            ...msg,
            skillProposalDecisions: {
              ...(msg.skillProposalDecisions ?? {}),
              [proposalId]: 'dismissed',
            },
          }
          : msg,
      ),
    );
  }, []);

  const copyToClipboard = useCallback(
    (text: string) => {
      const fallback = () => {
        const ta = document.createElement('textarea');
        ta.value = text;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.select();
        try {
          document.execCommand('copy');
          message.success('已复制到剪贴板');
        } finally {
          document.body.removeChild(ta);
        }
      };
      if (navigator.clipboard?.writeText) {
        navigator.clipboard
          .writeText(text)
          .then(() => message.success('已复制到剪贴板'))
          .catch(fallback);
      } else {
        fallback();
      }
    },
    [message],
  );

  const handleTriggerPointerDown = useCallback(
    (event: PointerEvent<HTMLButtonElement>) => {
      if (event.button !== 0) return;
      dragStateRef.current = {
        pointerId: event.pointerId,
        startClientX: event.clientX,
        startClientY: event.clientY,
        startX: triggerPosition.x,
        startY: triggerPosition.y,
        moved: false,
      };
      event.currentTarget.setPointerCapture(event.pointerId);
      setTriggerDragging(true);
    },
    [triggerPosition.x, triggerPosition.y],
  );

  const handleTriggerPointerMove = useCallback((event: PointerEvent<HTMLButtonElement>) => {
    const dragState = dragStateRef.current;
    if (!dragState || dragState.pointerId !== event.pointerId) return;
    const deltaX = event.clientX - dragState.startClientX;
    const deltaY = event.clientY - dragState.startClientY;
    if (
      !dragState.moved &&
      Math.hypot(deltaX, deltaY) >= ASSISTANT_TRIGGER_DRAG_THRESHOLD
    ) {
      dragState.moved = true;
    }
    setTriggerPosition(
      clampTriggerPosition({
        x: dragState.startX + deltaX,
        y: dragState.startY + deltaY,
      }),
    );
  }, []);

  const handleTriggerPointerEnd = useCallback((event: PointerEvent<HTMLButtonElement>) => {
    const dragState = dragStateRef.current;
    if (!dragState || dragState.pointerId !== event.pointerId) return;
    if (event.currentTarget.hasPointerCapture(event.pointerId)) {
      event.currentTarget.releasePointerCapture(event.pointerId);
    }
    setTriggerDragging(false);
    setTriggerPosition((prev) => {
      const next = clampTriggerPosition(prev);
      saveTriggerPosition(next);
      return next;
    });
  }, []);

  const handleTriggerClick = useCallback((event: MouseEvent<HTMLButtonElement>) => {
    const dragged = dragStateRef.current?.moved === true;
    dragStateRef.current = null;
    if (dragged) {
      event.preventDefault();
      event.stopPropagation();
      return;
    }
    setOpen(true);
  }, []);

  const triggerButton = (
    <button
      type="button"
      className={`labeler-assistant-trigger${triggerDragging ? ' is-dragging' : ''}`}
      style={{
        left: triggerPosition.x,
        top: triggerPosition.y,
      }}
      onPointerDown={handleTriggerPointerDown}
      onPointerMove={handleTriggerPointerMove}
      onPointerUp={handleTriggerPointerEnd}
      onPointerCancel={handleTriggerPointerEnd}
      onClick={handleTriggerClick}
      aria-label="打开 AI 标注助手"
    >
      <AiAssistantIcon style={{ fontSize: 22 }} />
    </button>
  );

  return (
    <>
      {/* 浮动入口按钮:右下角悬浮,内容不滚动跟随 */}
      {typeof document === 'undefined' ? triggerButton : createPortal(triggerButton, document.body)}

      <Drawer
        title={
          <span className="labeler-assistant-title">
            <AiAssistantIcon /> AI 标注助手
          </span>
        }
        open={open}
        width={400}
        onClose={() => setOpen(false)}
        closeIcon={<CloseOutlined />}
        extra={headerExtra}
        // 动画结束后再滚一次：首帧可能还在布局，避免停在顶部
        afterOpenChange={(visible) => {
          if (visible) scrollToBottom(true);
        }}
        styles={{ body: { padding: 0, display: 'flex', flexDirection: 'column' } }}
        rootClassName="labeler-assistant-drawer"
      >
        {view === 'library' ? (
          /* 规范库视图：团队规范只读，个人规范可删除；正文只预览，不占对话上下文 */
          <div className="labeler-assistant-library">
            <div className="labeler-assistant-library-toolbar">
              <Input
                allowClear
                size="small"
                prefix={<SearchOutlined />}
                placeholder="搜索规范名称、用途或适用场景"
                value={skillQuery}
                onChange={(event) => setSkillQuery(event.target.value)}
              />
              <Button
                size="small"
                icon={<PlusOutlined />}
                onClick={() => {
                  setView('chat');
                  setInput('帮我把下面的判断口径整理成我的规范：');
                }}
              >
                对话创建
              </Button>
            </div>

            <div className="labeler-assistant-library-scroll">
              {skillDetailName ? (
                skillDetailLoading ? (
                  <div className="labeler-assistant-library-loading">
                    <Spin size="small" /> 正在加载规范…
                  </div>
                ) : skillDetail ? (
                  <div className="labeler-assistant-library-detail">
                    <button
                      type="button"
                      className="labeler-assistant-library-back"
                      onClick={() => {
                        setSkillDetailName(null);
                        setSkillDetail(null);
                      }}
                    >
                      <ArrowLeftOutlined /> 返回规范库
                    </button>
                    <div className="labeler-assistant-library-detail-head">
                      <span className="labeler-assistant-library-name">/{skillDetail.name}</span>
                      <span
                        className={`labeler-assistant-library-badge${skillDetail.source === 'mine' ? ' is-mine' : ''}`}
                      >
                        {skillDetail.source === 'mine' ? '个人规范' : '团队规范'}
                      </span>
                    </div>
                    <p className="labeler-assistant-library-desc">版本：{skillDetail.version?.slice(0, 12) ?? '未知'}</p>
                    {skillDetail.description ? (
                      <p className="labeler-assistant-library-desc">{skillDetail.description}</p>
                    ) : null}
                    {skillDetail.whenToUse ? (
                      <p className="labeler-assistant-library-when">适用：{skillDetail.whenToUse}</p>
                    ) : null}
                    {editingSkill && skillDetail.source === 'mine' ? (
                      <AssistantSkillEditor key={`${skillDetail.name}:${skillDetail.version}`} detail={skillDetail}
                        onCancel={() => setEditingSkill(false)} onSave={async (changes) => {
                          if (!sessionKey) throw new Error('会话未就绪，请重新打开面板。');
                          await labelerApi.saveAssistantSkill({ assignmentId: item.assignmentId, sessionKey,
                            name: skillDetail.name, baseVersion: skillDetail.version, ...changes });
                          setEditingSkill(false);
                          setSkillDetail(await labelerApi.getAssistantSkill(skillDetail.name));
                          await refreshSkillLibrary();
                          message.success('规范已保存');
                        }} />
                    ) : <div className="labeler-assistant-library-content">
                      <AssistantMarkdown source={skillDetail.content} />
                    </div>}
                    <div className="labeler-assistant-library-actions">
                      <Button
                        type="primary"
                        size="small"
                        icon={<SendOutlined />}
                        disabled={pending || historyLoading}
                        onClick={() => useSkillInChat(skillDetail.name)}
                      >
                        在对话中使用
                      </Button>
                      {skillDetail.source === 'mine' && !editingSkill ? <Button size="small"
                        disabled={!skillDetail.version || pending} onClick={() => setEditingSkill(true)}>编辑规范</Button> : null}
                      {skillDetail.source === 'mine' ? (
                        <Popconfirm
                          title={`删除规范 /${skillDetail.name}？`}
                          description="只会删除你自己的规范，删除后无法恢复。"
                          okText="删除"
                          okButtonProps={{ danger: true }}
                          cancelText="取消"
                          onConfirm={() => void removeSkill(skillDetail.name)}
                        >
                          <Button
                            danger
                            size="small"
                            icon={<DeleteOutlined />}
                            loading={deletingSkill === skillDetail.name}
                          >
                            删除
                          </Button>
                        </Popconfirm>
                      ) : null}
                    </div>
                  </div>
                ) : null
              ) : (
                <>
                  {[
                    {
                      key: 'mine',
                      title: '我的规范',
                      items: skillGroups.mine,
                      hint: '在对话里让助手「把这条记成规范」，确认草稿卡片后就会出现在这里。',
                    },
                    {
                      key: 'team',
                      title: '团队规范',
                      items: skillGroups.team,
                      hint: '',
                    },
                  ].map((group) => (
                    <div key={group.key} className="labeler-assistant-library-group">
                      <div className="labeler-assistant-library-group-title">
                        {group.title}
                        <span>{group.items.length}</span>
                      </div>
                      {group.items.length ? (
                        group.items.map((skill) => (
                          <button
                            type="button"
                            key={skill.name}
                            className="labeler-assistant-library-item"
                            onClick={() => void openSkillDetail(skill.name)}
                          >
                            <span className="labeler-assistant-library-item-head">
                              <span className="labeler-assistant-library-name">/{skill.name}</span>
                              {skill.source === 'mine' ? (
                                <span className="labeler-assistant-library-badge is-mine">个人</span>
                              ) : null}
                            </span>
                            <span className="labeler-assistant-library-desc">
                              {skill.description?.trim() || '暂无说明'}
                            </span>
                          </button>
                        ))
                      ) : (
                        <p className="labeler-assistant-library-empty">
                          {group.hint || (skillQuery.trim() ? '没有匹配的规范' : '暂无团队规范')}
                        </p>
                      )}
                    </div>
                  ))}
                </>
              )}
            </div>
          </div>
        ) : (
          <>
            {/* 顶部说明:让标注员清楚助手能做什么、不能做什么 */}
            <div className="labeler-assistant-tip">
              <ThunderboltFilled style={{ color: 'var(--lh-primary)' }} />
              <span>
                助手可以解释题目、Schema 字段和判断思路,只给参考。
                <Typography.Text strong>字段建议需你确认后才填入草稿</Typography.Text>,
                不会自动提交。对话跟随账号,切换作业不会丢失。
              </span>
            </div>

            {item.status === 'returned' ? (
              <div className="labeler-assistant-rework">
                <span>当前题目已打回，可对照人工意见定向修改。</span>
                <Button size="small" disabled={pending || historyLoading || item.editable === false}
                  onClick={() => send('请读取本次人工打回意见，对照原提交答案和当前草稿，指出需要修改的字段、原因和依据，只针对这些问题给出待确认建议；意见不明确时先向我确认。')}>
                  针对打回意见帮我修改
                </Button>
              </div>
            ) : null}

            {/* 消息列表:外层负责定位「回到最新」按钮,内层负责滚动 */}
            <div className="labeler-assistant-msg-scroll">
              <div className="labeler-assistant-messages" ref={listRef} onScroll={handleMessagesScroll}>
                {historyLoading ? (
                  <div className="labeler-assistant-empty">
                    <p className="labeler-assistant-empty-title">
                      <Spin size="small" style={{ marginRight: 8 }} />
                      正在加载历史对话…
                    </p>
                  </div>
                ) : messages.length === 0 ? (
                  <div className="labeler-assistant-empty">
                    <p className="labeler-assistant-empty-title">还没有对话,试试这些问题:</p>
                    <div className="labeler-assistant-suggestions">
                      {SUGGESTED_PROMPTS.map((prompt) => (
                        <button
                          key={prompt}
                          type="button"
                          className="labeler-assistant-suggestion"
                          onClick={() => send(prompt)}
                        >
                          {prompt}
                        </button>
                      ))}
                    </div>
                  </div>
                ) : (
                  messages.map((msg) => (
                    <div
                      key={msg.id}
                      className={`labeler-assistant-msg is-${msg.role}`}
                    >
                      <div className="labeler-assistant-msg-meta">
                        <span>{msg.role === 'user' ? '我' : 'AI 助手'}</span>
                        <span>{formatHHmm(msg.createdAt)}</span>
                      </div>
                      {msg.role === 'assistant' && msg.skills?.length ? (
                        <div className="labeler-assistant-skill-chips">
                          {msg.skills.map((skill, index) => (
                            <span
                              className="labeler-assistant-skill-chip"
                              key={`${skill.name}-${index}`}
                            >
                              规范 · {skill.name}
                            </span>
                          ))}
                        </div>
                      ) : null}
                      {msg.role === 'assistant' && msg.tools?.length ? (
                        <AssistantToolList tools={msg.tools} />
                      ) : null}
                      <div
                        className={[
                          'labeler-assistant-msg-bubble',
                          msg.role === 'assistant' && msg.streaming && !msg.content ? 'is-thinking' : '',
                          msg.failed ? 'is-error' : '',
                        ].filter(Boolean).join(' ')}
                      >
                        {msg.role === 'assistant' && msg.streaming && !msg.content ? (
                          <span className="labeler-assistant-dots">
                            <i />
                            <i />
                            <i />
                          </span>
                        ) : msg.role === 'assistant' ? (
                          <AssistantMarkdown source={msg.content} />
                        ) : (
                          msg.content
                        )}
                      </div>
                      {msg.role === 'assistant' && msg.usage ? (
                        <div className="labeler-assistant-usage">{formatUsage(msg.usage)}</div>
                      ) : null}
                      {msg.contextRefreshes ? <div className="labeler-assistant-inbox">已同步最新作业草稿 · {msg.contextRefreshes} 次</div> : null}
                      {msg.notices?.map(notice => (
                        <details className="labeler-assistant-skill-proposal" key={`${notice.taskId}:${notice.activation}`}>
                          <summary>子任务通知 · {notice.profile} · {notice.status} · 第 {notice.activation} 次执行</summary>
                          <AssistantMarkdown source={notice.result} />
                        </details>
                      ))}
                      {msg.role === 'assistant' && msg.inbox?.length ? (
                        <div className="labeler-assistant-inbox">
                          {msg.inbox.map((item) => (
                            <div
                              key={item.messageId}
                              className={`labeler-assistant-inbox-item is-${item.state}`}
                            >
                              <span className="labeler-assistant-inbox-state">
                                {inboxStateLabel(item.state)}
                              </span>
                              {item.text ? (
                                <span className="labeler-assistant-inbox-text">{item.text}</span>
                              ) : null}
                            </div>
                          ))}
                        </div>
                      ) : null}
                      {msg.role === 'assistant' && msg.patches?.length ? (
                        <div className="labeler-assistant-patches">
                          {msg.patches.map((patch) => (
                            <AssistantPatchCard
                              key={patch.proposalId}
                              patch={patch}
                              decision={msg.patchDecisions?.[patch.proposalId]}
                              deciding={decidingPatch === patch.proposalId}
                              disabled={pending}
                              onApply={() => void decidePatch(msg.id, patch, 'apply')}
                              onReject={() => void decidePatch(msg.id, patch, 'reject')}
                              onUndo={() => void decidePatch(msg.id, patch, 'undo')}
                              canUndo={undoPatches.current.has(patch.proposalId)}
                            />
                          ))}
                        </div>
                      ) : null}
                      {msg.role === 'assistant' && msg.skillProposals?.length ? (
                        <div className="labeler-assistant-patches">
                          {msg.skillProposals.map((proposal) => (
                            <AssistantSkillProposalCard
                              key={proposal.proposalId}
                              proposal={proposal}
                              decision={msg.skillProposalDecisions?.[proposal.proposalId]}
                              saving={savingSkill === proposal.proposalId}
                              disabled={pending}
                              onSave={() => void saveSkillProposal(msg.id, proposal)}
                              onDismiss={() => dismissSkillProposal(msg.id, proposal.proposalId)}
                            />
                          ))}
                        </div>
                      ) : null}
                      {msg.role === 'assistant' && msg.question ? (
                        <AssistantQuestionCard
                          question={msg.question}
                          submitting={submittingQuestion}
                          onSubmit={(answers, skipped) =>
                            void answerQuestion(msg.id, answers, skipped)}
                        />
                      ) : null}
                      {msg.role === 'assistant' && msg.answeredSummary ? (
                        <div className="labeler-assistant-answered">
                          已回答：{msg.answeredSummary}
                        </div>
                      ) : null}
                      {msg.role === 'assistant' && (
                        <div className="labeler-assistant-msg-actions">
                          <Button
                            type="link"
                            size="small"
                            icon={<CopyOutlined />}
                            onClick={() => copyToClipboard(msg.content)}
                          >
                            复制为参考
                          </Button>
                        </div>
                      )}
                    </div>
                  ))
                )}
              </div>
              {!followLatest && !historyLoading ? (
                <button
                  type="button"
                  className="labeler-assistant-scroll-latest"
                  onClick={() => scrollToBottom(true)}
                >
                  <DownOutlined /> 最新消息
                </button>
              ) : null}
            </div>

            {/* 系统规范快捷入口；省略号打开完整规范库，避免个人规范撑高输入区。 */}
            {skillLibrary.length > 0 ? (
              <div className="labeler-assistant-skill-library">
                <span className="labeler-assistant-skill-library-label">规范库</span>
                <div className="labeler-assistant-skill-library-list">
                  {quickSkills.map((skill) => (
                    <Tooltip
                      key={skill.name}
                      title={[skill.description, skill.whenToUse ? `适用：${skill.whenToUse}` : '']
                        .filter(Boolean)
                        .join('｜')}
                    >
                      <button
                        type="button"
                        className="labeler-assistant-skill-library-item"
                        onClick={() => insertSkill(skill.name)}
                        disabled={pending || historyLoading}
                      >
                        /{skill.name}
                      </button>
                    </Tooltip>
                  ))}
                  <Tooltip title="查看全部规范（含个人规范）">
                    <button
                      type="button"
                      className="labeler-assistant-skill-library-item labeler-assistant-skill-library-more"
                      aria-label="查看全部规范"
                      onClick={toggleView}
                    >
                      <EllipsisOutlined aria-hidden />
                    </button>
                  </Tooltip>
                </div>
              </div>
            ) : null}

            {/* 底部输入区:输入框与发送按钮同行,类似现代 Chat 应用 */}
            <div className="labeler-assistant-input">
              <div className="labeler-assistant-input-row">
                <Input.TextArea
                  value={input}
                  onChange={(e) => setInput(e.target.value)}
                  onPressEnter={(e) => {
                    if (!e.shiftKey) {
                      e.preventDefault();
                      send();
                    }
                  }}
                  placeholder={pending ? '本轮仍在执行，发送即作为补充指令，下一步生效…' : '输入你的问题…'}
                  autoSize={{ minRows: 1, maxRows: 4 }}
                  disabled={historyLoading}
                  maxLength={500}
                  className="labeler-assistant-textarea"
                />
                <button
                  type="button"
                  className="labeler-assistant-send-btn"
                  disabled={!input.trim() || historyLoading || steering}
                  onClick={() => send()}
                  aria-label="发送"
                >
                  <SendOutlined />
                </button>
              </div>
              <span className="labeler-assistant-input-hint">
                Enter 发送 · Shift+Enter 换行 · {input.length}/500
              </span>
            </div>
          </>
        )}
      </Drawer>
    </>
  );
}

/**
 * 把服务端历史投影成本地消息列表。
 *
 * 事件顺序是 user/message → tool/call → tool/result → assistant/message，
 * 因此工具行先暂存，等这一轮的助手消息出现后再挂上去，与实时 SSE 使用同一套卡片；
 * 若这一轮没有助手消息（中断或失败），补一条提示气泡承载工具卡片，避免信息丢失。
 */
function buildMessagesFromConversation(
  conversation: AssistantConversation,
  idSeed: { current: number },
): AssistantMessage[] {
  const result: AssistantMessage[] = [];
  let pendingTools: AssistantToolActivity[] = [];
  let pendingAt: string | null = null;

  const placeholder = (): AssistantMessage => ({
    id: idSeed.current++,
    role: 'assistant',
    content: '本轮未生成回复（可能被中断或失败）。',
    createdAt: pendingAt ?? new Date().toISOString(),
    failed: true,
  });

  const flushTools = (target: AssistantMessage): AssistantMessage => {
    if (pendingTools.length === 0) return target;
    target.tools = pendingTools;
    target.createdAt = pendingAt ?? target.createdAt;
    pendingTools = [];
    pendingAt = null;
    return target;
  };

  for (const message of conversation.messages) {
    if (message.role === 'tool') {
      const callId =
        message.callId ?? `history-tool-${result.length}-${pendingTools.length}`;
      const known = pendingTools.some((tool) => tool.callId === callId);
      pendingTools = known
        ? upsertToolActivity(pendingTools, {
          callId,
          status: message.isError ? 'error' : 'success',
          resultPreview: message.content,
        })
        : upsertToolActivity(pendingTools, {
          callId,
          name: message.toolName ?? undefined,
          status: 'running',
          arguments: message.content,
        });
      pendingAt = pendingAt ?? message.createdAt ?? null;
      continue;
    }

    if (message.role === 'assistant') {
      result.push(flushTools({
        id: idSeed.current++,
        role: 'assistant',
        content: message.content,
        createdAt: message.createdAt ?? new Date().toISOString(),
      }));
      continue;
    }

    // 还没等到助手回复就来了下一条用户消息：先把暂存的工具卡片落地。
    if (pendingTools.length > 0) result.push(flushTools(placeholder()));

    result.push({
      id: idSeed.current++,
      role: 'user',
      content: message.content,
      createdAt: message.createdAt ?? new Date().toISOString(),
    });
  }

  if (pendingTools.length > 0) result.push(flushTools(placeholder()));

  return result;
}

interface ToolActivityPatch {
  callId: string;
  name?: string;
  status: AssistantToolActivity['status'];
  arguments?: string;
  resultPreview?: string;
  errorCode?: string;
  elapsedMs?: number;
}

/** 同一 callId 的多次事件合并成一张卡片，缺省字段沿用上一版 */
function upsertToolActivity(
  tools: AssistantToolActivity[] | undefined,
  patch: ToolActivityPatch,
): AssistantToolActivity[] {
  const list = tools ? [...tools] : [];
  const index = list.findIndex((tool) => tool.callId === patch.callId);
  const previous = index >= 0 ? list[index] : undefined;
  const next: AssistantToolActivity = {
    callId: patch.callId,
    name: patch.name ?? previous?.name ?? '',
    status: patch.status,
    arguments: patch.arguments ?? previous?.arguments,
    resultPreview: patch.resultPreview ?? previous?.resultPreview,
    errorCode: patch.errorCode ?? previous?.errorCode,
    elapsedMs: patch.elapsedMs ?? previous?.elapsedMs,
  };

  if (index >= 0) list[index] = next;
  else list.push(next);

  return list;
}

/**
 * 合并补充指令状态。
 *
 * 同一条指令会先后出现 queued / claimed（或 unclaimed），
 * 按 messageId 覆盖而不是追加，避免同一句话在界面上出现三次。
 */
function mergeInboxEvent(
  inbox: AssistantInboxEvent[] | undefined,
  event: AssistantInboxEvent,
): AssistantInboxEvent[] {
  const list = inbox ? [...inbox] : [];
  const index = list.findIndex((item) => item.messageId === event.messageId);

  if (index >= 0) list[index] = { ...list[index], ...event, text: event.text ?? list[index].text };
  else list.push(event);

  return list;
}

/** 补充指令状态的中文说明;未执行必须明确提示,否则标注员会以为已经生效 */
function inboxStateLabel(state: AssistantInboxEvent['state']): string {
  if (state === 'queued') return '已插队，下一步生效';
  if (state === 'claimed') return '已加入本轮上下文';
  return '本轮未执行，请重新发送';
}

/** 把已提交的回答压成一行摘要，回答后保留可回看的痕迹 */
function summarizeAnswers(
  question: AssistantQuestionEvent,
  answers: AssistantAnswerItem[],
): string {
  const parts: string[] = [];

  for (const answer of answers) {
    const value = [...answer.selected, answer.freeText ?? ''].filter(Boolean).join('、');
    if (!value) continue;
    const item = question.questions.find((candidate) => candidate.id === answer.questionId);
    parts.push(`${item?.question ?? answer.questionId} → ${value}`);
  }

  return parts.length > 0 ? parts.join('；') : '已提交';
}

/** 工具名 → 中文说明；未登记的工具直接展示原名，便于排查 */
const TOOL_LABELS: Record<string, string> = {
  get_assignment_brief: '读取作业概要',
  get_item_content: '读取题目内容',
  get_form_schema: '读取表单字段',
  get_current_draft: '读取当前草稿',
  validate_draft_answer: '校验草稿答案',
  ask_user_question: '向你确认信息',
  load_skill: '加载标注规范',
  read_skill_resource: '读取当前字段规范资料',
  get_rework_feedback: '读取本次打回意见',
  propose_patches: '提交字段建议',
  propose_skill: '提交规范草稿',
  delegate_review: '分身复核（规范/字段/证据）',
  subagent: '管理子 Agent 任务',
  fork_agent: '继承历史创建子 Agent',
  read_tool_result: '分页读取工具结果',
  search_history: '检索历史对话',
  read_history_event: '读取历史事件',
};

function toolLabel(name: string): string {
  return TOOL_LABELS[name] ?? name;
}

/** 每次调用独立展示；callId 保持节点稳定，实时更新不会重置已展开的详情。 */
function AssistantToolList({ tools }: { tools: AssistantToolActivity[] }) {
  return (
    <ul className="labeler-assistant-tools" aria-label="工具调用记录">
      {tools.map((tool) => (
        <li key={tool.callId}>
          <AssistantToolCard tool={tool} />
        </li>
      ))}
    </ul>
  );
}

function AssistantToolCard({ tool }: { tool: AssistantToolActivity }) {
  const running = tool.status === 'running';
  const statusLabel = running ? '执行中'
    : tool.status !== 'error' ? '完成'
    : tool.errorCode === 'TOOL_TIMEOUT' ? '已超时'
    : ['TOOL_OUTCOME_UNKNOWN', 'TOOL_POST_INTERCEPTOR_FAILED'].includes(tool.errorCode ?? '') ? '结果待核实'
    : tool.errorCode?.includes('ABORT') ? '已取消' : '失败';
  const hasResult = tool.resultPreview !== undefined;
  const label = toolLabel(tool.name);

  return (
    <details className={`labeler-assistant-tool is-${tool.status}`}>
      <summary className="labeler-assistant-tool-head">
        <DownOutlined className="labeler-assistant-tool-chevron" aria-hidden />
        <span className="labeler-assistant-tool-state" aria-hidden>
          {running ? <Spin size="small" /> : tool.status === 'error' ? <CloseOutlined /> : <CheckOutlined />}
        </span>
        <span className="labeler-assistant-tool-heading">
          <span className="labeler-assistant-tool-name" title={label}>{label}</span>
          {label !== tool.name ? <code className="labeler-assistant-tool-id" title={tool.name}>{tool.name}</code> : null}
        </span>
        <span className="labeler-assistant-tool-meta">
          {statusLabel}
          {typeof tool.elapsedMs === 'number' && tool.elapsedMs >= 0 ? ` · ${tool.elapsedMs}ms` : ''}
        </span>
      </summary>
      <div className="labeler-assistant-tool-details">
        {tool.arguments ? (
          <div className="labeler-assistant-tool-block">
            <span className="labeler-assistant-tool-label">调用参数</span>
            <code>{tool.arguments}</code>
          </div>
        ) : null}
        {hasResult ? (
          <div className="labeler-assistant-tool-block">
            <span className="labeler-assistant-tool-label">返回结果</span>
            <code>{tool.resultPreview || '（空结果）'}</code>
          </div>
        ) : null}
        {tool.errorCode ? <div className="labeler-assistant-tool-error">{tool.errorCode}</div> : null}
        {running ? <p className="labeler-assistant-tool-hint">正在等待工具返回…</p> : null}
        {!running && !tool.arguments && !hasResult && !tool.errorCode ? (
          <p className="labeler-assistant-tool-hint">这条记录没有详细执行信息。</p>
        ) : null}
      </div>
    </details>
  );
}

/** AI 主动提问卡片:选项点选为主，自由输入为辅，允许直接跳过 */
function AssistantQuestionCard({
  question,
  submitting,
  onSubmit,
}: {
  question: AssistantQuestionEvent;
  submitting: boolean;
  onSubmit: (answers: AssistantAnswerItem[], skipped: boolean) => void;
}) {
  const [selected, setSelected] = useState<Record<string, string[]>>({});
  const [freeText, setFreeText] = useState<Record<string, string>>({});

  const toggle = (item: AssistantQuestionItem, label: string) => {
    setSelected((prev) => {
      const current = prev[item.id] ?? [];

      if (!item.multiSelect) {
        return { ...prev, [item.id]: [label] };
      }

      return {
        ...prev,
        [item.id]: current.includes(label)
          ? current.filter((value) => value !== label)
          : [...current, label],
      };
    });
  };

  const answers: AssistantAnswerItem[] = question.questions.map((item) => ({
    questionId: item.id,
    selected: selected[item.id] ?? [],
    freeText: freeText[item.id]?.trim() || undefined,
  }));

  return (
    <div className="labeler-assistant-question">
      <div className="labeler-assistant-question-title">
        需要你确认一下，AI 才能给出更准确的建议
      </div>
      {question.questions.map((item) => (
        <div className="labeler-assistant-question-item" key={item.id}>
          {item.header ? (
            <span className="labeler-assistant-question-tag">{item.header}</span>
          ) : null}
          <p className="labeler-assistant-question-text">
            {item.question}
            {item.multiSelect ? <em>（可多选）</em> : null}
          </p>
          {item.options.length > 0 ? (
            <div className="labeler-assistant-question-options">
              {item.options.map((option) => {
                const active = (selected[item.id] ?? []).includes(option.label);
                return (
                  <button
                    key={option.label}
                    type="button"
                    className={`labeler-assistant-question-option${active ? ' is-selected' : ''}`}
                    title={option.description}
                    disabled={submitting}
                    onClick={() => toggle(item, option.label)}
                  >
                    {option.label}
                  </button>
                );
              })}
            </div>
          ) : null}
          {item.allowFreeText ? (
            <Input
              size="small"
              className="labeler-assistant-question-input"
              value={freeText[item.id] ?? ''}
              placeholder="也可以直接补充说明"
              maxLength={200}
              disabled={submitting}
              onChange={(event) =>
                setFreeText((prev) => ({ ...prev, [item.id]: event.target.value }))
              }
            />
          ) : null}
        </div>
      ))}
      <div className="labeler-assistant-question-actions">
        <Button
          type="primary"
          size="small"
          loading={submitting}
          onClick={() => onSubmit(answers, false)}
        >
          提交回答
        </Button>
        <Button
          type="text"
          size="small"
          disabled={submitting}
          onClick={() => onSubmit([], true)}
        >
          跳过
        </Button>
      </div>
    </div>
  );
}

/**
 * 字段建议卡片。
 *
 * 应用前先调后端写审计，成功后才合入草稿；决策后卡片保留但置为已完成，
 * 让标注员能回看这轮建议到底是什么。
 */
function AssistantPatchCard({
  patch,
  decision,
  deciding,
  disabled,
  onApply,
  onReject,
  onUndo,
  canUndo,
}: {
  patch: AssistantPatchEvent;
  decision?: 'applied' | 'rejected' | 'undone';
  deciding: boolean;
  disabled: boolean;
  onApply: () => void;
  onReject: () => void;
  onUndo: () => void;
  canUndo: boolean;
}) {
  const settled = Boolean(decision);

  return (
    <div className={`labeler-assistant-patch${settled ? ' is-settled' : ''}`}>
      <div className="labeler-assistant-patch-head">
        <span className="labeler-assistant-patch-title">
          在你确认前不会写入草稿
        </span>
        {decision === 'applied' ? (
          <span className="labeler-assistant-patch-status is-applied">已应用</span>
        ) : decision === 'undone' ? (
          <span className="labeler-assistant-patch-status">已撤销</span>
        ) : decision === 'rejected' ? (
          <span className="labeler-assistant-patch-status">已忽略</span>
        ) : null}
      </div>
      {patch.summary ? (
        <p className="labeler-assistant-patch-summary">{patch.summary}</p>
      ) : null}
      <ul className="labeler-assistant-patch-items">
        {patch.items.map((item) => (
          <li key={item.fieldPath} className="labeler-assistant-patch-item">
            <div className="labeler-assistant-patch-item-head">
              <span className="labeler-assistant-patch-field">
                {item.label?.trim() || item.fieldPath}
              </span>
              {typeof item.confidence === 'number' ? (
                <span className="labeler-assistant-patch-confidence">
                  把握 {Math.round(item.confidence * 100)}%
                </span>
              ) : null}
            </div>
            <div className="labeler-assistant-patch-diff">
              <div><span>修改前</span><pre>{patch.draftBaseline ? formatPatchValue(patch.draftBaseline.values[item.fieldPath]) : '无可用版本，请重新提问'}</pre></div>
              <div><span>建议值</span><pre>{formatPatchValue(item.value)}</pre></div>
            </div>
            <div className="labeler-assistant-patch-reason">{item.reason}</div>
            <details className="labeler-assistant-evidence">
              <summary>{item.evidence?.status === 'quoted' && item.evidence.sourceMatched
                ? '查看原文证据与规则依据' : '证据不足，需人工核实'}</summary>
              {item.evidence?.status === 'quoted' && item.evidence.sourceMatched ? (
                <><div>原文位置：<code>{item.evidence.sourcePointer}</code></div>
                  <blockquote>{item.evidence.quote}</blockquote></>
              ) : <p>{item.evidence?.note || '未提供可核验的题目原文证据。'}</p>}
              {item.ruleBasis?.sourceMatched ? (
                <><div>规则依据：{item.ruleBasis.kind === 'field' ? '当前字段定义'
                  : `${item.ruleBasis.skillName} / ${item.ruleBasis.path}`}</div>
                  {item.ruleBasis.version ? <small>版本：{item.ruleBasis.version.slice(0, 12)}</small> : null}
                  <blockquote>{item.ruleBasis.quote}</blockquote></>
              ) : <p>未引用字段规则或已校验的规范依据。</p>}
              <small>原文匹配仅说明引用存在，建议是否正确仍需你确认。</small>
            </details>
          </li>
        ))}
      </ul>
      {decision === 'applied' && canUndo ? <Button size="small" loading={deciding} disabled={disabled} onClick={onUndo}>撤销本组修改</Button> : null}
      {settled ? null : (
        <div className="labeler-assistant-patch-actions">
          <Button
            type="primary"
            size="small"
            icon={<CheckOutlined />}
            loading={deciding}
            disabled={disabled || !patch.draftBaseline}
            onClick={onApply}
          >
            应用到草稿
          </Button>
          <Button type="text" size="small" disabled={deciding || disabled} onClick={onReject}>
            忽略
          </Button>
        </div>
      )}
    </div>
  );
}

/**
 * 规范草稿卡片。
 *
 * 助手只提交草稿，保存前不会写盘：确认后先由后端校验会话与作业归属，
 * 再调用 agent 写入个人目录并写审计；决策后卡片保留，方便回看。
 */
function AssistantSkillProposalCard({
  proposal,
  decision,
  saving,
  disabled,
  onSave,
  onDismiss,
}: {
  proposal: AssistantSkillProposalEvent;
  decision?: 'saved' | 'dismissed';
  saving: boolean;
  disabled: boolean;
  onSave: () => void;
  onDismiss: () => void;
}) {
  const settled = Boolean(decision);

  return (
    <div className={`labeler-assistant-skill-proposal${settled ? ' is-settled' : ''}`}>
      <div className="labeler-assistant-skill-proposal-head">
        <span className="labeler-assistant-skill-proposal-title">
          规范草稿 · 保存前不会写入规范库
        </span>
        {decision === 'saved' ? (
          <span className="labeler-assistant-patch-status is-applied">已保存</span>
        ) : decision === 'dismissed' ? (
          <span className="labeler-assistant-patch-status">已忽略</span>
        ) : proposal.existing ? (
          <span className="labeler-assistant-patch-status">已有规范待更新</span>
        ) : null}
      </div>
      <div className="labeler-assistant-skill-proposal-name">/{proposal.name}</div>
      {proposal.description ? (
        <p className="labeler-assistant-skill-proposal-desc">{proposal.description}</p>
      ) : null}
      {proposal.whenToUse ? (
        <p className="labeler-assistant-skill-proposal-desc">适用：{proposal.whenToUse}</p>
      ) : null}
      {proposal.baseVersion ? <p className="labeler-assistant-skill-proposal-desc">基础版本：{proposal.baseVersion === 'missing' ? '新建' : proposal.baseVersion.slice(0, 12)}</p>
        : <p>此草稿缺少版本，请重新生成后保存。</p>}
      <div className="labeler-assistant-patch-diff">
        <div><strong>修改前</strong><p>{proposal.beforeDescription || '新建规范'}</p><p>{proposal.beforeWhenToUse}</p>
          <div className="labeler-assistant-skill-proposal-content">{proposal.beforeContent || '（无）'}</div></div>
        <div><strong>修改后</strong><p>{proposal.description}</p><p>{proposal.whenToUse}</p>
          <div className="labeler-assistant-skill-proposal-content">{proposal.content}</div></div>
      </div>
      {settled ? null : (
        <div className="labeler-assistant-patch-actions">
          <Button
            type="primary"
            size="small"
            icon={<CheckOutlined />}
            loading={saving}
            disabled={disabled || !proposal.baseVersion}
            onClick={onSave}
          >
            保存到我的规范库
          </Button>
          <Button type="text" size="small" disabled={saving || disabled} onClick={onDismiss}>
            忽略
          </Button>
        </div>
      )}
    </div>
  );
}

/** 手动编辑与 AI 草稿共用版本校验；冲突后保留编辑内容，不自动覆盖。 */
function AssistantSkillEditor({ detail, onSave, onCancel }: {
  detail: AssistantSkillDetail;
  onSave: (changes: { description: string; whenToUse: string; content: string }) => Promise<void>;
  onCancel: () => void;
}) {
  const { message } = AntdApp.useApp();
  const [description, setDescription] = useState(detail.description ?? '');
  const [whenToUse, setWhenToUse] = useState(detail.whenToUse ?? '');
  const [content, setContent] = useState(detail.content);
  const [saving, setSaving] = useState(false);
  return <div className="labeler-assistant-skill-proposal">
    <label>说明<Input maxLength={200} value={description} onChange={e => setDescription(e.target.value)} /></label>
    <label>适用场景<Input maxLength={200} value={whenToUse} onChange={e => setWhenToUse(e.target.value)} /></label>
    <label>正文<Input.TextArea rows={8} maxLength={8000} value={content} onChange={e => setContent(e.target.value)} /></label>
    <div className="labeler-assistant-patch-diff">
      <div><strong>修改前</strong><p>{detail.description}</p><p>{detail.whenToUse}</p>
        <div className="labeler-assistant-skill-proposal-content">{detail.content}</div></div>
      <div><strong>修改后</strong><p>{description}</p><p>{whenToUse}</p>
        <div className="labeler-assistant-skill-proposal-content">{content}</div></div>
    </div>
    <div className="labeler-assistant-patch-actions">
      <Button type="primary" size="small" loading={saving} disabled={!description.trim() || !content.trim()}
        onClick={async () => {
          if (saving) return;
          setSaving(true);
          try { await onSave({ description, whenToUse, content }); }
          catch (error) { message.error(getApiErrorMessage(error, '保存失败，请重新加载规范并核对版本。')); }
          finally { setSaving(false); }
        }}>确认保存</Button>
      <Button size="small" disabled={saving} onClick={onCancel}>取消</Button>
    </div>
  </div>;
}

/** 把建议值转成一行可读文本；数组与对象不展开，避免卡片过长 */
function formatPatchValue(value: unknown): string {
  if (value === null || value === undefined) return '空值';
  if (Array.isArray(value)) {
    const text = value.map((item) => String(item)).join('、');
    return text.length <= 200 ? text : `${text.slice(0, 200)}…`;
  }
  if (typeof value === 'string') {
    return value.length <= 200 ? value : `${value.slice(0, 200)}…`;
  }
  if (typeof value === 'number' || typeof value === 'boolean') return String(value);
  try {
    const text = JSON.stringify(value);
    return text && text.length <= 200 ? text : `${text?.slice(0, 200) ?? ''}…`;
  } catch {
    return '[复杂取值]';
  }
}

/** 时间戳格式化为 HH:mm,与系统其它对话气泡风格一致 */
function formatHHmm(iso: string): string {
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return '';
  const hh = String(date.getHours()).padStart(2, '0');
  const mm = String(date.getMinutes()).padStart(2, '0');
  return `${hh}:${mm}`;
}

/** 大数字压缩成 1.2k，避免用量行过长把气泡挤窄 */
function formatTokenCount(value: number): string {
  if (!Number.isFinite(value) || value < 0) return '0';
  if (value < 1000) return String(value);
  const scaled = value / 1000;
  return `${scaled >= 10 ? Math.round(scaled) : scaled.toFixed(1)}k`;
}

/**
 * 本轮用量文案。
 *
 * 只展示后端上报过的数字：网关未开 include_usage 时没有数据，
 * 这里明确写「未统计」，不拿 0 假装免费。
 */
function formatUsage(usage: AssistantUsageEvent): string {
  const totals = usage.turnTotals;
  if (!totals || totals.calls === 0) {
    return '本轮未统计到 token 用量';
  }
  const parts = [
    `本轮 ${formatTokenCount(totals.totalTokens)} tokens`,
    `输入 ${formatTokenCount(totals.inputTokens)}`,
    `输出 ${formatTokenCount(totals.outputTokens)}`,
  ];
  if (usage.untrackedSteps) {
    parts.push(`${usage.untrackedSteps} 个步骤未上报`);
  }
  return parts.join(' · ');
}

/** 会话列表的时间:当天只显示时分,更早的补上日期,保持列表紧凑 */
function formatConversationTime(iso?: string | null): string {
  if (!iso) return '';
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return '';
  const hhmm = formatHHmm(iso);
  const now = new Date();
  if (date.toDateString() === now.toDateString()) return hhmm;
  return `${date.getMonth() + 1}月${date.getDate()}日 ${hhmm}`;
}

function AssistantMarkdown({ source }: { source: string }) {
  const normalizedSource = normalizeAssistantMarkdown(source);
  return (
    <div className="labeler-assistant-md">
      <ReactMarkdown
        remarkPlugins={[remarkGfm]}
        skipHtml
        components={{
          h1: ({ children }) => <h1 className="labeler-assistant-md-heading">{children}</h1>,
          h2: ({ children }) => <h2 className="labeler-assistant-md-heading">{children}</h2>,
          h3: ({ children }) => <h3 className="labeler-assistant-md-heading">{children}</h3>,
          h4: ({ children }) => <h4 className="labeler-assistant-md-heading">{children}</h4>,
          p: ({ children }) => <p className="labeler-assistant-md-p">{children}</p>,
          ul: ({ children }) => <ul className="labeler-assistant-md-list">{children}</ul>,
          ol: ({ children }) => <ol className="labeler-assistant-md-list labeler-assistant-md-ordered">{children}</ol>,
          li: ({ children }) => <li>{children}</li>,
          blockquote: ({ children }) => (
            <blockquote className="labeler-assistant-md-quote">{children}</blockquote>
          ),
          code: ({ className, children, ...props }) => (
            <code className={className} {...props}>
              {children}
            </code>
          ),
          pre: ({ children }) => <pre className="labeler-assistant-md-code">{children}</pre>,
          a: ({ children, href }) => (
            <a
              className="labeler-assistant-md-link"
              href={href}
              target="_blank"
              rel="noreferrer"
            >
              {children}
            </a>
          ),
          table: ({ children }) => (
            <div className="labeler-assistant-md-table-wrap">
              <table className="labeler-assistant-md-table">{children}</table>
            </div>
          ),
          th: ({ children }) => <th>{children}</th>,
          td: ({ children }) => <td>{children}</td>,
          hr: () => <hr className="labeler-assistant-md-hr" />,
        }}
      >
        {normalizedSource}
      </ReactMarkdown>
    </div>
  );
}

function normalizeAssistantMarkdown(source: string): string {
  return source
    .split(/(```[\s\S]*?```)/g)
    .map((part) => (part.startsWith('```') ? part : normalizeCompressedTables(part)))
    .join('');
}

function normalizeCompressedTables(text: string): string {
  return text
    .split(/\r?\n/)
    .map((line) => normalizeCompressedTableLine(line))
    .join('\n');
}

function normalizeCompressedTableLine(line: string): string {
  if (!line.includes('||')) return line;
  const rows = line
    .trim()
    .split(/\s*\|\|\s*/g)
    .map((row) => normalizeTableRow(row))
    .filter((row) => row !== null);
  if (rows.length < 3 || !rows.some(isMarkdownTableDivider)) {
    return line;
  }
  return `\n${rows.join('\n')}\n`;
}

function normalizeTableRow(row: string): string | null {
  const trimmed = row.trim();
  if (!trimmed || !trimmed.includes('|')) {
    return null;
  }
  const cells = trimmed
    .replace(/^\|/, '')
    .replace(/\|$/, '')
    .split('|')
    .map((cell) => cell.trim())
    .filter(Boolean);
  if (cells.length < 2) {
    return null;
  }
  return `| ${cells.join(' | ')} |`;
}

function isMarkdownTableDivider(row: string): boolean {
  const cells = row
    .replace(/^\|/, '')
    .replace(/\|$/, '')
    .split('|')
    .map((cell) => cell.trim());
  return cells.length >= 2 && cells.every((cell) => /^:?-{3,}:?$/.test(cell));
}
