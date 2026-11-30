import test from 'node:test';
import assert from 'node:assert/strict';

let moduleNumber = 0;

// Only the external script transport and clock are controlled. Each case loads
// the real module afresh, so recovery is exercised without a Cloudflare token.
async function createHarness(t) {
  const saved = new Map(['window', 'document', 'setTimeout', 'clearTimeout'].map((key) => [
    key, Object.getOwnPropertyDescriptor(globalThis, key),
  ]));
  const nodes = new Map();
  const appended = [];
  const timers = new Map();
  let timerId = 0;
  let now = 0;

  class Script extends EventTarget {
    id = '';
    src = '';
    dataset = {};
    parentNode = null;
    setAttribute(name, value) { this[name] = value; }
    getAttribute(name) { return this[name] ?? null; }
    remove() { this.parentNode?.removeChild(this); }
  }

  const head = {
    appendChild(script) {
      script.parentNode = head;
      nodes.set(script.id, script);
      appended.push(script);
      return script;
    },
    removeChild(script) {
      if (nodes.get(script.id) === script) nodes.delete(script.id);
      script.parentNode = null;
      return script;
    },
  };
  const document = {
    head,
    getElementById(id) { return nodes.get(id) ?? null; },
    createElement(tag) {
      assert.equal(tag, 'script');
      return new Script();
    },
  };
  const setTimer = (callback, milliseconds) => {
    const id = ++timerId;
    timers.set(id, { callback, due: now + milliseconds });
    return id;
  };
  const clearTimer = (id) => timers.delete(id);
  const window = { document, setTimeout: setTimer, clearTimeout: clearTimer };
  for (const [key, value] of Object.entries({ window, document, setTimeout: setTimer, clearTimeout: clearTimer })) {
    Object.defineProperty(globalThis, key, { value, writable: true, configurable: true });
  }
  t.after(() => {
    for (const [key, descriptor] of saved) {
      if (descriptor) Object.defineProperty(globalThis, key, descriptor);
      else delete globalThis[key];
    }
  });
  const loader = await import(`../src/components/turnstileLoader.ts?case=${++moduleNumber}`);
  return {
    ...loader, window, document, appended, timers,
    apiReady() {
      window.turnstile = { render() { return 'test-widget'; }, reset() {}, remove() {} };
    },
    scriptEvent(script, type) { script.dispatchEvent(new Event(type)); },
    advance(milliseconds) {
      now += milliseconds;
      for (const [id, timer] of [...timers]) {
        if (timer.due <= now) {
          timers.delete(id);
          timer.callback();
        }
      }
    },
  };
}

test('already available provider needs no additional script or timer', async (t) => {
  const h = await createHarness(t);
  h.apiReady();
  await h.loadTurnstileScript();
  assert.equal(h.appended.length, 0);
  assert.equal(h.timers.size, 0);
});

test('concurrent widgets share one official script request and both become ready', async (t) => {
  const h = await createHarness(t);
  const first = h.loadTurnstileScript();
  const second = h.loadTurnstileScript();
  assert.equal(h.appended.length, 1);
  assert.equal(h.appended[0].src, h.TURNSTILE_SCRIPT_URL);
  h.apiReady();
  h.scriptEvent(h.appended[0], 'load');
  await Promise.all([first, second]);
  assert.equal(h.timers.size, 0);
  await h.loadTurnstileScript();
  assert.equal(h.appended.length, 1);
});

test('network failure removes the failed node and a retry really requests the script again', async (t) => {
  const h = await createHarness(t);
  const first = h.loadTurnstileScript();
  const rejected = assert.rejects(first);
  h.scriptEvent(h.appended[0], 'error');
  await rejected;
  assert.equal(h.document.getElementById(h.TURNSTILE_SCRIPT_ID), null);
  assert.equal(h.timers.size, 0);
  const retry = h.loadTurnstileScript();
  assert.equal(h.appended.length, 2);
  h.apiReady();
  h.scriptEvent(h.appended[1], 'load');
  await retry;
});

