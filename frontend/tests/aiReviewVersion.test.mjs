import test from 'node:test';
import assert from 'node:assert/strict';
import { repairAiReviewVersion } from '../src/utils/textEncoding.ts';

// 历史规则名的 UTF-8 字节：同时含 Latin-1 与 Windows-1252 错解字符。
const legacyRuleName = Buffer.from(
  'C3A9C2BBCB9CC3A8C2AEC2A4C3A8C2B4C2A8C3A9E280A1C28FC3A9C2A2E2809EC3A5C2AEC2A1C3A8C2A7E2809EC3A5CB86E284A2',
  'hex',
).toString('utf8');

test('修复截图中的历史规则名，保留版本、分隔符与模型名', () => {
  assert.equal(
    repairAiReviewVersion(`${legacyRuleName} v1 · gpt-6.1-sol`),
    '默认质量预审规则 v1 · gpt-6.1-sol',
  );
});

test('无模型时仍能修复规则版本', () => {
  assert.equal(repairAiReviewVersion(`${legacyRuleName} v12`), '默认质量预审规则 v12');
  assert.equal(repairAiReviewVersion(legacyRuleName), '默认质量预审规则');
});

test('逐段处理，兼容正常中文模型与多段历史乱码', () => {
  assert.equal(
    repairAiReviewVersion(`${legacyRuleName} v1 · 中文审核模型`),
    '默认质量预审规则 v1 · 中文审核模型',
  );
  const legacyModel = Buffer.from('审核模型', 'utf8').toString('latin1');
  assert.equal(
    repairAiReviewVersion(`${legacyRuleName} v1 · ${legacyModel} · gpt-6.1-sol`),
    '默认质量预审规则 v1 · 审核模型 · gpt-6.1-sol',
  );
});

test('正常中英文、重音字符与原有空白不变', () => {
  for (const value of [
    '默认质量预审规则 v1 · gpt-6.1-sol',
    'Quality Review v2 · café-model',
    '规则·内部名称 v3 · 中文模型',
    '  默认质量预审规则 v1 · gpt-6.1-sol  ',
    '规则 v1 · 模型 A · 模型 B',
    'gpt-6.1-sol',
  ]) {
    assert.equal(repairAiReviewVersion(value), value);
  }
});

test('空值和不可恢复字符保持安全，不猜测补写名称', () => {
  assert.equal(repairAiReviewVersion(undefined), undefined);
  assert.equal(repairAiReviewVersion(''), '');
  assert.equal(repairAiReviewVersion('é\uFFFD v1 · gpt-6.1-sol'), 'é\uFFFD v1 · gpt-6.1-sol');
  assert.equal(repairAiReviewVersion('Ã v1 · gpt-6.1-sol'), 'Ã v1 · gpt-6.1-sol');
});
