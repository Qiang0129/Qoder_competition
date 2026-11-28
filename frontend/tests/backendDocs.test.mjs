import test from 'node:test';
import assert from 'node:assert/strict';
import { resolveBackendDocsUrls } from '../src/api/backendDocs.ts';

const cases = [
  ['独立 API 域名', 'https://api.example.test/labelhub/api', 'https://site.example.test', 'https://api.example.test/labelhub'],
  ['同源根路径', '/api', 'https://site.example.test', 'https://site.example.test'],
  ['同源子路径', '/labelhub/api', 'https://site.example.test', 'https://site.example.test/labelhub'],
  ['本地直连', 'http://127.0.0.1:8080/api', 'http://localhost:5173', 'http://127.0.0.1:8080'],
  ['末尾斜杠', 'https://api.example.test/gateway/api/', 'https://site.example.test', 'https://api.example.test/gateway'],
  ['查询串和片段不带入文档地址', '/labelhub/api/?mode=test#section', 'https://site.example.test', 'https://site.example.test/labelhub'],
  ['仅移除末级 api', '/api/gateway/api', 'https://site.example.test', 'https://site.example.test/api/gateway'],
  ['保留其他名称的前缀', '/apiary', 'https://site.example.test', 'https://site.example.test/apiary'],
];

for (const [name, apiBaseUrl, origin, serviceUrl] of cases) {
  test(`文档地址：${name}`, () => {
    assert.deepEqual(resolveBackendDocsUrls(apiBaseUrl, origin), {
      swaggerUiUrl: `${serviceUrl}/swagger-ui/index.html`,
      openApiUrl: `${serviceUrl}/v3/api-docs`,
    });
  });
}