test('a script that never answers has a finite deadline and can be retried', async (t) => {
  const h = await createHarness(t);
  const first = h.loadTurnstileScript();
  const rejected = assert.rejects(first);
  h.advance(h.LOAD_TIMEOUT_MS);
  await rejected;
  assert.equal(h.document.getElementById(h.TURNSTILE_SCRIPT_ID), null);
  assert.equal(h.timers.size, 0);
  const retry = h.loadTurnstileScript();
  assert.equal(h.appended.length, 2);
  h.apiReady();
  h.scriptEvent(h.appended[1], 'load');
  await retry;
});

test('late events from an abandoned request cannot settle or remove its replacement', async (t) => {
  const h = await createHarness(t);
  const first = h.loadTurnstileScript();
  const rejected = assert.rejects(first);
  h.advance(h.LOAD_TIMEOUT_MS);
  await rejected;
  const oldScript = h.appended[0];
  const retry = h.loadTurnstileScript();
  const replacement = h.appended[1];
  let settled = false;
  void retry.then(() => { settled = true; }, () => { settled = true; });
  h.scriptEvent(oldScript, 'error');
  h.scriptEvent(oldScript, 'load');
  await Promise.resolve();
  assert.equal(settled, false);
  assert.equal(h.document.getElementById(h.TURNSTILE_SCRIPT_ID), replacement);
  h.apiReady();
  h.scriptEvent(replacement, 'load');
  await retry;
});

test('a load event without a usable API fails visibly instead of resolving readiness', async (t) => {
  const h = await createHarness(t);
  const pending = h.loadTurnstileScript();
  const rejected = assert.rejects(pending);
  h.scriptEvent(h.appended[0], 'load');
  await rejected;
  assert.equal(h.timers.size, 0);
  assert.equal(h.document.getElementById(h.TURNSTILE_SCRIPT_ID), null);
  const retry = h.loadTurnstileScript();
  h.apiReady();
  h.scriptEvent(h.appended[1], 'load');
  await retry;
});

test('all consumers see a shared failure, then concurrent retries still use one new request', async (t) => {
  const h = await createHarness(t);
  const failures = [h.loadTurnstileScript(), h.loadTurnstileScript()].map((promise) => assert.rejects(promise));
  h.scriptEvent(h.appended[0], 'error');
  await Promise.all(failures);
  const retries = [h.loadTurnstileScript(), h.loadTurnstileScript()];
  assert.equal(h.appended.length, 2);
  h.apiReady();
  h.scriptEvent(h.appended[1], 'load');
  await Promise.all(retries);
});

test('a stale script left by an earlier mount cannot trap the next load on old events', async (t) => {
  const h = await createHarness(t);
  const stale = h.document.createElement('script');
  stale.id = h.TURNSTILE_SCRIPT_ID;
  stale.src = h.TURNSTILE_SCRIPT_URL;
  h.document.head.appendChild(stale);
  h.scriptEvent(stale, 'error');
  const pending = h.loadTurnstileScript();
  assert.equal(h.appended.length, 2);
  assert.notEqual(h.document.getElementById(h.TURNSTILE_SCRIPT_ID), stale);
  h.apiReady();
  h.scriptEvent(h.appended[1], 'load');
  await pending;
});

test('a truthy provider object without render is not mistaken for a usable API', async (t) => {
  const h = await createHarness(t);
  h.window.turnstile = {};
  const pending = h.loadTurnstileScript();
  assert.equal(h.appended.length, 1);
  const rejected = assert.rejects(pending);
  h.scriptEvent(h.appended[0], 'load');
  await rejected;
  assert.equal(h.document.getElementById(h.TURNSTILE_SCRIPT_ID), null);
});

test('a DOM initialization exception also clears the pending request and permits recovery', async (t) => {
  const h = await createHarness(t);
  const append = h.document.head.appendChild;
  h.document.head.appendChild = () => { throw new Error('script insertion blocked'); };
  await assert.rejects(h.loadTurnstileScript());
  assert.equal(h.timers.size, 0);
  assert.equal(h.document.getElementById(h.TURNSTILE_SCRIPT_ID), null);
  h.document.head.appendChild = append;
  const retry = h.loadTurnstileScript();
  assert.equal(h.appended.length, 1);
  h.apiReady();
  h.scriptEvent(h.appended[0], 'load');
  await retry;
});

test('server-side use rejects without touching the document', async (t) => {
  const h = await createHarness(t);
  delete globalThis.window;
  await assert.rejects(h.loadTurnstileScript());
  assert.equal(h.appended.length, 0);
});
