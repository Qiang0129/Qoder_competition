import { defineConfig, loadConfigFromFile, loadEnv, type UserConfig } from 'vite';
import react from '@vitejs/plugin-react';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { existsSync } from 'node:fs';

// 读取 package.json 的 version,后续注入到 import.meta.env.VITE_APP_VERSION,
// 让左侧导航栏底部展示的版本号始终与发布版本一致。
const pkg = JSON.parse(
  readFileSync(fileURLToPath(new URL('./package.json', import.meta.url)), 'utf-8'),
) as { version: string };
const frontendRoot = fileURLToPath(new URL('./', import.meta.url));
const repoRoot = fileURLToPath(new URL('../', import.meta.url));

export default defineConfig(async ({ command, mode }) => {
  const env = loadEnv(mode, process.cwd(), '');
  const appBasePath = env.VITE_APP_BASE_PATH ?? '/';
  const appVersion = env.VITE_APP_VERSION?.trim() || pkg.version;
  const devBackendTarget = process.env.VITE_DEV_PROXY_TARGET ?? 'http://127.0.0.1:8080';

  const config: UserConfig = {
    plugins: [react()],
    base: appBasePath,
    define: {
      // 优先使用 .env 中显式指定的版本,缺省回落到 package.json
      'import.meta.env.VITE_APP_VERSION': JSON.stringify(appVersion),
    },
    server: {
      host: '0.0.0.0',
      port: 5173,
      fs: {
        allow: [frontendRoot, repoRoot],
      },
      proxy: {
        '/api': {
          // 后端端口可用 VITE_DEV_PROXY_TARGET 覆盖，默认沿用 compose 约定的 8080
          target: devBackendTarget,
          changeOrigin: true,
        },
        // 同源开发入口也需代理 SpringDoc 页面、静态资源及其 JSON 配置。
        '/swagger-ui': {
          target: devBackendTarget,
          changeOrigin: true,
        },
        '/v3/api-docs': {
          target: devBackendTarget,
          changeOrigin: true,
        },
      },
    },
    preview: {
      host: '0.0.0.0',
      port: 4173,
    },
  };

  // 加载本地覆盖配置（vite.config.local.ts，已被 git ignore）。
  // 必须通过 Vite 的 loadConfigFromFile 加载：Node 原生 import() 不认识 .ts 扩展名，
  // 会直接抛 ERR_UNKNOWN_FILE_EXTENSION 导致 dev server 启动失败。
  const localConfigPath = fileURLToPath(new URL('./vite.config.local.ts', import.meta.url));
  if (existsSync(localConfigPath)) {
    const loaded = await loadConfigFromFile({ command, mode }, localConfigPath);
    if (loaded?.config) {
      return mergeConfig(config, loaded.config);
    }
  }

  return config;
});

/**
 * 深度合并两个 Vite 配置对象
 * - 数组类型字段（如 plugins）会拼接
 * - 对象类型字段会递归合并
 * - 其他字段以覆盖配置为准
 */
function mergeConfig(base: UserConfig, override: UserConfig): UserConfig {
  const result = { ...base };

  for (const key of Object.keys(override) as (keyof UserConfig)[]) {
    const baseValue = base[key];
    const overrideValue = override[key];

    if (Array.isArray(baseValue) && Array.isArray(overrideValue)) {
      // 数组字段（如 plugins）拼接
      result[key] = [...baseValue, ...overrideValue] as any;
    } else if (
      baseValue && overrideValue &&
      typeof baseValue === 'object' && typeof overrideValue === 'object' &&
      !Array.isArray(baseValue) && !Array.isArray(overrideValue)
    ) {
      // 对象字段递归合并
      result[key] = { ...baseValue, ...overrideValue } as any;
    } else {
      // 其他字段直接覆盖
      result[key] = overrideValue as any;
    }
  }

  return result;
}
