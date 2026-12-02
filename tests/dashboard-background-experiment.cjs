const fs = require('fs');
const vm = require('vm');
const assert = require('assert');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8');
function extract(name) {
  const start = html.indexOf('    function ' + name + '(');
  assert(start >= 0, name);
  const end = html.indexOf('\n    }', start);
  return html.slice(start, end + 6);
}
const calls = [], toasts = [], timers = [];
const ctx = {window:{}, showToast: s => toasts.push(s), setTimeout: fn => timers.push(fn), loadPermissions() {}, escapeHtml: s => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;')};
vm.createContext(ctx);
vm.runInContext(['backgroundExperimentHtml', 'configureBackgroundExperiment'].map(extract).join('\n'), ctx);
let page = ctx.backgroundExperimentHtml({}, true);
assert.strictEqual((page.match(/type="checkbox"/g) || []).length, 2);
assert.doesNotMatch(page, / checked/);
assert.match(page, /实验/);
assert.match(page, /耗电/);
assert.match(page, /音频/);
assert.match(page, /不能保证/);
page = ctx.backgroundExperimentHtml({overlayEnabled:true, audioEnabled:true, overlayGranted:true, overlayAttached:true, audioPlaying:true, mediaSessionActive:true, overlayError:'<img>'}, false);
assert.strictEqual((page.match(/ disabled/g) || []).length, 2);
assert.strictEqual((page.match(/ checked/g) || []).length, 2);
assert.match(page, /&lt;img&gt;/);
assert.match(page, /手机 App/);
assert.match(page, /MediaSession 播放中/);
const pausedPage = ctx.backgroundExperimentHtml({audioEnabled:true, mediaSessionActive:true, audioPausedReason:'call'}, true);
assert.match(pausedPage, /通话中已自动礼让暂停/);
let input = {checked:true};
ctx.configureBackgroundExperiment('audio', input);
assert.strictEqual(input.checked, false);
ctx.window.AllInNative = {configureBackgroundKeepAlive: (option, enabled) => {calls.push([option,enabled]); return true;}};
input = {checked:true};
ctx.configureBackgroundExperiment('audio', input);
assert.deepStrictEqual(calls, [['audio', true]]);
assert.strictEqual(timers.length, 1);
ctx.configureBackgroundExperiment('other', input);
assert.strictEqual(calls.length, 1);

// Exercise freeze upgrade modal rendering, suppression, dismiss API and back handling.
class Node {
  constructor(id) { this.id = id; this.hidden = true; this.children = []; this.style = {}; this.textContent = ''; this.disabled = false; }
  replaceChildren() { this.children = []; }
  appendChild(c) { this.children.push(c); return c; }
}
const modal = new Node('freeze-upgrade-modal');
const headline = new Node('freeze-upgrade-title');
const detail = new Node('freeze-upgrade-detail');
const reasons = new Node('freeze-upgrade-reasons');
const items = new Node('freeze-upgrade-items');
const setupWizard = new Node('setup-wizard'); setupWizard.style.display = 'none';
const fetchCalls = [], openedPerms = [];
const modalScriptStart = html.indexOf('    const freezePromptState =');
const modalScriptEnd = html.indexOf('\n</script>', modalScriptStart);
assert(modalScriptStart >= 0 && modalScriptEnd > modalScriptStart);
const mCtx = {
  API_BASE: '',
  window: { AllInNative: { configureBackgroundKeepAlive: (o, v) => { calls.push([o, v]); return true; } } },
  document: {
    hidden: false,
    createElement: tag => new Node(tag),
    getElementById: id => ({
      'freeze-upgrade-modal': modal,
      'freeze-upgrade-title': headline,
      'freeze-upgrade-detail': detail,
      'freeze-upgrade-reasons': reasons,
      'freeze-upgrade-items': items,
      'setup-wizard': setupWizard,
    }[id] || null)
  },
  showToast: s => toasts.push(s),
  openPermSettings: t => openedPerms.push(t),
  loadPermissions: () => {},
  fetch: async (url, opt) => { fetchCalls.push({ url, opt }); return { ok: true, json: async () => ({ ok: true }) }; },
  fmtAgo: s => s + '秒前',
  infoRow: (tone, title, desc, badge) => title + ':' + desc + ':' + badge,
  setTimeout: fn => timers.push(fn)
};
vm.createContext(mCtx);
vm.runInContext(html.slice(modalScriptStart, modalScriptEnd), mCtx);

const promptPayload = {
  upgradePrompt: {
    shouldPrompt: true,
    totalIncidents: 2,
    headline: '检测到后台冻结 <test>',
    detail: '后台中断两次',
    reasons: ['停滞 240 秒'],
    missingItems: [
      { id: 'battery', title: '电池白名单', desc: '说明', actionType: 'settings', target: 'battery', priority: 'required' },
      { id: 'audio', title: 'MediaSession', desc: '说明', actionType: 'toggle_audio', target: 'audio', priority: 'recommended' }
    ]
  }
};
setupWizard.style.display = 'flex';
assert.strictEqual(mCtx.maybeHandleFreezeUpgradePrompt(promptPayload), false);
assert.strictEqual(modal.hidden, true);
setupWizard.style.display = 'none';
assert.strictEqual(mCtx.maybeHandleFreezeUpgradePrompt(promptPayload), true);
assert.strictEqual(modal.hidden, false);
assert.strictEqual(headline.textContent, '检测到后台冻结 <test>');
assert.strictEqual(items.children.length, 2);
// Simulate clicking both action buttons.
items.children[0].children[1].onclick();
items.children[1].children[1].onclick();
assert.deepStrictEqual(openedPerms, ['battery']);
assert.deepStrictEqual(calls[calls.length - 1], ['audio', true]);
// Dismiss triggers POST /api/permissions/prompt-dismiss.
(async () => {
  await mCtx.dismissFreezeUpgradeModal();
  assert.strictEqual(modal.hidden, true);
  assert.strictEqual(fetchCalls.length, 1);
  assert(toasts.some(text => text.includes('已记录')));
  mCtx.fetch = async () => ({ok: false, json: async () => ({ok: false})});
  const previousSuccesses = toasts.filter(text => text.includes('已记录')).length;
  await mCtx.dismissFreezeUpgradeModal();
  assert.strictEqual(toasts.filter(text => text.includes('已记录')).length, previousSuccesses);
  assert.strictEqual(fetchCalls[0].url, '/api/permissions/prompt-dismiss');
  assert.deepStrictEqual(JSON.parse(fetchCalls[0].opt.body), { totalIncidents: 2 });
  // The server controls the cooldown. An allowed prompt may reopen with the same incident count.
  promptPayload.upgradePrompt.shouldPrompt = false;
  assert.strictEqual(mCtx.maybeHandleFreezeUpgradePrompt(promptPayload), false);
  assert.strictEqual(modal.hidden, true);
  promptPayload.upgradePrompt.shouldPrompt = true;
  assert.strictEqual(mCtx.maybeHandleFreezeUpgradePrompt(promptPayload), true);
  assert.strictEqual(modal.hidden, false);
  console.log('dashboard background experiments passed');
})().catch(e => { console.error(e); process.exitCode = 1; });
