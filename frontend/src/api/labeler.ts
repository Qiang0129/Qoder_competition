/**
 * Labeler 端 API 预留层。
 * 路径与 payload 对齐《LabelHub Project Implementation Plan EN》5.2:
 *   GET    /market/tasks
 *   POST   /tasks/{id}/claim
 *   PUT    /assignments/{id}/draft
 *   POST   /assignments/{id}/submit
 * 后端 Spring Boot 接口落地后,无需修改前端调用方,只需在 client.ts 中切换基础 URL。
 */

import { ApiError, apiRequest, buildApiUrl, getAuthToken } from './client';
import { repairUtf8Mojibake } from '../utils/textEncoding';
import type {
  Annotation,
  Assignment,
  AssistantAnswerRequest,
  AssistantContextRequest,
  AssistantSubagentNotice,
  AssistantAskRequest,
  AssistantConversation,
  AssistantConversationSummary,
  AssistantInboxEvent,
  AssistantPatchDecisionRequest,
  AssistantPatchEvent,
  AssistantQuestionEvent,
  AssistantSkillDetail,
  AssistantSkillEvent,
  AssistantSkillProposalEvent,
  AssistantSkillSaveRequest,
  AssistantSkillSummary,
  AssistantSteerRequest,
  AssistantToolEvent,
  AssistantUsageEvent,
  AssignmentItem,
  AssignmentSubmissionProgress,
  BatchSubmitResponse,
  Draft,
  LabelerDraft,
  LabelerReturnedItem,
  MarketTask,
  MarketTaskStats,
  MarketTasksQuery,
  PageResult,
  ReportIssueRequest,
  ReportIssueResponse,
  ReturnedItemSource,
  SubmitAnnotationRequest,
} from '../types/labeler';

export interface AssistantStreamHandlers {
  onContextRequest?: (event: AssistantContextRequest) => void;
  onContextRefreshed?: () => void;
  onSubagentNotice?: (event: AssistantSubagentNotice) => void;
  onDelta: (delta: string) => void;
  /** 工具执行开始 / 结束；前端按 callId 合并成一张卡片 */
  onTool?: (event: AssistantToolEvent) => void;
  /** AI 主动提问；渲染问答卡片并通过 answerAssistantQuestion 回传 */
  onQuestion?: (event: AssistantQuestionEvent) => void;
  /** 本轮显式加载的标注规范 */
  onSkill?: (event: AssistantSkillEvent) => void;
  /** 助手提交的规范草稿；保存前必须由标注员在卡片上确认 */
  onSkillProposal?: (event: AssistantSkillProposalEvent) => void;
  /** 待确认的字段建议；应用前必须调 decideAssistantPatch 写审计 */
  onPatch?: (event: AssistantPatchEvent) => void;
  /** 本轮 token 用量；done 之前下发，仅用于展示与提示 */
  onUsage?: (event: AssistantUsageEvent) => void;
  /** 运行中补充指令的排队/领取/未执行状态 */
  onInbox?: (event: AssistantInboxEvent) => void;
  onDone?: () => void;
  onError?: (error: Error) => void;
  signal?: AbortSignal;
}

export interface LlmTriggerRequest {
  triggerFieldName: string;
  targetFieldName?: string;
  targetFieldNames?: string[];
  currentAnswerJson: Record<string, unknown>;
}

export interface LlmTriggerFieldResult {
  displayText: string;
  normalizedValue: unknown;
  normalizedDisplayValue?: string;
  targetFieldName: string;
  targetSemanticType: string;
}

export interface LlmTriggerStreamResult {
  displayText: string;
  results: LlmTriggerFieldResult[];
  normalizedValue?: unknown;
  normalizedDisplayValue?: string;
  targetFieldName?: string;
  targetSemanticType?: string;
}

export interface LlmTriggerStreamHandlers {
  onDelta: (delta: string) => void;
  onResult: (result: LlmTriggerStreamResult) => void;
  onDone?: () => void;
  onError?: (error: Error) => void;
  signal?: AbortSignal;
}

