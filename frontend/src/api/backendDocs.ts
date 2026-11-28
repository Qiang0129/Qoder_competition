/** 从 API 入口定位同一后端服务的文档，保留网关前缀及独立域名。 */
export function resolveBackendDocsUrls(apiBaseUrl: string, pageOrigin: string) {
  const apiUrl = new URL(apiBaseUrl, pageOrigin);
  // Controller 的 /api 与 SpringDoc 的 /swagger-ui、/v3 是同级路径。
  const servicePath = apiUrl.pathname.replace(/\/+$/, '').replace(/\/api$/, '');
  const documentUrl = (path: string) => {
    const url = new URL(apiUrl);
    url.pathname = `${servicePath}/${path}`;
    url.search = '';
    url.hash = '';
    return url.href;
  };

  return {
    swaggerUiUrl: documentUrl('swagger-ui/index.html'),
    openApiUrl: documentUrl('v3/api-docs'),
  };
}
