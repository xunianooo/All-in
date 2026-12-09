const fs = require('fs');
const vm = require('vm');
const assert = require('assert');

const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8');
const start = html.indexOf('    const __bridgePending = {};');
const end = html.indexOf('    // 从电脑浏览器直接打开时没有口令');
assert(start > 0 && end > start, 'bridge patchFetch section markers found');

let calls = [];
let cancelled = [];
let responder = null;
const scheduledDelays = [];

const context = {
  console,
  URL,
  Headers,
  Response,
  AbortController,
  API_BASE: 'http://127.0.0.1:3425',
  AUTH_KEY: '',
  MANAGEMENT_KEY: '',
  location: { origin: 'http://127.0.0.1:3425', protocol: 'http:' },
  setTimeout(fn, ms) {
    if (ms < 5000) scheduledDelays.push(ms);
    return global.setTimeout(fn, Math.min(ms, 15));
  },
  clearTimeout(id) { return global.clearTimeout(id); },
  window: {
    fetch: null,
    AllInNative: {
      requestAsync(id, method, reqPath, body) {
        calls.push({ id, method, reqPath, body });
        const payload = responder(calls.length, method, reqPath, body);
        if (payload !== null) {
          global.setTimeout(() => context.window.__allInBridgeDone(id, payload), 1);
        }
      },
      cancelRequest(id) { cancelled.push(id); }
    }
  }
};
context.window.window = context.window;
vm.createContext(context);
vm.runInContext(html.slice(start, end), context);

(async () => {
  // 1. Idempotent GET retries up to 2 times on 503 bridge busy and succeeds on 3rd attempt
  calls = [];
  scheduledDelays.length = 0;
  responder = (n) => n < 3
    ? JSON.stringify({ status: 503, body: '', error: 'bridge busy' })
    : JSON.stringify({ status: 200, body: JSON.stringify({ ok: true, attempt: n }) });
  const okRes = await context.window.fetch('http://127.0.0.1:3425/api/usage/summary?days=7');
  assert.equal(okRes.status, 200);
  const okJson = await okRes.json();
  assert.equal(okJson.ok, true);
  assert.equal(okJson.attempt, 3);
  assert.equal(calls.length, 3);
  assert.deepEqual(scheduledDelays, [250, 500]);

  // Cold startup uses a bridge transport IOException with status 0.
  calls = [];
  scheduledDelays.length = 0;
  responder = n => n < 4
    ? JSON.stringify({status: 0, error: 'IOException'})
    : JSON.stringify({status: 200, body: '{"ok":true}'});
  const coldResponse = await context.window.fetch('http://127.0.0.1:3425/api/resilience');
  assert.equal((await coldResponse.json()).ok, true);
  assert.equal(calls.length, 4);
  assert.deepEqual(scheduledDelays, [250, 500, 900]);

  // 2. Non-idempotent POST must NEVER auto-retry on bridge busy
  calls = [];
  scheduledDelays.length = 0;
  responder = () => JSON.stringify({ status: 503, body: '', error: 'bridge busy' });
  let postErr = null;
  try {
    await context.window.fetch('http://127.0.0.1:3425/api/guard', { method: 'POST', body: '{}' });
  } catch (e) {
    postErr = e;
  }
  assert(postErr && /bridge busy/.test(postErr.message), 'POST should reject with bridge busy');
  assert.equal(calls.length, 1, 'POST must never retry on bridge busy');
  assert.equal(scheduledDelays.length, 0);

  calls = [];
  scheduledDelays.length = 0;
  responder = () => JSON.stringify({ status: 0, error: 'IOException' });
  await assert.rejects(context.window.fetch('http://127.0.0.1:3425/api/resilience', { method: 'POST', body: '{}' }), /IOException/);
  assert.equal(calls.length, 1, 'cold-start POST must never retry');
  assert.equal(scheduledDelays.length, 0);

  // 3. Aborting GET during backoff stops retries cleanly
  calls = [];
  scheduledDelays.length = 0;
  const ac = new AbortController();
  responder = () => {
    global.setTimeout(() => ac.abort(), 5);
    return JSON.stringify({ status: 503, body: '', error: 'bridge busy' });
  };
  let abortErr = null;
  try {
    await context.window.fetch('http://127.0.0.1:3425/api/usage/heatmap', { signal: ac.signal });
  } catch (e) {
    abortErr = e;
  }
  assert(abortErr && abortErr.name === 'AbortError', 'aborted retry must reject with AbortError');
  assert.equal(calls.length, 1, 'aborted GET must not fire second attempt');

  console.log('dashboard-bridge-retry PASS');
})().catch(err => {
  console.error(err);
  process.exitCode = 1;
});
