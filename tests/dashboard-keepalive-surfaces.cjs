'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8');

// Structural placement checks
for (const id of [
  'top-keepalive-pill',
  'home-alert-ribbon',
  'keepalive-home-entry',
  'keepalive-center-view',
  'keepalive-hero',
  'ka-enhance-rows',
  'ka-center-perms',
  'ka-center-diagnostics',
  'connect-keepalive-entry'
]) {
  assert(html.includes(`id="${id}"`), `missing element #${id}`);
}
assert(
  html.indexOf('id="keepalive-center-view"') > html.indexOf('id="gateway-advanced-view"'),
  'keepalive center subpage must live after gateway-advanced-view'
);
assert(
  html.indexOf('id="keepalive-center-view"') < html.indexOf('<section id="tab-gateway"'),
  'keepalive center subpage stays inside tab-overview'
);
assert(
  html.indexOf('id="connect-keepalive-entry"') > html.indexOf('<section id="tab-gateway"'),
  'connect prompt lives inside tab-gateway'
);

// Extract KeepAlive center & surface renderer script cleanly
const scriptMarker = '<section id="keepalive-center-view"';
assert(html.includes(scriptMarker));
const keepAliveScriptStart = html.indexOf('    let keepAliveScroll = 0, keepAliveHistory = false');
const keepAliveScriptEnd = html.indexOf('\n</script>', keepAliveScriptStart);
assert(keepAliveScriptStart >= 0 && keepAliveScriptEnd > keepAliveScriptStart);

const backStart = html.indexOf('    window.allInHandleBack = function () {');
const backEnd = html.indexOf('    function applyProviderView()', backStart);
assert(backStart >= 0 && backEnd > backStart);

class MockNode {
  constructor(id) {
    this.id = id;
    this.hidden = id === 'keepalive-center-view' || id === 'checkin-center-view' || id === 'gateway-advanced-view' || id === 'home-alert-ribbon';
    this.attrs = {};
    this.classes = new Set(id === 'tab-overview' ? ['tab-pane', 'active'] : (id === 'tab-gateway' ? ['tab-pane'] : []));
    this.style = {};
    this.innerHTML = '';
    this.textContent = '';
    this.focused = 0;
  }
  setAttribute(k, v) { this.attrs[k] = String(v); }
  getAttribute(k) { return this.attrs[k] ?? null; }
  focus() { this.focused++; }
  closest() { return { id: 'tab-overview' }; }
  querySelector() { return null; }
  classList = {
    contains: (name) => this.classes.has(name),
    add: (name) => this.classes.add(name),
    remove: (name) => this.classes.delete(name)
  };
}

const nodeIds = [
  'top-keepalive-pill', 'top-keepalive-text', 'home-alert-ribbon', 'home-alert-bar',
  'home-alert-title', 'home-alert-sub', 'keepalive-home-entry', 'keepalive-home-icon',
  'keepalive-home-badge', 'keepalive-home-summary', 'keepalive-home-chips',
  'connect-keepalive-entry', 'connect-keepalive-icon', 'connect-keepalive-desc',
  'overview-main-view', 'checkin-center-view', 'gateway-advanced-view', 'keepalive-center-view',
  'keepalive-hero', 'keepalive-heading', 'ka-hero-desc', 'ka-metric-freeze', 'ka-metric-lock',
  'ka-metric-probe', 'ka-enhance-rows', 'ka-enhance-badge', 'ka-center-perms', 'ka-center-diagnostics',
  'tab-overview', 'tab-gateway', 'tab-providers'
];
const nodes = Object.fromEntries(nodeIds.map(id => [id, new MockNode(id)]));

