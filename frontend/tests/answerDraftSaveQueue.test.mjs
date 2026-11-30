import test from 'node:test';
import assert from 'node:assert/strict';
import { createAnswerDraftSaveQueue, createAnswerDraftSaveRuntime, safeDeepClone } from '../src/pages/labeler/answerDraftSaveQueue.ts';

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((resolvePromise, rejectPromise) => {
    resolve = resolvePromise;
    reject = rejectPromise;
  });
  return { promise, resolve, reject };
}

function snapshot(revision = 1, overrides = {}) {
  return {
    assignmentId: '作业一',
    itemId: '题目一',
    schemaDigest: '模板一',
    revision,
    answer: { label: '初稿', nested: { values: ['甲'] } },
    ...overrides,
  };
}

const advance = () => new Promise((resolve) => setImmediate(resolve));

test('新草稿必须等待旧草稿完成，避免旧请求晚到覆盖新答案', async () => {
  const first = deferred();
  const writes = [];
  const queue = createAnswerDraftSaveQueue(async (value) => {
    writes.push(value.revision);
    if (value.revision === 1) await first.promise;
  });

  const oldSave = queue.enqueue(snapshot(1));
  const newSave = queue.enqueue(snapshot(2));
  await advance();
  assert.deepEqual(writes, [1]);
  first.resolve();
  await Promise.all([oldSave, newSave]);
  assert.deepEqual(writes, [1, 2]);
});

test('排队时立即复制嵌套答案，后续编辑不会改写等待中的快照', async () => {
  const first = deferred();
  const writes = [];
  const queue = createAnswerDraftSaveQueue(async (value) => {
    if (value.revision === 1) await first.promise;
    writes.push(value);
  });

  queue.enqueue(snapshot(1));
  const source = snapshot(2);
  const pending = queue.enqueue(source);
  source.assignmentId = '另一份作业';
  source.answer.label = '后续编辑';
  source.answer.nested.values.push('乙');
  first.resolve();
  await pending;

  assert.equal(writes[1].assignmentId, '作业一');
  assert.deepEqual(writes[1].answer, { label: '初稿', nested: { values: ['甲'] } });
});

test('同作业身份和修订号的并发保存共用请求，完成后仍允许再次保存', async () => {
  const pending = deferred();
  let calls = 0;
  const queue = createAnswerDraftSaveQueue(async () => {
    calls += 1;
    await pending.promise;
  });

  const first = queue.enqueue(snapshot());
  const duplicate = queue.enqueue(snapshot());
  assert.equal(first, duplicate);
  await advance();
  assert.equal(calls, 1);
  pending.resolve();
  await first;
  await queue.enqueue(snapshot());
  assert.equal(calls, 2);
});

test('不同作业、题目或模板即使修订号相同，也不会被错误合并', async () => {
  const writes = [];
  const queue = createAnswerDraftSaveQueue(async (value) => { writes.push(value); });
  await Promise.all([
    queue.enqueue(snapshot()),
    queue.enqueue(snapshot(1, { assignmentId: '作业二' })),
    queue.enqueue(snapshot(1, { itemId: '题目二' })),
    queue.enqueue(snapshot(1, { schemaDigest: '模板二' })),
    queue.enqueue(snapshot(1, { schemaDigest: undefined })),
  ]);
  assert.equal(writes.length, 5);
});

test('保存失败会让保存与排空操作失败，重试成功后队列可恢复', async () => {
  const failure = new Error('草稿保存失败');
  let calls = 0;
  const queue = createAnswerDraftSaveQueue(async () => {
    calls += 1;
    if (calls === 1) throw failure;
  });

  const first = queue.enqueue(snapshot());
  const drained = queue.drain();
  await Promise.all([
    assert.rejects(first, (error) => error === failure),
    assert.rejects(drained, (error) => error === failure),
  ]);
  await assert.rejects(queue.drain(), (error) => error === failure);
  await queue.enqueue(snapshot());
  await queue.drain();
  assert.equal(calls, 2);
});

test('前一次失败不会阻止已经排队的新修订保存', async () => {
  const first = deferred();
  const writes = [];
  const queue = createAnswerDraftSaveQueue(async (value) => {
    writes.push(value.revision);
    if (value.revision === 1) await first.promise;
  });

  const oldSave = queue.enqueue(snapshot(1));
  const rejected = assert.rejects(oldSave, /保存中断/);
  const newSave = queue.enqueue(snapshot(2));
  first.reject(new Error('保存中断'));
  await rejected;
  await newSave;
  await queue.drain();
  assert.deepEqual(writes, [1, 2]);
});

