import test from 'node:test';
import assert from 'node:assert/strict';
import { buildModelListRequest } from '../src/pages/aiReviewer/modelListRequest.ts';

const baseForm = () => ({
  apiBaseUrl: ' https://provider.example/v1 ',
  useFullUrl: false,
  apiKey: '',
});

test('编辑未启用配置时将查询绑定到该配置且不提交掩码', () => {
  const request = buildModelListRequest({ ...baseForm(), apiKeyMask: '测试掩码' }, '42');

  assert.deepEqual(JSON.parse(JSON.stringify(request)), {
    apiBaseUrl: 'https://provider.example/v1',
    useFullUrl: false,
    configId: '42',
  });
});

test('新建和复制配置不继承来源配置 ID 或密钥掩码', () => {
  const form = { ...baseForm(), configId: '42', apiKeyMask: '测试掩码', apiKey: ' 测试新密钥 ' };

  assert.deepEqual(buildModelListRequest(form), {
    apiBaseUrl: 'https://provider.example/v1',
    useFullUrl: false,
    apiKey: '测试新密钥',
  });
  assert.equal(form.apiKey, ' 测试新密钥 ');
});

test('旧接口占位 ID 和无效 ID 不作为配置引用发送', () => {
  for (const configId of ['default', '0', '-1', '1.5', '1e3', '']) {
    assert.equal(Object.hasOwn(buildModelListRequest(baseForm(), configId), 'configId'), false);
  }
});

test('配置 ID 保持字符串精度且保留完整 URL 模式', () => {
  const request = buildModelListRequest({ ...baseForm(), useFullUrl: true }, '9223372036854775807');

  assert.equal(request.configId, '9223372036854775807');
  assert.equal(request.useFullUrl, true);
});