function toQueryString(query?: MarketTasksQuery): string {
  if (!query) return '';
  const search = new URLSearchParams();
  if (query.keyword) search.set('keyword', query.keyword);
  if (query.taskType) search.set('taskType', query.taskType);
  if (query.strategy) search.set('strategy', query.strategy);
  if (query.mediaType) search.set('mediaType', query.mediaType);
  if (query.aiReview) search.set('aiReview', query.aiReview);
  if (query.sortBy) search.set('sortBy', query.sortBy);
  if (query.page) search.set('page', String(query.page));
  if (query.pageSize) search.set('pageSize', String(query.pageSize));
  const qs = search.toString();
  return qs ? `?${qs}` : '';
}

function toPageQueryString(query?: { page?: number; pageSize?: number }): string {
  if (!query) return '';
  const search = new URLSearchParams();
  if (query.page) search.set('page', String(query.page));
  if (query.pageSize) search.set('pageSize', String(query.pageSize));
  const qs = search.toString();
  return qs ? `?${qs}` : '';
}

function toReturnedItemsQueryString(query?: {
  source?: ReturnedItemSource;
  keyword?: string;
  page?: number;
  pageSize?: number;
}): string {
  if (!query) return '';
  const search = new URLSearchParams();
  if (query.source) search.set('source', query.source);
  if (query.keyword) search.set('keyword', query.keyword);
  if (query.page) search.set('page', String(query.page));
  if (query.pageSize) search.set('pageSize', String(query.pageSize));
  const qs = search.toString();
  return qs ? `?${qs}` : '';
}

function normalizeMarketTask(task: MarketTask): MarketTask {
  if (!task.aiReviewRule) return task;
  const repaired = repairUtf8Mojibake(task.aiReviewRule);
  return repaired === task.aiReviewRule ? task : { ...task, aiReviewRule: repaired };
}