const calls = [], toasts = [], switched = [], permSettings = [], timers = [];
let loadCount = 0;
const ctx = {
  window: {
    scrollY: 160,
    scrollTo() {},
    AllInNative: {
      configureBackgroundKeepAlive: (opt, next) => { calls.push([opt, next]); return true; }
    }
  },
  history: { pushState() {}, back() {} },
  document: {
    getElementById: id => nodes[id] || null,
    querySelector: sel => {
      if (sel === '.tab-pane.active') {
        return Object.values(nodes).find(n => n.classes.has('tab-pane') && n.classes.has('active')) || null;
      }
      return null;
    }
  },
  providerView: 'list',
  showToast: s => toasts.push(s),
  setTimeout: fn => timers.push(fn),
  loadPermissions: () => { loadCount++; },
  openPermSettings: t => permSettings.push(t),
  escapeHtml: s => String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;'),
  permRow: (ok, title, desc, target) => `[PERM:${ok}:${title}:${desc}:${target}]`,
  measuredPermission: o => (o && o.known ? o.ok === true : 'info'),
  infoRow: (tone, title, desc, badge) => `[INFO:${tone}:${title}:${desc}:${badge}]`,
  ackRow: (title) => `[ACK:${title}]`,
  backgroundBrandHint: () => '[ROM-HINT]',
  selfFreezeDetailsHtml: (fr) => `[FREEZE:${Number((fr && fr.suspectedCount) || 0)}]`,
  keepaliveInfo: () => ({ tone: 'ok', desc: 'scheduled', badge: 'ok' }),
  serviceHealthState: () => ({ tone: 'ok', badge: 'healthy' }),
  serviceHealthInfo: () => 'running',
  switchTab: (tabId) => {
    switched.push(tabId);
    for (const id of ['tab-overview', 'tab-gateway', 'tab-providers']) {
      nodes[id].classes.delete('active');
    }
    const target = nodes['tab-' + tabId];
    if (target) target.classes.add('active');
  }
};
ctx.window.AllInNative = ctx.window.AllInNative;
ctx.AllInNative = ctx.window.AllInNative;
vm.createContext(ctx);
vm.runInContext(html.slice(keepAliveScriptStart, keepAliveScriptEnd), ctx);
vm.runInContext(html.slice(backStart, backEnd), ctx);

// 1. Healthy payload: top shield green (icon-only, no visible 保活稳 text), home alert hidden
ctx.renderKeepAliveSurfaces({
  permissions: {
    notifications: { known: true, ok: true, channelBlocked: false },
    battery: { known: true, ignored: true, ok: true },
    backgroundRestricted: { known: true, restricted: false },
    dataSaver: { known: true, restricted: false },
    accessibility: { enabled: false, running: false },
    foregroundService: { ok: true },
    backgroundKeepAlive: { audioEnabled: false, audioPlaying: false, overlayEnabled: false }
  },
  service: { health: { wakeLockMode: 'on_demand', wakeLockHeld: false, lastProbeCode: 200 } },
  freeze: { suspectedCount: 0, startRestrictedCount: 0 }
});
assert.equal(nodes['top-keepalive-pill'].getAttribute('data-tone'), 'ok');
assert.equal(nodes['top-keepalive-text'].textContent, '后台保活正常');
assert(!html.includes('>保活稳<') && !html.includes("'保活稳'"));
assert.equal(nodes['home-alert-ribbon'].hidden, true);
assert.equal(nodes['keepalive-home-badge'].textContent, '运行稳健');
assert.match(nodes['keepalive-home-chips'].innerHTML, /白名单 ✓/);

// 1b. Insufficient permissions (not whitelisted, 0 freezes) -> yellow warn
ctx.renderKeepAliveSurfaces({
  permissions: {
    notifications: { known: true, ok: true, channelBlocked: false },
    battery: { known: true, ignored: false, ok: false },
    backgroundRestricted: { known: true, restricted: false },
    dataSaver: { known: true, restricted: false },
    accessibility: { enabled: false, running: false },
    foregroundService: { ok: true },
    backgroundKeepAlive: { audioEnabled: false, audioPlaying: false, overlayEnabled: false }
  },
  service: { health: { wakeLockMode: 'on_demand', wakeLockHeld: false, lastProbeCode: 200 } },
  freeze: { suspectedCount: 0, startRestrictedCount: 0 }
});
assert.equal(nodes['top-keepalive-pill'].getAttribute('data-tone'), 'warn');

// 1c. Killed multiple times in background (>=2) -> red bad; after user improves permission -> recovers green; killed >=2 more times -> red again
ctx.renderKeepAliveSurfaces({
  permissions: {
    notifications: { known: true, ok: true, channelBlocked: false },
    battery: { known: true, ignored: true, ok: true },
    backgroundRestricted: { known: true, restricted: false },
    dataSaver: { known: true, restricted: false },
    accessibility: { enabled: false, running: false },
    foregroundService: { ok: true },
    backgroundKeepAlive: { audioEnabled: false, audioPlaying: false, overlayEnabled: false }
  },
  service: { health: { wakeLockMode: 'on_demand', wakeLockHeld: false, lastProbeCode: 200 } },
  freeze: { suspectedCount: 0, startRestrictedCount: 0 }
});
assert.equal(nodes['top-keepalive-pill'].getAttribute('data-tone'), 'ok');

