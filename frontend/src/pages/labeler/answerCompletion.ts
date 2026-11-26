import type { AssignmentSubmissionProgress } from '../../types/labeler';
import type { AnswerDraftSaveSnapshot } from './answerDraftSaveQueue';

export interface AnswerPageContext {
  assignmentId: string | undefined;
  locationKey: string;
  version: number;
}

/** 路由每变更一次便递增版本；即使后退回同一历史项，旧异步动作也不能重新生效。 */
export function isCurrentAnswerPageContext(
  started: AnswerPageContext,
  current: AnswerPageContext,
  mounted: boolean,
): boolean {
  return mounted && !!started.assignmentId && started.assignmentId === current.assignmentId
    && started.locationKey === current.locationKey && started.version === current.version;
}

/** 保存响应只确认它发出时的修订，切题、Schema 变化和后续输入均不能被旧响应清除。 */
export function isCurrentSavedDraft(
  saved: AnswerDraftSaveSnapshot,
  current: Pick<AnswerDraftSaveSnapshot, 'assignmentId' | 'itemId' | 'schemaDigest' | 'revision'>,
): boolean {
  return saved.assignmentId === current.assignmentId && saved.itemId === current.itemId
    && saved.schemaDigest === current.schemaDigest && saved.revision === current.revision;
}

/** 完成检查只接受当前任务的完整摘要，避免旧请求或异常计数把页面误判为已完成。 */
export function isAssignmentSubmissionProgress(
  value: unknown,
  taskId: string,
): value is AssignmentSubmissionProgress {
  if (!value || typeof value !== 'object') return false;
  const progress = value as Partial<AssignmentSubmissionProgress>;
  const { total, submittedCount, pendingCount, firstPendingAssignmentId } = progress;
  return progress.taskId === taskId
    && typeof total === 'number' && Number.isSafeInteger(total) && total > 0
    && typeof submittedCount === 'number' && Number.isSafeInteger(submittedCount) && submittedCount >= 0
    && typeof pendingCount === 'number' && Number.isSafeInteger(pendingCount) && pendingCount >= 0
    && submittedCount + pendingCount === total
    && (pendingCount === 0
      ? firstPendingAssignmentId === null
      : typeof firstPendingAssignmentId === 'string' && /^[1-9]\d*$/.test(firstPendingAssignmentId));
}

/** 百分比按提交完成数向下取整，仍有待办时绝不能四舍五入到 100%。 */
export function submissionProgressPercent(progress: AssignmentSubmissionProgress): number {
  return Math.floor((progress.submittedCount / progress.total) * 100);
}

/** 先排空保存，再查询最新事实；失败不会请求完成或批量提交接口。 */
export async function checkAnswerCompletion(
  taskId: string,
  flush: () => Promise<boolean>,
  readProgress: (taskId: string) => Promise<AssignmentSubmissionProgress>,
): Promise<AssignmentSubmissionProgress | null> {
  if (!await flush()) return null;
  const progress = await readProgress(taskId);
  if (!isAssignmentSubmissionProgress(progress, taskId)) {
    throw new Error('提交进度返回异常，请刷新后重试');
  }
  return progress;
}
