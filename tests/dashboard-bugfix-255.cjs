'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const browser = require('./browser-fixture.cjs');

process.env.ALLIN_TEST_TMP ||= path.resolve('build');
const html = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/dashboard.html'), 'utf8');

// ---- Part 1: Static + Headless Chromium verification for Bugs 1, 2, 3 ----
const css = [...html.slice(0, html.indexOf('<body')).matchAll(/<style[^>]*>[\s\S]*?<\/style>/g)]
  .map(m => m[0]).join('');

const routingTab = html.slice(html.indexOf('<section id="tab-routing"'), html.indexOf('<section id="tab-insight"'));
const keepAliveSection = html.slice(
  html.indexOf('<section id="keepalive-center-view"'),
  html.indexOf('</section>', html.indexOf('<section id="keepalive-center-view"')) + '</section>'.length
);
const accountModalMarkup = html.slice(
  html.indexOf('<div id="account-manage-modal"'),
  html.indexOf('<!-- 重复登录冲突弹窗')
);

const routingStateSlice = html.slice(
  html.indexOf('    /** 路由组开关状态'),
  html.indexOf('    let providerConfigRequest = 0')
);
const routeUiAndGroupsSlice = html.slice(
  html.indexOf('    // ===== 路由页交互辅助'),
  html.indexOf('    async function saveProviders()')
);
const glassMenuSlice = html.slice(
  html.indexOf('    const glassMenu = (() => {'),
  html.indexOf('    let accountSheetMotion')
);

