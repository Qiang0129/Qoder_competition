export const TURNSTILE_SCRIPT_ID = 'cloudflare-turnstile-script';
export const TURNSTILE_SCRIPT_URL = 'https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit';
export const LOAD_TIMEOUT_MS = 15_000;

export type TurnstileSize = 'normal' | 'compact' | 'flexible';
export type TurnstileTheme = 'light' | 'dark' | 'auto';

export interface TurnstileRenderOptions {
  sitekey: string;
  theme: TurnstileTheme;
  size: TurnstileSize;
  language: string;
  callback: (token: string) => void;
  'expired-callback': () => void;
  'error-callback': (errorCode: string) => void;
  'timeout-callback': () => void;
  'unsupported-callback': () => void;
  'before-interactive-callback': () => void;
  'after-interactive-callback': () => void;
}

export interface WindowTurnstile {
  render(container: HTMLElement, options: TurnstileRenderOptions): string;
  reset(widgetId?: string): void;
  remove(widgetId?: string): void;
}

declare global {
  interface Window {
    turnstile?: WindowTurnstile;
  }
}

let scriptPromise: Promise<void> | null = null;

function isApiReady() {
  return typeof window.turnstile?.render === 'function';
}

/**
 * 只共享尚未结束的加载过程。失败或超时后移除旧节点，保证手动重试会发起新请求，
 * 不会重新监听一个早已触发过 load/error 的 script 而永久等待。
 */
export function loadTurnstileScript(): Promise<void> {
  if (typeof window === 'undefined' || typeof document === 'undefined') {
    return Promise.reject(new Error('Turnstile requires a browser'));
  }
  if (isApiReady()) {
    return Promise.resolve();
  }
  if (scriptPromise) {
    return scriptPromise;
  }

  let resolvePromise!: () => void;
  let rejectPromise!: (error: Error) => void;
  const pending = new Promise<void>((resolve, reject) => {
    resolvePromise = resolve;
    rejectPromise = reject;
  });
  scriptPromise = pending;

  let settled = false;
  let script: HTMLScriptElement | null = null;
  let timeoutId: number | undefined;

  const finish = (error?: Error) => {
    if (settled) return;
    settled = true;
    if (timeoutId !== undefined) window.clearTimeout(timeoutId);
    script?.removeEventListener('load', handleLoad);
    script?.removeEventListener('error', handleError);
    if (scriptPromise === pending) scriptPromise = null;
    if (error) {
      script?.remove();
      rejectPromise(error);
    } else {
      resolvePromise();
    }
  };
  const handleLoad = () => {
    finish(isApiReady() ? undefined : new Error('Turnstile API unavailable after script load'));
  };
  const handleError = () => finish(new Error('Turnstile script could not be loaded'));

  try {
    // 没有共享中的加载且 API 不可用时，同 ID 节点已不能提供可靠的完成事件。
    document.getElementById(TURNSTILE_SCRIPT_ID)?.remove();
    script = document.createElement('script');
    script.id = TURNSTILE_SCRIPT_ID;
    script.src = TURNSTILE_SCRIPT_URL;
    script.async = true;
    script.defer = true;
    script.addEventListener('load', handleLoad);
    script.addEventListener('error', handleError);
    timeoutId = window.setTimeout(() => finish(new Error('Turnstile script load timed out')), LOAD_TIMEOUT_MS);
    document.head.appendChild(script);
  } catch {
    finish(new Error('Turnstile script could not be initialized'));
  }

  return pending;
}
