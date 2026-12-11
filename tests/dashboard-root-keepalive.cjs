'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const browser = require('./browser-fixture.cjs');

process.env.ALLIN_TEST_TMP ||= path.resolve('build');
const html = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/dashboard.html'), 'utf8');
const css = [...html.matchAll(/<style[^>]*>[\s\S]*?<\/style>/g)].map(m => m[0]).join('');

function sliceFn(name, isAsync) {
  const prefix = isAsync ? '    async function ' + name + '(' : '    function ' + name + '(';
  const start = html.indexOf(prefix);
  assert.ok(start >= 0, 'missing ' + name);
  const end = html.indexOf('\n    }', start);
  assert.ok(end > start, 'missing end of ' + name);
  return html.slice(start, end + 6);
}

const rkScript = [
  sliceFn('esc', false),
  sliceFn('fmtAgo', false),
  sliceFn('fmtClock', false),
  sliceFn('escapeHtml', false),
  '    let rootKeepAliveBusy = false;',
  sliceFn('rootKeepAliveHtml', false),
  sliceFn('runRootKeepAliveAction', true)
].join('\n');

const fixture = `<!doctype html><html class="glass-ui"><head>${css}</head><body class="liquid-glass" style="width:360px;margin:0;padding:12px;box-sizing:border-box">
<div id="mount"></div>
<pre id="result">WAIT</pre>
<script>
const API_BASE = '';
const toasts = [];
const fetchCalls = [];
let reloadCount = 0;
function showToast(m) { toasts.push(String(m)); }
function loadPermissions() { reloadCount++; }
window.fetch = async (url, opt) => {
  fetchCalls.push({ url, opt });
  const body = JSON.parse(opt.body || '{}');
  if (body.action === 'probe') return { ok: true, status: 200, json: async () => ({ ok: true, rootGranted: true }) };
  return { ok: false, status: 400, json: async () => ({ ok: false, error: 'denied' }) };
};
${rkScript}
(async () => {
  const mount = document.getElementById('mount');
  const check = (cond, msg) => { if (!cond) throw new Error(msg); };

  // 1) 初始未检测态 + 禁止夸张措辞 + 360px 零横向溢出
  mount.innerHTML = rootKeepAliveHtml({}, {});
  check(mount.textContent.includes('可选 · 未检测'), 'initial unprobed badge');
  check(!mount.textContent.includes('保证永不'), 'honest wording');
  const card = mount.querySelector('.rk-card');
  check(card && !card.id, 'root keepalive card avoids duplicate static id');
  for (const theme of ['light', 'dark']) {
    document.documentElement.dataset.theme = theme;
    check(card.scrollWidth <= card.clientWidth + 1, 'no horizontal overflow in ' + theme);
  }

  // 1b) 已开启但无心跳态：按钮必须为「重启守护」并绑定 watchdog_start（与文案一致）
  mount.innerHTML = rootKeepAliveHtml({ probed: true, rootGranted: true, watchdogEnabled: true, watchdog: { available: true, alive: false } }, {});
  const restartBtn = mount.querySelector('[data-rk-action="watchdog_start"]');
  check(restartBtn && restartBtn.textContent.includes('重启守护'), 'stale enabled watchdog offers restart action matching copy');
  check(mount.querySelector('[data-rk-action="watchdog_stop"]'), 'stale watchdog can be stopped directly');
  mount.innerHTML = rootKeepAliveHtml({ watchdogCleanupPending: true, watchdog: { alive: false } }, {});
  check(mount.querySelector('[data-rk-action="watchdog_stop"]'), 'unconfirmed cleanup offers a stop retry');

  // 2) 未获 Root 态：展示 KernelSU/APatch 提示并转义 XSS
  mount.innerHTML = rootKeepAliveHtml({ probed: true, rootGranted: false, lastError: '拒绝<img src=x>' }, {});
  check(mount.textContent.includes('未获 Root') && mount.textContent.includes('拒绝<img src=x>') && !mount.querySelector('img'), 'error escaped safely');
  check(mount.textContent.includes('KernelSU'), 'KernelSU/APatch hint present');

  // 3) 三档全开运行态：显示心跳、解冻次数、拉活次数与停止/卸载按钮
  mount.innerHTML = rootKeepAliveHtml({
    probed: true,
    rootGranted: true,
    rootManager: 'magisk',
    whitelistAppliedAt: 1700000000000,
    watchdogEnabled: true,
    bootModuleInstalled: true,
    watchdog: { available: true, alive: true, beatAgeSeconds: 18, unfreezeCount: 4, reviveCount: 2 }
  }, {});
  check(mount.textContent.includes('守护运行中 · Magisk'), 'live watchdog badge with manager');
  check(mount.textContent.includes('已解冻 4 次') && mount.textContent.includes('已拉活 2 次'), 'shows unfreeze and revive counters');
  check(mount.textContent.includes('停止守护') && mount.textContent.includes('卸载模块') && mount.textContent.includes('全部停止并卸载'), 'active state shows stop/remove controls');

  // 4) 白名单动作触发 POST /api/keepalive/root，非法动作直接忽略
  await runRootKeepAliveAction('rm -rf /', null);
  check(fetchCalls.length === 0, 'invalid action blocked client-side');
  await runRootKeepAliveAction('probe', mount.querySelector('[data-rk-action="probe"]'));
  check(fetchCalls.length === 1 && fetchCalls[0].url === '/api/keepalive/root' && fetchCalls[0].opt.method === 'POST', 'valid probe posts to /api/keepalive/root');
  check(reloadCount === 1 && toasts.some(t => t.includes('Root 检测已完成')), 'reloads permissions and toasts success');

  document.getElementById('result').textContent = 'PASS';
})().catch(e => { document.getElementById('result').textContent = 'FAIL ' + e.message; });
</script></body></html>`;

const result = browser.dom(fixture, 1700).match(/<pre id="result">([^<]*)<\/pre>/)?.[1];
assert.equal(result, 'PASS');
console.log('Root three-tier keep-alive card, XSS safety, 360px layout and action whitelist passed');
