import test from 'node:test';
import assert from 'node:assert/strict';
import { checkAnswerCompletion, isAssignmentSubmissionProgress, isCurrentAnswerPageContext, isCurrentSavedDraft, submissionProgressPercent } from '../src/pages/labeler/answerCompletion.ts';
import { sameAnswerValues } from '../src/pages/labeler/assistantDraftGuard.ts';

const complete = () => ({ taskId: '7', total: 2, submittedCount: 2, pendingCount: 0, firstPendingAssignmentId: null });

test('异步动作只属于开始时的作业与历史项，切题、后退再返回或卸载都会失效', () => {
  const started = { assignmentId: '1', locationKey: '历史一', version: 1 };
  assert.equal(isCurrentAnswerPageContext(started, { ...started }, true), true);
  for (const current of [
    { ...started, assignmentId: '2' },
    { ...started, locationKey: '历史二' },
    { ...started, version: 3 },
  ]) {
    assert.equal(isCurrentAnswerPageContext(started, current, true), false);
  }
  assert.equal(isCurrentAnswerPageContext(started, started, false), false);
  const missing = { ...started, assignmentId: undefined };
  assert.equal(isCurrentAnswerPageContext(missing, missing, true), false);
});

test('保存等待期间外部切页，旧动作不能发提交请求，也不能回写新页的错误或忙碌状态', async () => {
  const started = { assignmentId: '1', locationKey: '历史一', version: 1 };
  let current = started;
  let release;
  const saving = new Promise((resolve) => { release = resolve; });
  const effects = [];
  let busy = '新页操作';
  const submitAfterSave = (async () => {
    try {
      await saving;
      if (!isCurrentAnswerPageContext(started, current, true)) return;
      effects.push('正式提交');
    } finally {
      if (isCurrentAnswerPageContext(started, current, true)) busy = null;
    }
  })();
  const failedSave = saving.then(() => { throw new Error('旧题保存失败'); }).catch((error) => {
    if (isCurrentAnswerPageContext(started, current, true)) effects.push(error.message);
  });

  current = { assignmentId: '2', locationKey: '历史二', version: 2 };
  release();
  await Promise.all([submitAfterSave, failedSave]);
  assert.deepEqual(effects, []);
  assert.equal(busy, '新页操作');
});

test('旧保存响应不能确认新输入、其他题目或不同模板的草稿', () => {
  const saved = { assignmentId: '1', itemId: '2', schemaDigest: 'schema', revision: 3, answer: { rating: 1 } };
  assert.equal(isCurrentSavedDraft(saved, saved), true);
  for (const current of [{ ...saved, revision: 4 }, { ...saved, assignmentId: '4' },
    { ...saved, itemId: '5' }, { ...saved, schemaDigest: 'new-schema' }]) {
    assert.equal(isCurrentSavedDraft(saved, current), false);
  }
});

test('只接受当前任务且计数一致的非空提交进度', () => {
  assert.equal(isAssignmentSubmissionProgress(complete(), '7'), true);
  for (const value of [null, { ...complete(), taskId: '8' }, { ...complete(), total: 0 },
    { ...complete(), submittedCount: 3 }, { ...complete(), pendingCount: -1 },
    { ...complete(), submittedCount: 1.5, pendingCount: 0.5 },
    { ...complete(), firstPendingAssignmentId: '9' },
    { ...complete(), submittedCount: 1, pendingCount: 1, firstPendingAssignmentId: 'default' },
    { ...complete(), submittedCount: 1, pendingCount: 1, firstPendingAssignmentId: 9 }]) {
    assert.equal(isAssignmentSubmissionProgress(value, '7'), false);
  }
  assert.equal(isAssignmentSubmissionProgress({ ...complete(), submittedCount: 1, pendingCount: 1,
    firstPendingAssignmentId: '9007199254740993' }, '7'), true);
});

test('仍有一道未提交时不会提前显示百分之百', () => {
  assert.equal(submissionProgressPercent({ ...complete(), total: 200, submittedCount: 199, pendingCount: 1 }), 99);
  assert.equal(submissionProgressPercent({ ...complete(), submittedCount: 0, pendingCount: 2 }), 0);
  assert.equal(submissionProgressPercent(complete()), 100);
});

test('完成检查必须等待最后修改保存后才读取进度', async () => {
  const calls = [];
  let release;
  const saved = new Promise((resolve) => { release = resolve; });
  const result = checkAnswerCompletion('7', async () => {
    calls.push('开始保存'); await saved; calls.push('保存完成'); return true;
  }, async (taskId) => { calls.push(`读取${taskId}`); return complete(); });
  assert.deepEqual(calls, ['开始保存']);
  release();
  assert.deepEqual(await result, complete());
  assert.deepEqual(calls, ['开始保存', '保存完成', '读取7']);
});

test('保存失败或读取失败不返回完成结果', async () => {
  let reads = 0;
  const read = async () => { reads++; return complete(); };
  assert.equal(await checkAnswerCompletion('7', async () => false, read), null);
  await assert.rejects(checkAnswerCompletion('7', async () => { throw new Error('保存中断'); }, read), /保存中断/);
  assert.equal(reads, 0);
  await assert.rejects(checkAnswerCompletion('7', async () => true, async () => { throw new Error('读取中断'); }), /读取中断/);
  await assert.rejects(checkAnswerCompletion('7', async () => true, async () => ({ ...complete(), taskId: '8' })), /提交进度返回异常/);
});

test('漏交和修改未重提由服务端待办数量决定，不以浏览进度代替', async () => {
  const pending = { ...complete(), submittedCount: 1, pendingCount: 1, firstPendingAssignmentId: '11' };
  assert.deepEqual(await checkAnswerCompletion('7', async () => true, async () => pending), pending);
});

test('对象字段顺序不算修改，值或数组顺序变化才要求重提', () => {
  assert.equal(sameAnswerValues({ rating: 1, detail: { a: 2, b: 3 } }, { detail: { b: 3, a: 2 }, rating: 1 }), true);
  assert.equal(sameAnswerValues({ rating: 1 }, { rating: 2 }), false);
  assert.equal(sameAnswerValues({ labels: ['a', 'b'] }, { labels: ['b', 'a'] }), false);
  assert.equal(sameAnswerValues({ rating: 1 }, { rating: 1 }), true);
});