const page = `<!doctype html>
<html class="glass-ui" data-theme="light" data-motion="reduced">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
${css}
</head>
<body class="liquid-glass">
  <section id="tab-overview" class="tab-pane active">
    <div id="overview-main-view"></div>
    <div id="checkin-center-view" hidden></div>
    <div id="gateway-advanced-view" hidden></div>
    <div id="workbuddy-tasks-view" hidden></div>
    ${keepAliveSection}
  </section>
  ${routingTab}
  ${accountModalMarkup}
  <pre id="result">WAIT</pre>
<script>
const API_BASE = '';
const toasts = [];
function showToast(msg) { toasts.push(String(msg)); }
function errText(e) { return (e && e.message) || String(e || ''); }
function copyText() {}
function visibleProviders(list) { return Array.isArray(list) ? list : []; }
function providerHasCredential(p) { return !!(p && p.enabled); }
function pingModelsOf(p) { return (p && p.models) || []; }
function loadConfig() { return Promise.resolve(); }
function loadPermissions() {}
function switchTab(id) {
  document.querySelectorAll('.tab-pane').forEach(p => p.classList.remove('active'));
  const t = document.getElementById('tab-' + id);
  if (t) t.classList.add('active');
}
let appConfig = {
  providers: [{ id: 'openai', name: 'OpenAI', enabled: true, selectedModels: ['gpt-4o'], models: ['gpt-4o', 'gpt-4o-mini'] }],
  groups: [{ id: 'g1', name: '我的路由组 1', strategy: 'order', targets: ['openai/gpt-4o', 'openai/gpt-4o-mini'], pick: '' }]
};
let routingEnabledState = false;
let groupPostCount = 0;
let onRoutingWrite;
window.fetch = function(url, init) {
  const p = String(url);
  if (p === '/api/routing') {
    if (init && init.method === 'POST') {
      const b = JSON.parse(init.body);
      if ('enabled' in b) {
        if (onRoutingWrite) return onRoutingWrite(b);
        routingEnabledState = !!b.enabled;
      }
    }
    return Promise.resolve({ ok: true, json: async () => ({ ok: true, enabled: routingEnabledState, bareModelFallback: false }) });
  }
  if (p === '/api/groups') {
    if (init && init.method === 'POST') groupPostCount++;
    return Promise.resolve({ ok: true, json: async () => ({ ok: true, groups: appConfig.groups }) });
  }
  return Promise.resolve({ ok: true, json: async () => ({ ok: true }) });
};
${routingStateSlice}
${routeUiAndGroupsSlice}
${glassMenuSlice}
const kaScript = ${JSON.stringify(
  html.slice(
    html.indexOf('    let keepAliveScroll = 0'),
    html.indexOf('    function toggleKeepAliveCenterOption')
  )
)};
eval(kaScript);

(async () => {
  // === Bug 1: Routing groups must be locked when groups-enabled is OFF ===
  document.getElementById('tab-routing').classList.add('active');
  bindGroupEvents();
  await loadRoutingState();
  renderGroups(true);
  const addBtn = document.getElementById('route-add-group-btn');
  const box = document.getElementById('groups-container');
  const tpl = document.querySelector('#tab-routing .route-tpl-grid');
  const lockedState = {
    addBtnDisabled: addBtn.disabled,
    boxClass: box.classList.contains('is-routing-disabled'),
    boxInert: !!box.inert,
    boxPointerEvents: getComputedStyle(box).pointerEvents,
    tplClass: tpl.classList.contains('is-routing-disabled'),
    tplPointerEvents: getComputedStyle(tpl).pointerEvents
  };
  const countBefore = groupDraft.length;
  addNewGroup();
  addGroupFromTemplate('rotate', '测试组', 'rot');
  const stratBtn = box.querySelector('[data-action="strat-btn"][data-strat="rotate"]');
  if (stratBtn) stratBtn.click();
  const afterLockedOps = {
    draftLen: groupDraft.length,
    strategy: groupDraft[0].strategy,
    groupPostCount
  };
  // Enable routing groups and verify unlock
  await setGroupsEnabled(true);
  const unlockedState = {
    addBtnDisabled: addBtn.disabled,
    boxClass: box.classList.contains('is-routing-disabled'),
    boxInert: !!box.inert,
    boxPointerEvents: getComputedStyle(box).pointerEvents
  };

  let settleDisable;
  onRoutingWrite = b => new Promise(resolve => {
    settleDisable = () => {
      routingEnabledState = !!b.enabled;
      resolve({ ok: true, json: async () => ({ ok: true, enabled: routingEnabledState }) });
    };
  });
  const turningOff = setGroupsEnabled(false);
  const lockedDuringDisable = addBtn.disabled && box.classList.contains('is-routing-disabled');
  const beforePendingOps = groupDraft.length;
  addNewGroup();
  const blockedDuringDisable = groupDraft.length === beforePendingOps;
  settleDisable();
  await turningOff;
  onRoutingWrite = null;

  // === Bug 2: Keep-alive center under reduced motion (Android 16 / data-motion="reduced") ===
  document.getElementById('tab-overview').classList.remove('active');
  document.getElementById('tab-routing').classList.add('active');
  openKeepAliveFromAnywhere();
  const kaView = document.getElementById('keepalive-center-view');
  const staggerEls = Array.from(kaView.querySelectorAll('.ka-stagger'));
  const staggerOpacities = staggerEls.map(el => getComputedStyle(el).opacity);
  const heroRect = document.getElementById('keepalive-hero').getBoundingClientRect();

  // === Bug 3: Account modal glassMenu overlay must stay transparent (no white backdrop mask) ===
  const modal = document.getElementById('account-manage-modal');
  modal.style.display = 'flex';
  const trigger = document.createElement('button');
  trigger.type = 'button';
  trigger.textContent = '更多操作';
  const panel = document.createElement('div');
  panel.className = 'account-action-popover';
  panel.hidden = true;
  const b1 = document.createElement('button'); b1.className = 'btn'; b1.textContent = '备注';
  const b2 = document.createElement('button'); b2.className = 'btn account-remove-button'; b2.textContent = '移除';
  panel.appendChild(b1); panel.appendChild(b2);
  document.getElementById('acc-modal-list').appendChild(trigger);
  document.getElementById('acc-modal-list').appendChild(panel);
  glassMenu.open(trigger, panel, true);
  const overlay = modal.querySelector('.glass-menu-overlay');
  const frame = overlay.querySelector('.glass-menu-frame');
  const overlayStyle = getComputedStyle(overlay);
  const frameStyle = getComputedStyle(frame);

  document.getElementById('result').textContent = JSON.stringify({
    bug1: { lockedState, countBefore, afterLockedOps, unlockedState, lockedDuringDisable, blockedDuringDisable },
    bug2: {
      kaHidden: kaView.hidden,
      overviewActive: document.getElementById('tab-overview').classList.contains('active'),
      staggerCount: staggerEls.length,
      staggerOpacities,
      heroW: Math.round(heroRect.width),
      heroH: Math.round(heroRect.height)
    },
    bug3: {
      overlayBg: overlayStyle.backgroundColor,
      overlayBorder: overlayStyle.borderTopWidth,
      overlayShadow: overlayStyle.boxShadow,
      frameBg: frameStyle.backgroundColor
    }
  });
})().catch(e => {
  document.getElementById('result').textContent = 'ERROR:' + (e && e.stack || e);
});
</script>
</body>
</html>`;

const dumped = browser.dom(page, 4000, { windowSize: [412, 915] });
const match = dumped.match(/<pre id="result">([\s\S]*?)<\/pre>/);
assert(match, 'missing #result output in headless Chromium dump');
const rawResult = match[1].replace(/&quot;/g, '"').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');
assert(!rawResult.startsWith('ERROR:'), rawResult);
const out = JSON.parse(rawResult);

// Assert Bug 1
assert.equal(out.bug1.lockedState.addBtnDisabled, true, 'add button must be disabled when routing groups are off');
assert.equal(out.bug1.lockedState.boxClass, true);
assert.equal(out.bug1.lockedState.boxInert, true);
assert.equal(out.bug1.lockedState.boxPointerEvents, 'none');
assert.equal(out.bug1.lockedState.tplClass, true);
assert.equal(out.bug1.lockedState.tplPointerEvents, 'none');
assert.equal(out.bug1.afterLockedOps.draftLen, out.bug1.countBefore, 'must not create groups while locked');
assert.equal(out.bug1.afterLockedOps.strategy, 'order', 'must not mutate strategy while locked');
assert.equal(out.bug1.afterLockedOps.groupPostCount, 0, 'must not POST /api/groups while locked');
assert.equal(out.bug1.unlockedState.addBtnDisabled, false);
assert.equal(out.bug1.unlockedState.boxClass, false);
assert.equal(out.bug1.unlockedState.boxInert, false);
assert.notEqual(out.bug1.unlockedState.boxPointerEvents, 'none');
assert.equal(out.bug1.lockedDuringDisable, true, 'pending close must immediately lock routing controls');
assert.equal(out.bug1.blockedDuringDisable, true, 'pending close must guard direct mutation entry points');

