import {
  forwardRef,
  useCallback,
  useEffect,
  useImperativeHandle,
  useRef,
  useState,
} from 'react';

import {
  loadTurnstileScript,
  type TurnstileSize,
  type TurnstileTheme,
} from './turnstileLoader';

const VERIFICATION_SLOW_MS = 30_000;

type VerificationStatus = 'inactive' | 'loading' | 'verifying' | 'success'
  | 'error' | 'expired' | 'timeout' | 'unsupported';
type VerificationState = { status: VerificationStatus; errorCode?: string };

export interface TurnstileWidgetHandle {
  reset: () => void;
}

interface TurnstileWidgetProps {
  siteKey: string;
  size?: TurnstileSize;
  theme?: TurnstileTheme;
  language?: string;
  className?: string;
  active?: boolean;
  onTokenChange: (token: string | null) => void;
  onExpire?: () => void;
  onError?: () => void;
}

function errorMessage(state: VerificationState) {
  switch (state.status) {
    case 'error': return '人机验证未能完成，请检查网络后重试';
    case 'expired': return '人机验证已过期，请重新验证';
    case 'timeout': return '人机验证已超时，请重新验证';
    case 'unsupported': return '当前浏览器不支持人机验证，请更新浏览器后重试';
    default: return null;
  }
}

const TurnstileWidget = forwardRef<TurnstileWidgetHandle, TurnstileWidgetProps>(
  (
    {
      siteKey,
      size = 'normal',
      theme = 'light',
      language = 'zh-CN',
      className,
      active = true,
      onTokenChange,
      onExpire,
      onError,
    },
    ref,
  ) => {
    const containerRef = useRef<HTMLDivElement | null>(null);
    const callbacksRef = useRef({ onTokenChange, onExpire, onError });
    const generationRef = useRef(0);
    const [attempt, setAttempt] = useState(0);
    const [state, setState] = useState<VerificationState>({ status: active ? 'loading' : 'inactive' });
    const [slow, setSlow] = useState(false);

    useEffect(() => {
      callbacksRef.current = { onTokenChange, onExpire, onError };
    }, [onTokenChange, onExpire, onError]);

    const retry = useCallback(() => {
      // 立即作废旧回调，避免点击重试到下一次 effect 清理之间又收到旧 token。
      generationRef.current += 1;
      callbacksRef.current.onTokenChange(null);
      setSlow(false);
      setAttempt((value) => value + 1);
    }, []);

    useImperativeHandle(ref, () => ({ reset: retry }), [retry]);

    useEffect(() => {
      const generation = ++generationRef.current;
      let disposed = false;
      let widgetId: string | null = null;
      let slowTimer: number | undefined;
      let completed = false;
      let interactive = false;
      const current = () => !disposed && generationRef.current === generation;
      const clearSlowTimer = () => {
        if (slowTimer !== undefined) window.clearTimeout(slowTimer);
        slowTimer = undefined;
      };
      const startSlowTimer = () => {
        clearSlowTimer();
        if (!current() || completed || interactive) return;
        slowTimer = window.setTimeout(() => {
          if (current() && !completed && !interactive) setSlow(true);
        }, VERIFICATION_SLOW_MS);
      };
      const fail = (status: 'error' | 'expired' | 'timeout' | 'unsupported', errorCode?: string) => {
        if (!current()) return;
        completed = false;
        clearSlowTimer();
        setSlow(false);
        callbacksRef.current.onTokenChange(null);
        setState({ status, errorCode });
        if (status === 'expired') callbacksRef.current.onExpire?.();
        else callbacksRef.current.onError?.();
      };

      callbacksRef.current.onTokenChange(null);
      setSlow(false);
      setState({ status: active ? 'loading' : 'inactive' });

      if (active) {
        void loadTurnstileScript()
          .then(() => {
            if (!current() || !containerRef.current) return;
            const api = window.turnstile;
            if (!api || typeof api.render !== 'function') {
              fail('error');
              return;
            }
            setState({ status: 'verifying' });
            widgetId = api.render(containerRef.current, {
              sitekey: siteKey,
              theme,
              size,
              language,
              callback: (token) => {
                if (!current()) return;
                if (!token.trim()) {
                  fail('error');
                  return;
                }
                completed = true;
                clearSlowTimer();
                setSlow(false);
                setState({ status: 'success' });
                callbacksRef.current.onTokenChange(token);
              },
              'expired-callback': () => fail('expired'),
              'error-callback': (code) => {
                // 只展示提供方固定格式的错误码，不展示任意异常、响应或 token 原文。
                const safeCode = typeof code === 'string' && /^\d{6}$/.test(code) ? code : undefined;
                fail('error', safeCode);
              },
              'timeout-callback': () => fail('timeout'),
              'unsupported-callback': () => fail('unsupported'),
              'before-interactive-callback': () => {
                if (!current()) return;
                interactive = true;
                clearSlowTimer();
                setSlow(false);
              },
              'after-interactive-callback': () => {
                if (!current()) return;
                interactive = false;
                startSlowTimer();
              },
            });
            startSlowTimer();
          })
          .catch(() => fail('error'));
      }

      return () => {
        disposed = true;
        clearSlowTimer();
        callbacksRef.current.onTokenChange(null);
        if (widgetId !== null && window.turnstile) {
          try {
            window.turnstile.remove(widgetId);
          } catch {
            // 外部脚本已销毁实例时不能让其异常阻断页面卸载。
            console.warn('人机验证组件清理失败');
          }
        }
      };
    }, [active, attempt, language, siteKey, size, theme]);

    const failure = errorMessage(state);
    const showFeedback = active && (failure !== null || slow);

    return (
      <div
        className={['turnstile-widget', className].filter(Boolean).join(' ')}
        aria-busy={active && (state.status === 'loading' || state.status === 'verifying')}
      >
        <div ref={containerRef} className="turnstile-widget-frame" />
        {active && state.status === 'loading' ? (
          <div className="turnstile-widget-loading" role="status">正在加载人机验证…</div>
        ) : null}
        {showFeedback ? (
          <div className="turnstile-widget-feedback" role={failure ? 'alert' : 'status'}>
            <span className={failure ? 'turnstile-widget-error' : 'turnstile-widget-slow'}>
              {failure ?? '验证耗时较长，请检查网络或稍后重试'}
              {state.errorCode ? `（错误码：${state.errorCode}）` : null}
            </span>
            <button className="turnstile-widget-retry" type="button" onClick={retry}>重新验证</button>
          </div>
        ) : null}
      </div>
    );
  },
);

TurnstileWidget.displayName = 'TurnstileWidget';

export default TurnstileWidget;
