/** 当前表单的本地版本；不作为后端数据库版本或跨设备锁。 */
export interface AssistantDraftSnapshot {
  assignmentId: string;
  itemId: string;
  schemaDigest?: string;
  version: number;
  values: Record<string, unknown>;
}

export interface AssistantDraftChange {
  fieldPath: string;
  value: unknown;
  remove?: boolean;
}

function safeClone<T>(value: T): T {
  try {
    return structuredClone(value);
  } catch {
    return clonePlainValue(value) as T;
  }
}

function clonePlainValue(value: unknown, seen = new WeakMap<object, unknown>()): unknown {
  if (value === null || typeof value !== 'object') {
    return typeof value === 'function' || typeof value === 'symbol' ? undefined : value;
  }
  if (value instanceof Date) return new Date(value.getTime());
  if (value instanceof RegExp) return new RegExp(value.source, value.flags);
  if (seen.has(value)) return seen.get(value);
  if (Array.isArray(value)) {
    const result: unknown[] = [];
    seen.set(value, result);
    for (let i = 0; i < value.length; i += 1) {
      result[i] = clonePlainValue(value[i], seen);
    }
    return result;
  }
  const result: Record<string, unknown> = {};
  seen.set(value, result);
  for (const [key, entry] of Object.entries(value)) {
    const cloned = clonePlainValue(entry, seen);
    if (cloned !== undefined) {
      result[key] = cloned;
    }
  }
  return result;
}

export function snapshotDraft(value: AssistantDraftSnapshot): AssistantDraftSnapshot {
  return safeClone(value);
}

function canonical(value: unknown): string {
  if (value === undefined) return 'undefined';
  if (Array.isArray(value)) return `[${value.map(canonical).join(',')}]`;
  if (value !== null && typeof value === 'object') {
    return `{${Object.entries(value).sort(([a], [b]) => a.localeCompare(b)).map(([k, v]) => `${JSON.stringify(k)}:${canonical(v)}`).join(',')}}`;
  }
  return JSON.stringify(value);
}

/** 草稿和正式答案按结构比较，字段顺序不构成修改，数组顺序仍属于答案内容。 */
export function sameAnswerValues(left: unknown, right: unknown): boolean {
  return canonical(left) === canonical(right);
}

/** 整份表单版本校验：等待审计时的编辑、切题、Schema 变化及编辑后再改回都会使建议失效。 */
export function matchesDraft(current: AssistantDraftSnapshot | undefined, expected: AssistantDraftSnapshot | undefined): boolean {
  return Boolean(current && expected && current.assignmentId === expected.assignmentId
    && current.itemId === expected.itemId && current.schemaDigest === expected.schemaDigest
    && current.version === expected.version && sameAnswerValues(current.values, expected.values));
}

/** 一次性合入所有字段；先校验再变更，不产生半组应用。 */
export function mergeDraft(current: AssistantDraftSnapshot, expected: AssistantDraftSnapshot,
  changes: AssistantDraftChange[]): AssistantDraftSnapshot | null {
  if (!matchesDraft(current, expected)) return null;
  const next = snapshotDraft(current);
  for (const change of changes) {
    if (['__proto__', 'constructor', 'prototype'].includes(change.fieldPath)) return null;
    if (change.remove) delete next.values[change.fieldPath];
    else next.values[change.fieldPath] = safeClone(change.value);
  }
  next.version++;
  return next;
}

export function reverseChanges(before: AssistantDraftSnapshot, paths: string[]): AssistantDraftChange[] {
  return paths.map((fieldPath) => ({ fieldPath, value: before.values[fieldPath], remove: !Object.prototype.hasOwnProperty.call(before.values, fieldPath) }));
}
