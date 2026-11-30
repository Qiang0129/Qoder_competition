import { apiRequest } from './client';
import { repairUtf8Mojibake } from '../utils/textEncoding';
import type {
  AssignableLabeler,
  CreateOwnerTaskRequest,
  OwnerTaskDetail,
  OwnerTask,
  OwnerTaskState,
  PageResult,
} from '../types/owner';

function normalizeOwnerTask(task: OwnerTask): OwnerTask {
  if (!task.aiReviewRuleName) return task;
  const repaired = repairUtf8Mojibake(task.aiReviewRuleName);
  return repaired === task.aiReviewRuleName ? task : { ...task, aiReviewRuleName: repaired };
}

export const ownerApi = {
  async listTasks(): Promise<PageResult<OwnerTask>> {
    const page = await apiRequest<PageResult<OwnerTask>>('/tasks');
    return {
      ...page,
      items: (page.items ?? []).map(normalizeOwnerTask),
    };
  },

  async createTask(payload: CreateOwnerTaskRequest): Promise<OwnerTask> {
    const task = await apiRequest<OwnerTask>('/tasks', {
      method: 'POST',
      body: JSON.stringify(payload),
    });
    return normalizeOwnerTask(task);
  },

  async getTaskDetail(taskId: string): Promise<OwnerTaskDetail> {
    const detail = await apiRequest<OwnerTaskDetail>(`/tasks/${taskId}`);
    return {
      ...detail,
      task: normalizeOwnerTask(detail.task),
    };
  },

  async updateTask(taskId: string, payload: CreateOwnerTaskRequest): Promise<OwnerTask> {
    const task = await apiRequest<OwnerTask>(`/tasks/${taskId}`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    });
    return normalizeOwnerTask(task);
  },

  async updateTaskState(taskId: string, state: OwnerTaskState): Promise<OwnerTask> {
    const task = await apiRequest<OwnerTask>(`/tasks/${taskId}/state`, {
      method: 'PUT',
      body: JSON.stringify({ state }),
    });
    return normalizeOwnerTask(task);
  },

  /** 删除任务(仅草稿/已结束状态允许删除) */
  deleteTask(taskId: string): Promise<void> {
    return apiRequest<void>(`/tasks/${taskId}`, {
      method: 'DELETE',
    });
  },

  listAssignableLabelers(): Promise<AssignableLabeler[]> {
    return apiRequest<AssignableLabeler[]>('/tasks/assignable-labelers');
  },

  listAssignableReviewers(): Promise<AssignableLabeler[]> {
    return apiRequest<AssignableLabeler[]>('/tasks/assignable-reviewers');
  },
};