test('排空等待期间新增的草稿也必须保存完毕', async () => {
  const first = deferred();
  const second = deferred();
  const queue = createAnswerDraftSaveQueue(async (value) => {
    await (value.revision === 1 ? first.promise : second.promise);
  });
  queue.enqueue(snapshot(1));
  let finished = false;
  const drain = queue.drain().then(() => { finished = true; });
  await advance();
  assert.equal(finished, false);
  queue.enqueue(snapshot(2));
  first.resolve();
  await advance();
  assert.equal(finished, false);
  second.resolve();
  await drain;
  assert.equal(finished, true);
});

test('空队列无需任何请求即可排空，同步异常也可在后续保存重试', async () => {
  let fail = true;
  const queue = createAnswerDraftSaveQueue(() => {
    if (fail) throw new Error('请求尚未发出');
    return Promise.resolve();
  });
  await queue.drain();
  await assert.rejects(queue.enqueue(snapshot()), /请求尚未发出/);
  fail = false;
  await queue.enqueue(snapshot());
  await queue.drain();
});

test('旧题异步保存失败后，切到无新增保存的只读题仍可排空，原题失败不能伪装成成功', async () => {
  const pending = deferred();
  const writes = [];
  const queue = createAnswerDraftSaveQueue(async (value) => {
    writes.push(value.assignmentId);
    await pending.promise;
  });
  const original = snapshot();
  const readonly = { assignmentId: '作业二', itemId: '题目二', schemaDigest: '模板二' };
  const saving = queue.enqueue(original);
  const rejected = assert.rejects(saving, /旧题保存中断/);
  await advance();

  let drained = false;
  const leavingReadonly = queue.drain(readonly).then(() => { drained = true; });
  await advance();
  assert.equal(drained, false);
  pending.reject(new Error('旧题保存中断'));
  await rejected;
  await leavingReadonly;
  await queue.drain(readonly);
  assert.deepEqual(writes, ['作业一']);
  await assert.rejects(queue.drain(original), /旧题保存中断/);
});

test('另一题保存成功不能清除原题失败，只有原身份重试成功才恢复', async () => {
  let failOriginal = true;
  const original = snapshot();
  const other = snapshot(1, { assignmentId: '作业二' });
  const queue = createAnswerDraftSaveQueue(async (value) => {
    if (value.assignmentId === original.assignmentId && failOriginal) throw new Error('原题仍未保存');
  });
  await assert.rejects(queue.enqueue(original), /原题仍未保存/);
  await queue.enqueue(other);
  await queue.drain(other);
  await assert.rejects(queue.drain(original), /原题仍未保存/);
  await queue.drain({ ...original, itemId: '另一题目' });
  await queue.drain({ ...original, schemaDigest: '另一模板' });

  failOriginal = false;
  await queue.enqueue(snapshot(2));
  await queue.drain(original);
});

test('按身份排空也会等待期间新入队的修订，较早失败不拦截较新重试', async () => {
  const first = deferred();
  const retry = deferred();
  const queue = createAnswerDraftSaveQueue(async (value) => {
    await (value.revision === 1 ? first.promise : retry.promise);
  });
  const saving = queue.enqueue(snapshot(1));
  const rejected = assert.rejects(saving, /第一次保存失败/);
  let finished = false;
  const drain = queue.drain(snapshot()).then(() => { finished = true; });
  await advance();
  const savedRetry = queue.enqueue(snapshot(2));
  first.reject(new Error('第一次保存失败'));
  await rejected;
  await advance();
  assert.equal(finished, false);
  retry.resolve();
  await savedRetry;
  await drain;
  assert.equal(finished, true);
});

