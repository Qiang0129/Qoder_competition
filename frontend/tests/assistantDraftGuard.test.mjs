import test from 'node:test';
import assert from 'node:assert/strict';
import { matchesDraft, mergeDraft, reverseChanges, snapshotDraft } from '../src/pages/labeler/assistantDraftGuard.ts';

const base = () => ({ assignmentId: '1', itemId: '2', schemaDigest: 'schema', version: 4, values: { rating: 'old', other: 1 } });

test('applies a whole proposal and undoes added and changed fields', () => {
  const before = base();
  const applied = mergeDraft(before, snapshotDraft(before), [{ fieldPath: 'rating', value: 'new' }, { fieldPath: 'extra', value: [1] }]);
  assert.equal(applied.version, 5);
  const undone = mergeDraft(applied, snapshotDraft(applied), reverseChanges(before, ['rating', 'extra']));
  assert.deepEqual(undone.values, before.values);
  assert.equal(before.values.rating, 'old');
});

test('rejects changes during audit, assignment switches and schema changes', () => {
  const expected = base();
  for (const changed of [{ ...base(), version: 6 }, { ...base(), assignmentId: '3' }, { ...base(), itemId: '4' },
    { ...base(), schemaDigest: 'new' }, { ...base(), values: { rating: 'manual' } }]) {
    assert.equal(matchesDraft(changed, expected), false);
    assert.equal(mergeDraft(changed, expected, [{ fieldPath: 'rating', value: 'AI' }]), null);
  }
});

test('manual edits after application prevent undo and prototype keys cannot be applied', () => {
  const before = base();
  const applied = mergeDraft(before, snapshotDraft(before), [{ fieldPath: 'rating', value: 'AI' }]);
  const manual = { ...applied, version: applied.version + 1, values: { ...applied.values, rating: 'human' } };
  assert.equal(mergeDraft(manual, applied, reverseChanges(before, ['rating'])), null);
  assert.equal(mergeDraft(before, snapshotDraft(before), [{ fieldPath: '__proto__', value: 'bad' }]), null);
  assert.equal(matchesDraft(before, undefined), false);
});

test('snapshotDraft and mergeDraft safely clone Proxy-wrapped array and file fields', () => {
  const tagsProxy = new Proxy(['tagA', 'tagB'], {});
  const filesProxy = new Proxy([new Proxy({ name: 'doc.pdf', url: '/api/files/1' }, {})], {});
  const reactiveDraft = {
    ...base(),
    values: {
      tags: tagsProxy,
      multi_choice: new Proxy(['a', 'b'], {}),
      file_upload: filesProxy,
    },
  };
  const snap = snapshotDraft(reactiveDraft);
  tagsProxy.push('tagC');
  assert.deepEqual(snap.values.tags, ['tagA', 'tagB']);
  assert.deepEqual(snap.values.file_upload, [{ name: 'doc.pdf', url: '/api/files/1' }]);

  const merged = mergeDraft(snap, snapshotDraft(snap), [
    { fieldPath: 'tags', value: new Proxy(['tagX'], {}) },
  ]);
  assert.deepEqual(merged.values.tags, ['tagX']);
});