// Assert Bug 2
assert.equal(out.bug2.kaHidden, false);
assert.equal(out.bug2.overviewActive, true);
assert(out.bug2.staggerCount >= 4);
assert(out.bug2.staggerOpacities.every(op => op === '1'), 'all keepalive cards must be opaque under reduced motion, got ' + JSON.stringify(out.bug2.staggerOpacities));
assert(out.bug2.heroW > 200 && out.bug2.heroH > 80, 'keepalive hero must render with non-zero bounds');

// Assert Bug 3
assert.equal(out.bug3.overlayBg, 'rgba(0, 0, 0, 0)', 'glass-menu-overlay must be transparent, not white mask');
assert.equal(out.bug3.overlayBorder, '0px');
assert.equal(out.bug3.overlayShadow, 'none');
assert.equal(out.bug3.frameBg, 'rgb(255, 255, 255)', 'glass-menu-frame must keep clean white card background');

// ---- Part 2: Verify Bug 4 (Cold start IOException retry for GET only + refresh on gateway ready & entering advanced settings) ----
const vm = require('node:vm');
const patchFetchSrc = html.slice(
  html.indexOf('    function bridgeCall(') >= 0 ? html.indexOf('    function bridgeCall(') : html.indexOf('    const _bridgePending'),
  html.indexOf('    function refreshGatewayPanel()') + 800
);
assert(html.includes("if (obj.status === 0 && obj.error === 'IOException') return true;"), 'GET bridge retry must cover cold-start IOException');
assert(html.includes("if (typeof loadResilience === 'function' && (typeof resilienceDirty === 'undefined' || !resilienceDirty)) loadResilience();"), 'refreshGatewayPanel must reload resilience when clean');
const advSlice = html.slice(html.indexOf('    function showGatewayAdvanced('), html.indexOf('    const tabMotion ='));
assert(advSlice.includes("if (typeof loadResilience === 'function') loadResilience();"), 'showGatewayAdvanced(true) must reload resilience');
assert(advSlice.includes("if (typeof loadOutbound === 'function') loadOutbound();"), 'showGatewayAdvanced(true) must reload outbound');
assert(advSlice.includes("if (typeof loadAffinity === 'function') loadAffinity();"), 'showGatewayAdvanced(true) must reload affinity');

// Behavioral test of showGatewayAdvanced(true) + refreshGatewayPanel() reloading persisted settings after initial IOException
const resSlice = html.slice(html.indexOf('    let resilienceToken='), html.indexOf('    // 页面启动初始化'));
const refreshSlice = html.slice(html.indexOf('    function refreshGatewayPanel()'), html.indexOf('    function readNativeGatewayDiagnostic()'));
const nodes = {
  'resilience-patience': { value: '0' },
  'resilience-heartbeat': { checked: false },
  'resilience-status': { textContent: '' },
  'resilience-save': { disabled: false },
  'overview-main-view': { hidden: false },
  'gateway-advanced-view': { hidden: true },
  'gateway-advanced-heading': { focus() {} }
};
let attempt = 0;
const ctx = vm.createContext({
  API_BASE: '',
  window: { scrollY: 0, scrollTo() {} },
  document: { getElementById: id => nodes[id] || null },
  loadStats() {}, loadConfig() {}, loadAuthKey() {},
  fetch: async (url) => {
    attempt++;
    if (url === '/api/resilience' && attempt === 1) throw new TypeError('IOException');
    return { ok: true, status: 200, json: async () => ({ ok: true, settings: { patienceMillis: 12000, heartbeat: true }, stateToken: 'tok-live' }) };
  }
});
vm.runInContext(resSlice + '\n' + refreshSlice + '\n' + advSlice, ctx);
(async () => {
  // Cold start initial read hits IOException -> shows error, form still default
  await vm.runInContext('loadResilience()', ctx);
  assert(nodes['resilience-status'].textContent.includes('IOException'));
  assert.equal(nodes['resilience-patience'].value, '0');
  // Entering advanced settings reloads persisted values automatically
  vm.runInContext('showGatewayAdvanced(true, true)', ctx);
  await new Promise(r => setTimeout(r, 20));
  assert.equal(nodes['resilience-patience'].value, 12000);
  assert.equal(nodes['resilience-heartbeat'].checked, true);
  assert.equal(nodes['resilience-status'].textContent, '已读取当前设置');
  console.log('dashboard-bugfix-255 passed (all 4 bugs verified)');
})().catch(e => { console.error(e); process.exitCode = 1; });