export const labelerApi = {
  refreshAssistantContext(payload: { requestId: string; sessionKey: string; assignmentId: string;
    draftAnswer: Record<string, unknown>; schemaDigest?: string }, signal?: AbortSignal): Promise<void> {
    return apiRequest<void>('/labeler/assistant/context', { method: 'POST', body: JSON.stringify(payload), signal });
  },
  /** 任务市场:浏览已发布且未结束的任务 */
  async listMarketTasks(query?: MarketTasksQuery): Promise<PageResult<MarketTask>> {
    const page = await apiRequest<PageResult<MarketTask>>(`/market/tasks${toQueryString(query)}`);
    return {
      ...page,
      items: (page.items ?? []).map(normalizeMarketTask),
    };
  },

  /** 任务市场 KPI:当前标注员可领取任务、平均单价和 48 小时内截止任务数 */
  getMarketTaskStats(): Promise<MarketTaskStats> {
    return apiRequest<MarketTaskStats>('/market/tasks/stats');
  },

  /** 认领任务中的一个标注项,后端按 task_id+item_id 唯一约束保证不重复 */
  claimTask(taskId: string): Promise<Assignment> {
    return apiRequest<Assignment>(`/tasks/${taskId}/claim`, {
      method: 'POST',
    });
  },

  /** 我的认领列表(用于"我的任务"和"打回项"两个 Tab,使用 status 过滤) */
  listMyAssignments(status?: string): Promise<PageResult<Assignment>> {
    const qs = status ? `?status=${encodeURIComponent(status)}` : '';
    return apiRequest<PageResult<Assignment>>(`/assignments/mine${qs}`);
  },

  /** 获取作业题目内容(原题 + Schema 字段定义),Renderer 渲染时调用 */
  getAssignmentItem(assignmentId: string): Promise<AssignmentItem> {
    return apiRequest<AssignmentItem>(`/assignments/${assignmentId}/item`);
  },

  /** 完成检查只读现有作业，禁止用缓存结果代替本次服务端确认。 */
  getTaskAssignmentProgress(taskId: string): Promise<AssignmentSubmissionProgress> {
    return apiRequest<AssignmentSubmissionProgress>(
      `/tasks/${encodeURIComponent(taskId)}/assignments/progress`,
      { cache: 'no-store' },
    );
  },

  /** 拉取草稿(进入答题页时调用) */
  getDraft(assignmentId: string): Promise<Draft | null> {
    return apiRequest<Draft | null>(`/assignments/${assignmentId}/draft`);
  },

  /** 自动保存草稿 */
  saveDraft(
    assignmentId: string,
    answerJson: Record<string, unknown>,
    schemaDigest?: string,
  ): Promise<Draft> {
    return apiRequest<Draft>(`/assignments/${assignmentId}/draft`, {
      method: 'PUT',
      body: JSON.stringify({ answerJson, schemaDigest }),
    });
  },

  /** 草稿箱:拉取当前标注员全部未提交草稿 */
  listDrafts(query?: { page?: number; pageSize?: number }): Promise<PageResult<LabelerDraft>> {
    return apiRequest<PageResult<LabelerDraft>>(`/labeler/drafts${toPageQueryString(query)}`);
  },

  /** 草稿箱:仅删除草稿记录,不删除 assignment */
  deleteDraft(assignmentId: string): Promise<void> {
    return apiRequest<void>(`/assignments/${assignmentId}/draft`, {
      method: 'DELETE',
    });
  },

  /** 打回项:区分人工审核正式打回与 AI 预打回建议 */
  listReturnedItems(query?: {
    source?: ReturnedItemSource;
    keyword?: string;
    page?: number;
    pageSize?: number;
  }): Promise<PageResult<LabelerReturnedItem>> {
    return apiRequest<PageResult<LabelerReturnedItem>>(
      `/labeler/returned-items${toReturnedItemsQueryString(query)}`,
    );
  },

  /** 提交答卷,触发后端校验与 AI 预审入队 */
  submitAnnotation(
    assignmentId: string,
    payload: SubmitAnnotationRequest,
  ): Promise<Annotation> {
    return apiRequest<Annotation>(`/assignments/${assignmentId}/submit`, {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  },

  /** 提交当前任务下已领取的全部草稿,统一进入 AI 预审 */
  submitTaskAssignments(taskId: string): Promise<BatchSubmitResponse> {
    return apiRequest<BatchSubmitResponse>(`/tasks/${taskId}/assignments/submit`, {
      method: 'POST',
    });
  },

  /**
   * 答题页「报告问题」:Labeler 在作答过程中发现题目数据 / 模板 / 多模态等问题时主动上报。
   * 后端真实落库到 issues / audit_logs,由 Owner 数据看板「题目反馈」查看。
   */
  reportIssue(
    assignmentId: string,
    payload: ReportIssueRequest,
  ): Promise<ReportIssueResponse> {
    return apiRequest<ReportIssueResponse>(`/assignments/${assignmentId}/issues`, {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  },

  /**
   * AI 助手会话:读取该标注员的当前会话与历史消息。
   * 会话按标注员隔离、跨作业共享,切换作业不会换会话。
   */
  getAssistantConversation(): Promise<AssistantConversation> {
    return apiRequest<AssistantConversation>('/labeler/assistant/conversation');
  },

  /** AI 助手会话:新建一条会话,旧会话仍保留在服务端 */
  createAssistantConversation(): Promise<AssistantConversation> {
    return apiRequest<AssistantConversation>('/labeler/assistant/conversation', {
      method: 'POST',
    });
  },

  /** 删除本人整段历史对话；服务端会阻止生成中的会话被删除。 */
  deleteAssistantConversation(sessionKey: string): Promise<void> {
    return apiRequest<void>(
      `/labeler/assistant/conversation?sessionKey=${encodeURIComponent(sessionKey)}`,
      { method: 'DELETE' },
    );
  },

  /** AI 助手会话:该标注员最近的会话列表,用于在多个对话之间切换 */
  listAssistantConversations(): Promise<AssistantConversationSummary[]> {
    return apiRequest<AssistantConversationSummary[]>('/labeler/assistant/conversations');
  },

  /** AI 助手会话:按会话键打开自己的历史会话;键含冒号,用查询参数传递 */
  getAssistantConversationByKey(sessionKey: string): Promise<AssistantConversation> {
    return apiRequest<AssistantConversation>(
      `/labeler/assistant/conversation?sessionKey=${encodeURIComponent(sessionKey)}`,
    );
  },

  /**
   * 规范库目录：团队规范 + 当前标注员的个人规范。
   * agent 未启动或目录为空时后端返回空数组，前端自动隐藏该区域。
   */
  listAssistantSkills(): Promise<AssistantSkillSummary[]> {
    return apiRequest<AssistantSkillSummary[]>('/labeler/assistant/skills');
  },

  /** 规范详情：在规范库中点开条目时加载全文 */
  getAssistantSkill(name: string): Promise<AssistantSkillDetail> {
    return apiRequest<AssistantSkillDetail>(
      `/labeler/assistant/skills/${encodeURIComponent(name)}`,
    );
  },

  /** 保存个人规范；与团队规范同名会被后端以 409 拒绝 */
  saveAssistantSkill(payload: AssistantSkillSaveRequest): Promise<AssistantSkillSummary> {
    return apiRequest<AssistantSkillSummary>('/labeler/assistant/skills', {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  },

  /** 删除个人规范；assignmentId 与 sessionKey 用于后端校验归属和写审计 */
  deleteAssistantSkill(
    name: string,
    assignmentId: string,
    sessionKey?: string | null,
  ): Promise<void> {
    const params = new URLSearchParams({ assignmentId });
    if (sessionKey) params.set('sessionKey', sessionKey);
    return apiRequest<void>(
      `/labeler/assistant/skills/${encodeURIComponent(name)}?${params.toString()}`,
      { method: 'DELETE' },
    );
  },

  /**
   * 回传 AI 主动提问的答案。
   *
   * 本轮回答仍在 SSE 流上生成，不能在同一个连接上再发请求，
   * 因此答案走独立接口，由后端校验会话归属后转发给 agent。
   */
  answerAssistantQuestion(payload: AssistantAnswerRequest): Promise<void> {
    return apiRequest<void>('/labeler/assistant/answer', {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  },

  /**
   * 运行中补充指令。
   *
   * 本轮 SSE 连接还在运行，不能在同一连接上再发请求；这条消息先排队，
   * agent 在下一个步骤边界领取，再从原 SSE 连接上回传 inbox 事件。
   */
  steerAssistant(payload: AssistantSteerRequest): Promise<void> {
    return apiRequest<void>('/labeler/assistant/steer', {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  },

  /**
   * 提交对一组字段建议的决策。
   *
   * 应用与拒绝都要先写审计；调用方只在成功后把建议合入草稿，
   * 保证界面上出现过的建议与标注员的选择可追溯。
   */
  decideAssistantPatch(payload: AssistantPatchDecisionRequest): Promise<void> {
    return apiRequest<void>('/labeler/assistant/patches/decision', {
      method: 'POST',
      body: JSON.stringify(payload),
    });
  },

  /** LLM 标注助手:直接读取 text/event-stream,不做普通 JSON 回退 */
  async streamAssistant(
    assignmentId: string,
    payload: AssistantAskRequest,
    handlers: AssistantStreamHandlers,
  ): Promise<void> {
    const response = await fetch(buildApiUrl(`/labeler/assignments/${assignmentId}/assistant`), {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...(getAuthToken() ? { Authorization: `Bearer ${getAuthToken()}` } : {}),
      },
      body: JSON.stringify(payload),
      signal: handlers.signal,
    });
    if (!response.ok) {
      const contentType = response.headers.get('content-type') ?? '';
      const errorPayload = contentType.includes('application/json')
        ? await response.json()
        : await response.text();
      throw new ApiError(response.status, response.statusText, errorPayload);
    }
    if (!response.body) {
      throw new Error('浏览器不支持流式响应');
    }

    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    let doneEventReceived = false;

    const flushEvents = (chunk: string) => {
      buffer += chunk;
      const events = buffer.split(/\r?\n\r?\n/);
      buffer = events.pop() ?? '';
      for (const rawEvent of events) {
        const parsed = parseSseEvent(rawEvent);
        if (!parsed) continue;
        if (parsed.event === 'delta') {
          handlers.onDelta(parsed.data);
        } else if (parsed.event === 'tool') {
          handlers.onTool?.(JSON.parse(parsed.data) as AssistantToolEvent);
        } else if (parsed.event === 'question') {
          handlers.onQuestion?.(JSON.parse(parsed.data) as AssistantQuestionEvent);
        } else if (parsed.event === 'skill') {
          handlers.onSkill?.(JSON.parse(parsed.data) as AssistantSkillEvent);
        } else if (parsed.event === 'skill_proposal') {
          handlers.onSkillProposal?.(JSON.parse(parsed.data) as AssistantSkillProposalEvent);
        } else if (parsed.event === 'patch') {
          handlers.onPatch?.(JSON.parse(parsed.data) as AssistantPatchEvent);
        } else if (parsed.event === 'usage') {
          handlers.onUsage?.(JSON.parse(parsed.data) as AssistantUsageEvent);
        } else if (parsed.event === 'inbox') {
          handlers.onInbox?.(JSON.parse(parsed.data) as AssistantInboxEvent);
        } else if (parsed.event === 'context_request') {
          handlers.onContextRequest?.(JSON.parse(parsed.data) as AssistantContextRequest);
        } else if (parsed.event === 'context_refreshed') {
          handlers.onContextRefreshed?.();
        } else if (parsed.event === 'subagent_notice') {
          handlers.onSubagentNotice?.(JSON.parse(parsed.data) as AssistantSubagentNotice);
        } else if (parsed.event === 'done') {
          doneEventReceived = true;
          handlers.onDone?.();
        } else if (parsed.event === 'error') {
          const error = new Error(parsed.data || 'AI 助手请求失败');
          handlers.onError?.(error);
          throw error;
        }
      }
    };

    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      flushEvents(decoder.decode(value, { stream: true }));
      if (doneEventReceived) break;
    }
    const tail = decoder.decode();
    if (!doneEventReceived && tail) flushEvents(tail);
    if (!doneEventReceived && buffer.trim()) {
      const parsed = parseSseEvent(buffer);
      if (parsed?.event === 'delta') handlers.onDelta(parsed.data);
      if (parsed?.event === 'tool') handlers.onTool?.(JSON.parse(parsed.data) as AssistantToolEvent);
      if (parsed?.event === 'question') {
        handlers.onQuestion?.(JSON.parse(parsed.data) as AssistantQuestionEvent);
      }
      if (parsed?.event === 'skill') {
        handlers.onSkill?.(JSON.parse(parsed.data) as AssistantSkillEvent);
      }
      if (parsed?.event === 'skill_proposal') {
        handlers.onSkillProposal?.(JSON.parse(parsed.data) as AssistantSkillProposalEvent);
      }
      if (parsed?.event === 'usage') {
        handlers.onUsage?.(JSON.parse(parsed.data) as AssistantUsageEvent);
      }
      if (parsed?.event === 'inbox') {
        handlers.onInbox?.(JSON.parse(parsed.data) as AssistantInboxEvent);
      }
      if (parsed?.event === 'context_request') handlers.onContextRequest?.(JSON.parse(parsed.data) as AssistantContextRequest);
      if (parsed?.event === 'context_refreshed') handlers.onContextRefreshed?.();
      if (parsed?.event === 'subagent_notice') handlers.onSubagentNotice?.(JSON.parse(parsed.data) as AssistantSubagentNotice);
      if (parsed?.event === 'patch') handlers.onPatch?.(JSON.parse(parsed.data) as AssistantPatchEvent);
      if (parsed?.event === 'done') {
        doneEventReceived = true;
        handlers.onDone?.();
      }
      if (parsed?.event === 'error') throw new Error(parsed.data || 'AI 助手请求失败');
    }
    reader.releaseLock();

    // 上游或容器提前关闭连接时不会有 done 事件，这里必须显式失败，
    // 否则界面会留下一个「工具都跑完了但没有文字」的空气泡。
    if (!doneEventReceived) {
      throw new Error('AI 助手连接中断，请重新提问');
    }
  },

  /** 字段级 LLM 触发组件:流式生成建议,最终由 Labeler 手动应用到目标字段 */
  async streamLlmTrigger(
    assignmentId: string,
    payload: LlmTriggerRequest,
    handlers: LlmTriggerStreamHandlers,
  ): Promise<void> {
    const response = await fetch(buildApiUrl(`/labeler/assignments/${assignmentId}/llm-trigger`), {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        ...(getAuthToken() ? { Authorization: `Bearer ${getAuthToken()}` } : {}),
      },
      body: JSON.stringify(payload),
      signal: handlers.signal,
    });
    if (!response.ok) {
      const contentType = response.headers.get('content-type') ?? '';
      const errorPayload = contentType.includes('application/json')
        ? await response.json()
        : await response.text();
      throw new ApiError(response.status, response.statusText, errorPayload);
    }
    if (!response.body) {
      throw new Error('浏览器不支持流式响应');
    }

    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    let doneEventReceived = false;

    const flushEvents = (chunk: string) => {
      buffer += chunk;
      const events = buffer.split(/\r?\n\r?\n/);
      buffer = events.pop() ?? '';
      for (const rawEvent of events) {
        const parsed = parseSseEvent(rawEvent);
        if (!parsed) continue;
        if (parsed.event === 'delta') {
          handlers.onDelta(parsed.data);
        } else if (parsed.event === 'result') {
          handlers.onResult(JSON.parse(parsed.data) as LlmTriggerStreamResult);
        } else if (parsed.event === 'done') {
          doneEventReceived = true;
          handlers.onDone?.();
        } else if (parsed.event === 'error') {
          const error = new Error(parsed.data || 'LLM 生成失败');
          handlers.onError?.(error);
          throw error;
        }
      }
    };

    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        flushEvents(decoder.decode(value, { stream: true }));
        if (doneEventReceived) break;
      }
      const tail = decoder.decode();
      if (!doneEventReceived && tail) flushEvents(tail);
      if (!doneEventReceived && buffer.trim()) {
        const parsed = parseSseEvent(buffer);
        if (parsed?.event === 'delta') handlers.onDelta(parsed.data);
        if (parsed?.event === 'result') {
          handlers.onResult(JSON.parse(parsed.data) as LlmTriggerStreamResult);
        }
        if (parsed?.event === 'done') handlers.onDone?.();
        if (parsed?.event === 'error') throw new Error(parsed.data || 'LLM 生成失败');
      }
    } finally {
      reader.releaseLock();
    }
  },
};

function parseSseEvent(rawEvent: string): { event: string; data: string } | null {
  const lines = rawEvent.split(/\r?\n/);
  let event = 'message';
  const data: string[] = [];
  for (const line of lines) {
    if (line.startsWith('event:')) {
      event = line.slice('event:'.length).trim();
    } else if (line.startsWith('data:')) {
      data.push(line.slice('data:'.length).replace(/^ /, ''));
    }
  }
  if (!event && data.length === 0) return null;
  return { event, data: data.join('\n') };
}