ctx.renderKeepAliveSurfaces({
  permissions: {
    notifications: { known: true, ok: true, channelBlocked: false },
    battery: { known: true, ignored: true, ok: true },
    backgroundRestricted: { known: true, restricted: false },
    dataSaver: { known: true, restricted: false },
    accessibility: { enabled: false, running: false },
    foregroundService: { ok: true },
    backgroundKeepAlive: { audioEnabled: false, audioPlaying: false, overlayEnabled: false }
  },
  service: { health: { wakeLockMode: 'on_demand', wakeLockHeld: false, lastProbeCode: 200 } },
  freeze: { suspectedCount: 2, startRestrictedCount: 0 }
});
assert.equal(nodes['top-keepalive-pill'].getAttribute('data-tone'), 'bad', 'repeated kills turn shield red');

// User enables audio keepalive -> baseline advances to 2 -> shield recovers green
ctx.renderKeepAliveSurfaces({
  permissions: {
    notifications: { known: true, ok: true, channelBlocked: false },
    battery: { known: true, ignored: true, ok: true },
    backgroundRestricted: { known: true, restricted: false },
    dataSaver: { known: true, restricted: false },
    accessibility: { enabled: false, running: false },
    foregroundService: { ok: true },
    backgroundKeepAlive: { audioEnabled: true, audioPlaying: true, overlayEnabled: false }
  },
  service: { health: { wakeLockMode: 'on_demand', wakeLockHeld: false, lastProbeCode: 200 } },
  freeze: { suspectedCount: 2, startRestrictedCount: 0 }
});
assert.equal(nodes['top-keepalive-pill'].getAttribute('data-tone'), 'ok', 'changing permissions recovers green');

// Killed 2 more times after permission change (total 4 vs baseline 2) -> turns red again
ctx.renderKeepAliveSurfaces({
  permissions: {
    notifications: { known: true, ok: true, channelBlocked: false },
    battery: { known: true, ignored: true, ok: true },
    backgroundRestricted: { known: true, restricted: false },
    dataSaver: { known: true, restricted: false },
    accessibility: { enabled: false, running: false },
    foregroundService: { ok: true },
    backgroundKeepAlive: { audioEnabled: true, audioPlaying: true, overlayEnabled: false }
  },
  service: { health: { wakeLockMode: 'on_demand', wakeLockHeld: false, lastProbeCode: 200 } },
  freeze: { suspectedCount: 4, startRestrictedCount: 0 }
});
assert.equal(nodes['top-keepalive-pill'].getAttribute('data-tone'), 'bad', 'killed repeatedly again turns red');

// 2. Restricted + Frozen payload: alert ribbon opens, chips & subpage reflect warnings, EQ bars shown
ctx.renderKeepAliveSurfaces({
  permissions: {
    notifications: { known: true, ok: true, channelBlocked: false },
    battery: { known: true, ignored: false, ok: false },
    backgroundRestricted: { known: true, restricted: true },
    dataSaver: { known: true, restricted: false },
    accessibility: { enabled: true, running: true },
    foregroundService: { ok: true },
    backgroundKeepAlive: {
      audioEnabled: true,
      audioPlaying: true,
      mediaSessionActive: true,
      overlayEnabled: true,
      overlayGranted: false
    }
  },
  service: { health: { wakeLockMode: 'on_demand', wakeLockHeld: false, lastProbeCode: 200 } },
  freeze: { suspectedCount: 2, startRestrictedCount: 1 }
});
assert.equal(nodes['top-keepalive-pill'].getAttribute('data-tone'), 'bad');
assert.match(nodes['top-keepalive-text'].textContent, /后台运行受限|多次被杀/);
assert.equal(nodes['home-alert-ribbon'].hidden, false);
assert.equal(nodes['home-alert-ribbon'].classList.contains('open'), true);
assert.equal(nodes['ka-metric-freeze'].textContent, '3 次');
assert.match(nodes['ka-enhance-rows'].innerHTML, /ka-eq-bars/);
assert.match(nodes['ka-enhance-rows'].innerHTML, /授权悬浮窗权限/);
assert.match(nodes['ka-enhance-badge'].textContent, /已开 3 项/);

// 3. Toggle actions & Accessibility shortcut
const fakeBtn = {
  checked: 'false',
  getAttribute: () => fakeBtn.checked,
  setAttribute: (_, v) => { fakeBtn.checked = v; }
};
ctx.toggleKeepAliveCenterOption('audio', fakeBtn);
assert.deepEqual(calls, [['audio', true]]);
assert.equal(fakeBtn.checked, 'true');
ctx.toggleKeepAliveCenterOption('accessibility', fakeBtn);
assert.deepEqual(permSettings, ['accessibility']);