test('卸载重进同题后相同修订号仍分别保存，旧 PUT、新 PUT、正式提交和完成检查保持顺序', async () => {
  const oldRequest = deferred();
  const calls = [];
  const saved = [];
  let draft;
  let annotation;
  const runtime = createAnswerDraftSaveRuntime(() => '合成会话甲', async (value) => {
    saved.push(value);
    const label = value.answer.label;
    calls.push(`${label}开始`);
    if (label === '旧页面') await oldRequest.promise;
    draft = structuredClone(value.answer);
    calls.push(`${label}落库`);
  });
  const oldPage = runtime.createSource();
  const savingOld = oldPage.enqueue(snapshot(1, { answer: { label: '旧页面' } }));
  await advance();

  const newPage = runtime.createSource();
  const savingNew = newPage.enqueue(snapshot(1, { answer: { label: '重进页面' } }));
  const submitAndComplete = (async () => {
    await savingNew;
    await newPage.drain(snapshot());
    calls.push('正式提交');
    annotation = { label: '重进页面' };
    draft = undefined;
    calls.push('完成检查');
    return !draft;
  })();
  await advance();
  assert.deepEqual(calls, ['旧页面开始']);
  oldRequest.resolve();
  await savingOld;
  assert.equal(await submitAndComplete, true);
  assert.deepEqual(calls, ['旧页面开始', '旧页面落库', '重进页面开始', '重进页面落库', '正式提交', '完成检查']);
  assert.deepEqual(annotation, { label: '重进页面' });
  assert.equal(draft, undefined);
  assert.notEqual(saved[0].sourceId, saved[1].sourceId);
  assert.equal(Number.isSafeInteger(saved[0].sourceId), true);
  assert.equal(Number.isSafeInteger(saved[1].sourceId), true);
});

test('新实例只查看提交快照时，不发 PUT 也会等待旧实例保存结束', async () => {
  const pending = deferred();
  let writes = 0;
  const runtime = createAnswerDraftSaveRuntime(() => '合成会话甲', async () => {
    writes++;
    await pending.promise;
  });
  const saving = runtime.createSource().enqueue(snapshot());
  await advance();
  const readonlyPage = runtime.createSource();
  let finished = false;
  const drain = readonlyPage.drain(snapshot()).then(() => { finished = true; });
  await advance();
  assert.equal(finished, false);
  pending.resolve();
  await saving;
  await drain;
  assert.equal(writes, 1);
  assert.equal(finished, true);
});

test('重进题目先等旧 PUT 结束再读取详情，恢复的必须是刚保存的最新草稿', async () => {
  const pending = deferred();
  const calls = [];
  let persisted = { label: '进入前的旧草稿' };
  const runtime = createAnswerDraftSaveRuntime(() => '合成会话甲', async (value) => {
    calls.push('旧 PUT 开始');
    await pending.promise;
    persisted = structuredClone(value.answer);
    calls.push('旧 PUT 落库');
  });
  const saving = runtime.createSource().enqueue(snapshot(1, { answer: { label: '离开前最新修改' } }));
  await advance();
  const newPage = runtime.createSource();
  const loadItem = (async () => {
    await newPage.settle();
    calls.push('GET 详情');
    return structuredClone(persisted);
  })();
  await advance();
  assert.deepEqual(calls, ['旧 PUT 开始']);
  pending.resolve();
  await saving;
  assert.deepEqual(await loadItem, { label: '离开前最新修改' });
  assert.deepEqual(calls, ['旧 PUT 开始', '旧 PUT 落库', 'GET 详情']);
});

test('加载等待忽略旧请求失败以便重新读取，但不能清除后续严格排空的本题失败', async () => {
  const pending = deferred();
  const runtime = createAnswerDraftSaveRuntime(() => '合成会话甲', async () => { await pending.promise; });
  const saving = runtime.createSource().enqueue(snapshot());
  const rejected = assert.rejects(saving, /旧请求失败/);
  const newPage = runtime.createSource();
  const loadItem = newPage.settle().then(() => ({ label: '服务端真实草稿' }));
  pending.reject(new Error('旧请求失败'));
  await rejected;
  assert.deepEqual(await loadItem, { label: '服务端真实草稿' });
  await assert.rejects(newPage.drain(snapshot()), /旧请求失败/);
  await newPage.drain({ ...snapshot(), assignmentId: '作业二' });
});

test('加载等待期间新增的保存也必须完成，再返回最新可读取状态', async () => {
  const first = deferred();
  const second = deferred();
  const queue = createAnswerDraftSaveQueue(async (value) => {
    await (value.revision === 1 ? first.promise : second.promise);
  });
  const firstSave = queue.enqueue(snapshot(1));
  let finished = false;
  const settling = queue.settle().then(() => { finished = true; });
  await advance();
  const secondSave = queue.enqueue(snapshot(2));
  first.resolve();
  await firstSave;
  await advance();
  assert.equal(finished, false);
  second.resolve();
  await secondSave;
  await settling;
  assert.equal(finished, true);
});

