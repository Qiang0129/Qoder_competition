/** 每次入队时冻结作业身份、表单修订号与答案，避免等待期间引用被后续编辑改写。 */
export interface AnswerDraftSaveSnapshot {
  assignmentId: string;
  itemId: string;
  schemaDigest?: string;
  revision: number;
  answer: Record<string, unknown>;
  /** 仅用于前端去重；重新挂载后的相同修订号不能合并为旧页面的保存。 */
  sourceId?: number;
}

export type AnswerDraftSaveIdentity = Pick<AnswerDraftSaveSnapshot, 'assignmentId' | 'itemId' | 'schemaDigest'>;

function saveIdentityKey(identity: AnswerDraftSaveIdentity): string {
  return JSON.stringify([identity.assignmentId, identity.itemId, identity.schemaDigest ?? null]);
}

/**
 * 安全深拷贝，避免 Formily 响应式 Proxy 或不可克隆字段触发 structuredClone DataCloneError。
 * 优先使用原生 structuredClone；遇到不可克隆对象时降级为递归提取纯数据结构。
 */
export function safeDeepClone<T>(value: T): T {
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

/**
 * 同一答题页的草稿请求共用单路队列，保证旧草稿先落库、新草稿后落库。
 * 保存失败仍返回给调用方；内部恢复链路只让后续重试继续，不把失败伪装成成功。
 */
export function createAnswerDraftSaveQueue(save: (snapshot: AnswerDraftSaveSnapshot) => Promise<void>) {
  let tail = Promise.resolve();
  const inFlight = new Map<string, Promise<void>>();
  const latestByIdentity = new Map<string, Promise<void>>();

  function enqueue(snapshot: AnswerDraftSaveSnapshot): Promise<void> {
    const identityKey = saveIdentityKey(snapshot);
    const key = JSON.stringify([identityKey, snapshot.sourceId ?? null, snapshot.revision]);
    const existing = inFlight.get(key);
    if (existing) return existing;

    const frozen = safeDeepClone(snapshot);
    const work = tail.catch(() => undefined).then(() => save(frozen));
    tail = work;
    inFlight.set(key, work);
    latestByIdentity.set(identityKey, work);
    const remove = () => {
      if (inFlight.get(key) === work) inFlight.delete(key);
    };
    // 两个分支都清理已结束的请求，不长期缓存修订号，也不制造无人处理的拒绝链。
    void work.then(remove, remove);
    return work;
  }

  async function drain(identity?: AnswerDraftSaveIdentity): Promise<void> {
    const identityKey = identity ? saveIdentityKey(identity) : undefined;
    // 等待期间若仍有新修改入队，也必须等到最新一次保存结束后才能继续提交或离开。
    for (;;) {
      const current = tail;
      if (identityKey === undefined) {
        await current;
      } else {
        // 串行链仍须排空，但其他题的失败不能污染只读题；本题失败必须保留到重试成功。
        await current.catch(() => undefined);
        if (tail !== current) continue;
        const latest = latestByIdentity.get(identityKey);
        try {
          await latest;
        } catch (error) {
          if (tail !== current || latestByIdentity.get(identityKey) !== latest) continue;
          throw error;
        }
      }
      if (tail === current) return;
    }
  }

  /** 加载详情只等待已发出的写入结束；失败仍由严格 drain 返回，不能阻断重新读取真实草稿。 */
  async function settle(): Promise<void> {
    for (;;) {
      const current = tail;
      await current.catch(() => undefined);
      if (tail === current) return;
    }
  }

  return { enqueue, drain, settle };
}

/**
 * 同一登录会话内的答题页实例共享保存顺序，避免卸载后重进时，旧 PUT 在提交后重建草稿。
 * 会话凭据只留在闭包中；快照、去重键和接口载荷都只使用无敏感信息的页面来源编号。
 */
export function createAnswerDraftSaveRuntime(
  readSessionIdentity: () => string | null,
  save: (snapshot: AnswerDraftSaveSnapshot) => Promise<void>,
) {
  let sessionIdentity: string | null | undefined;
  let sessionVersion = 0;
  let nextSourceId = 0;
  let sharedQueue: ReturnType<typeof createAnswerDraftSaveQueue> | undefined;

  function isCurrentSession(identity: string | null, version: number): boolean {
    return !!identity && sessionIdentity === identity && sessionVersion === version
      && readSessionIdentity() === identity;
  }

  function assertCurrentSession(identity: string | null, version: number) {
    if (!isCurrentSession(identity, version)) {
      throw new Error('登录会话已变更，请重新进入答题页后继续');
    }
  }

  function createSource() {
    const identity = readSessionIdentity();
    if (!sharedQueue || sessionIdentity !== identity) {
      sessionIdentity = identity;
      const version = ++sessionVersion;
      sharedQueue = createAnswerDraftSaveQueue((snapshot) => {
        // 校验与发起请求之间不能 await，避免旧排队草稿在换账号后借用新会话发送。
        assertCurrentSession(identity, version);
        return save(snapshot);
      });
    }
    const queue = sharedQueue;
    const version = sessionVersion;
    const sourceId = ++nextSourceId;
    return {
      isCurrentSession: () => isCurrentSession(identity, version),
      enqueue(snapshot: AnswerDraftSaveSnapshot): Promise<void> {
        if (!isCurrentSession(identity, version)) {
          return Promise.reject(new Error('登录会话已变更，请重新进入答题页后继续'));
        }
        return queue.enqueue({ ...snapshot, sourceId });
      },
      async drain(draftIdentity?: AnswerDraftSaveIdentity): Promise<void> {
        assertCurrentSession(identity, version);
        await queue.drain(draftIdentity);
        assertCurrentSession(identity, version);
      },
      async settle(): Promise<void> {
        assertCurrentSession(identity, version);
        await queue.settle();
        assertCurrentSession(identity, version);
      },
    };
  }

  return { createSource };
}