// 4. Cross-tab navigation from tab-gateway & back restoration
ctx.switchTab('gateway');
ctx.openKeepAliveFromAnywhere(nodes['connect-keepalive-entry']);
assert.equal(nodes['tab-overview'].classes.has('active'), true);
assert.equal(nodes['keepalive-center-view'].hidden, false);
assert.equal(nodes['overview-main-view'].hidden, true);
assert(loadCount >= 1);
assert.equal(ctx.window.allInHandleBack(), true);
// Emulate browser back finishing after keepalive history state
ctx.showKeepAliveCenter(false, true);
assert.equal(nodes['keepalive-center-view'].hidden, true);
assert.equal(nodes['tab-gateway'].classes.has('active'), true);

async function checkKeepAliveFeedback() {
  const start = html.indexOf('    const freezePromptState =');
  const end = html.indexOf('\n</script>', start);
  const modal = { hidden: false };
  const notes = [];
  let rendered = 0;
  let refreshes = 0;
  const ctx = vm.createContext({
    API_BASE: '',
    document: { getElementById: id => id === 'freeze-upgrade-modal' ? modal : null },
    showToast: text => notes.push(text),
    setTimeout: fn => fn(),
    loadPermissions: () => { refreshes++; },
    fetch: async () => ({ ok: false, status: 500 }),
    window: {},
    setKaBtnState() {}, flashKaDiagnostics() {},
    setKaActionFeedback: (tone, title) => notes.push(tone + ' ' + title)
  });
  const action = html.slice(html.indexOf('    function keepAliveObservation('), html.indexOf('    function fmtAgo('));
  vm.runInContext('let kaActionInFlight = false;\n' + action + html.slice(start, end), ctx);
  ctx.renderFreezeUpgradeModal = () => { modal.hidden = false; rendered++; return true; };
  const prompt = shouldPrompt => ({ upgradePrompt: { totalIncidents: 2, shouldPrompt } });
  ctx.maybeHandleFreezeUpgradePrompt(prompt(true));
  await ctx.dismissFreezeUpgradeModal();
  assert.equal(modal.hidden, false);
  assert.match(notes.at(-1), /未能保存/);
  ctx.fetch = async () => ({ ok: true, status: 200, json: async () => ({ ok: true }) });
  await ctx.dismissFreezeUpgradeModal();
  assert.equal(modal.hidden, true);
  assert.equal(ctx.maybeHandleFreezeUpgradePrompt(prompt(false)), false);
  assert.equal(ctx.maybeHandleFreezeUpgradePrompt(prompt(true)), true);
  assert.equal(rendered, 2);

  ctx.fetch = async () => ({ ok: false, status: 409 });
  await ctx.repairGatewayKeepAlive();
  assert.match(notes.at(-1), /网关当前已关闭/);
  ctx.fetch = async () => ({ ok: false, status: 500 });
  await ctx.repairGatewayKeepAlive();
  assert.match(notes.at(-1), /error.*未获得有效回执/);
  ctx.fetch = async () => { throw new Error('offline'); };
  await ctx.repairGatewayKeepAlive();
  assert.match(notes.at(-1), /error.*未获得有效回执/);
  assert.equal(refreshes, 0);

  let posts = 0;
  ctx.fetch = async () => { posts++; return { ok: true, status: 200, json: async () => ({ ok: true, triggeredAt: 20 }) }; };
  ctx.window.__lastKeepAliveSnap = { permissions: {keepalive: {lastCheckAt: 10, lastCode: 200, lastAlive: true}} };
  const ping = ctx.keepalivePing();
  await ctx.repairGatewayKeepAlive();
  await ping;
  assert.equal(posts, 1, 'a competing action posted while the first was awaiting verification');
  assert.equal(refreshes, 5);
  assert.match(notes.at(-1), /warn.*尚未取得新结果/);

  ctx.loadPermissions = async () => ({ permissions: {keepalive: {lastCheckAt: 21, lastCode: 503, lastAlive: false}} });
  await ctx.keepalivePing();
  assert.match(notes.at(-1), /warn.*本次探测未通过/);
  ctx.loadPermissions = async () => ({ service: {health: {lastProbeAt: 22, lastProbeCode: 200, listenerAlive: true}} });
  await ctx.repairGatewayKeepAlive();
  assert.match(notes.at(-1), /ok.*监听核验正常/);
}

checkKeepAliveFeedback().then(() => {
  console.log('dashboard keepalive surfaces, freeze dismissal and repair feedback PASS');
}).catch(error => { console.error(error); process.exitCode = 1; });