test('换登录会话后旧排队保存不会借用新身份发送，新会话可以独立保存', async () => {
  const pending = deferred();
  let session = '合成会话甲';
  const writes = [];
  const runtime = createAnswerDraftSaveRuntime(() => session, async (value) => {
    writes.push({ session, revision: value.revision, snapshot: value });
    if (value.revision === 1) await pending.promise;
  });
  const oldPage = runtime.createSource();
  assert.equal(oldPage.isCurrentSession(), true);
  const started = oldPage.enqueue(snapshot(1));
  const queued = oldPage.enqueue(snapshot(2));
  const rejected = assert.rejects(queued, /登录会话已变更/);
  await advance();

  session = '合成会话乙';
  assert.equal(oldPage.isCurrentSession(), false);
  const newPage = runtime.createSource();
  await newPage.enqueue(snapshot(3));
  await newPage.drain(snapshot());
  await assert.rejects(oldPage.enqueue(snapshot(4)), /登录会话已变更/);
  await assert.rejects(oldPage.drain(snapshot()), /登录会话已变更/);
  pending.resolve();
  await started;
  await rejected;

  assert.deepEqual(writes.map(({ session: owner, revision }) => [owner, revision]), [['合成会话甲', 1], ['合成会话乙', 3]]);
  for (const write of writes) {
    assert.equal(JSON.stringify(write.snapshot).includes('合成会话'), false);
  }
});

test('会话在排空等待期间失效时返回失败，退出后恢复相同凭据也不能复用旧来源', async () => {
  const pending = deferred();
  let session = '合成会话甲';
  const runtime = createAnswerDraftSaveRuntime(() => session, async () => { await pending.promise; });
  const oldPage = runtime.createSource();
  const saving = oldPage.enqueue(snapshot());
  const rejected = assert.rejects(oldPage.drain(snapshot()), /登录会话已变更/);
  const settledRejected = assert.rejects(oldPage.settle(), /登录会话已变更/);
  await advance();
  session = null;
  const signedOut = runtime.createSource();
  runtime.createSource();
  await assert.rejects(signedOut.enqueue(snapshot()), /登录会话已变更/);
  await assert.rejects(signedOut.drain(snapshot()), /登录会话已变更/);
  await assert.rejects(signedOut.settle(), /登录会话已变更/);
  session = '合成会话甲';
  const newPage = runtime.createSource();
  await assert.rejects(oldPage.enqueue(snapshot(2)), /登录会话已变更/);
  pending.resolve();
  await saving;
  await rejected;
  await settledRejected;
  await newPage.enqueue(snapshot(3));
  await newPage.drain(snapshot());
});

test('含 tags、multi-choice、file-upload 的 Proxy 响应式数组字段可安全入队并冻结快照', async () => {
  const first = deferred();
  const writes = [];
  const queue = createAnswerDraftSaveQueue(async (value) => {
    if (value.revision === 1) await first.promise;
    writes.push(value);
  });

  const reactiveTags = new Proxy(['质量高', '需复核'], {});
  const reactiveMultiChoice = new Proxy(['opt_a', 'opt_c'], {});
  const reactiveFileItem = new Proxy({ uid: 'f-1', name: 'sample.png', url: '/files/sample.png' }, {});
  const reactiveFiles = new Proxy([reactiveFileItem], {});

  queue.enqueue(snapshot(1));
  const pending = queue.enqueue(snapshot(2, {
    answer: {
      tags: reactiveTags,
      multi_choice: reactiveMultiChoice,
      file_upload: reactiveFiles,
      extraFn: () => 'ignored',
    },
  }));

  // 入队后再修改原始响应式数组和对象，不应污染已冻结的草稿快照
  reactiveTags.push('后续新增');
  reactiveMultiChoice.pop();
  reactiveFileItem.name = 'changed.png';
  first.resolve();
  await pending;

  assert.equal(writes.length, 2);
  assert.deepEqual(writes[1].answer, {
    tags: ['质量高', '需复核'],
    multi_choice: ['opt_a', 'opt_c'],
    file_upload: [{ uid: 'f-1', name: 'sample.png', url: '/files/sample.png' }],
  });
  // 结果应是纯对象，可被原生 structuredClone 再次克隆
  assert.deepEqual(structuredClone(writes[1].answer), writes[1].answer);
  assert.deepEqual(safeDeepClone({ tags: reactiveTags }), { tags: ['质量高', '需复核', '后续新增'] });
});
