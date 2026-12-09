'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const browser = require('./browser-fixture.cjs');

process.env.ALLIN_TEST_TMP ||= path.resolve('build');
const html = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/dashboard.html'), 'utf8');

const css = [...html.slice(0, html.indexOf('<body')).matchAll(/<style[^>]*>[\s\S]*?<\/style>/g)]
  .map(m => m[0]).join('');
const routingTab = html
  .slice(html.indexOf('<section id="tab-routing"'), html.indexOf('<section id="tab-insight"'))
  .replace('class="tab-pane"', 'class="tab-pane active"');
const renameModalMarkup = html.slice(
  html.indexOf('<div id="route-rename-backdrop"'),
  html.indexOf('<div id="route-picker-backdrop"')
);
const routingStateSlice = html.slice(
  html.indexOf('    /** 路由组开关状态'),
  html.indexOf('    let providerConfigRequest = 0')
);
const routeUiAndGroupsSlice = html.slice(
  html.indexOf('    // ===== 路由页交互辅助'),
  html.indexOf('    async function saveProviders()')
);

const page = `<!doctype html>
<html class="glass-ui" data-theme="light">
<head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">${css}</head>
<body class="liquid-glass">
  ${routingTab}
  ${renameModalMarkup}
  <pre id="result">WAIT</pre>
<script>
const API_BASE = '';
const toasts = [];
const posted = [];
const modelSurfaceSyncCalls = { access: 0, ping: 0, exposed: 0, eta: 0 };
function gatewayAccessPolicyChanged() { modelSurfaceSyncCalls.access++; }
function renderPingProviders(force) { if (force) modelSurfaceSyncCalls.ping++; }
function loadExposed() { modelSurfaceSyncCalls.exposed++; }
function loadEtaCard() { modelSurfaceSyncCalls.eta++; }
function showToast(msg) { toasts.push(String(msg)); }
function errText(e) { return (e && e.message) || String(e || ''); }
function copyText() {}
function visibleProviders(list) { return Array.isArray(list) ? list : []; }
function providerHasCredential(p) { return !!(p && p.enabled); }
function pingModelsOf(p) { return (p && p.models) || []; }
function loadConfig() { return Promise.resolve(); }
let appConfig = {
  providers: [{ id: 'openai', name: 'OpenAI', enabled: true, selectedModels: ['gpt-4o'], models: ['gpt-4o'] }],
  groups: [
    { id: 'my-group-1', name: '我的路由组 1', strategy: 'order', targets: ['openai/gpt-4o'], pick: '' },
    { id: '主力编程', name: '主力编程', strategy: 'order', targets: ['openai/gpt-4o'], pick: '' }
  ]
};
let serverGroups = JSON.parse(JSON.stringify(appConfig.groups));
let dropNextGroupResponse = false;
window.fetch = function(url, init) {
  const p = String(url);
  if (p === '/api/routing') {
    return Promise.resolve({ ok: true, json: async () => ({ ok: true, enabled: true, bareModelFallback: false }) });
  }
  if (p === '/api/groups' && init && init.method === 'POST') {
    const body = JSON.parse(init.body);
    posted.push(body);
    if (body.groups.some(g => !Array.isArray(g.targets) || g.targets.length === 0)) {
      return Promise.resolve({ ok: false, status: 400, json: async () => ({ error: { message: '路由组至少要有一个目标' } }) });
    }
    serverGroups = body.groups.map(g => ({ id: g.id, name: g.name, strategy: g.strategy, targets: g.targets.slice(), pick: g.pick || '' }));
    if (dropNextGroupResponse) {
      dropNextGroupResponse = false;
      return Promise.reject(new TypeError('IOException'));
    }
    return Promise.resolve({ ok: true, json: async () => ({ ok: true, groups: serverGroups }) });
  }
  return Promise.resolve({ ok: true, json: async () => ({ ok: true, groups: serverGroups }) });
};
${routingStateSlice}
${routeUiAndGroupsSlice}
(async () => {
  bindGroupEvents();
  await loadRoutingState();
  renderGroups(true);

  // 1. Rename saved group to custom Chinese name -> syncs id + sends previousId + updates blue chip
  const inp0 = document.querySelector('#groups-container .route-card[data-group-card="my-group-1"] [data-action="rename"]');
  inp0.value = '日常对话 高速';
  inp0.dispatchEvent(new Event('change', { bubbles: true }));
  await new Promise(r => setTimeout(r, 30));
  const afterChinese = {
    posted0: posted[0] && posted[0].groups[0],
    chipText: document.querySelector('#groups-container .route-card[data-g="0"] .group-id-chip').textContent.trim(),
    cardAttr: document.querySelector('#groups-container .route-card[data-g="0"]').getAttribute('data-group-card')
  };

  // 2. Rename to a colliding name ("主力编程") -> auto disambiguates to "主力编程-2"
  const inp0b = document.querySelector('#groups-container .route-card[data-g="0"] [data-action="rename"]');
  inp0b.value = '主力编程';
  inp0b.dispatchEvent(new Event('change', { bubbles: true }));
  await new Promise(r => setTimeout(r, 30));
  const afterCollision = {
    posted1: posted[1] && posted[1].groups[0],
    chipText: document.querySelector('#groups-container .route-card[data-g="0"] .group-id-chip').textContent.trim()
  };

  // 3. Click explicit "改名" chip -> opens styled All In rename modal -> live preview -> submit saves & closes
  const editBtn = document.querySelector('#groups-container .route-card[data-g="0"] [data-action="edit-name"]');
  editBtn.click();
  await new Promise(r => setTimeout(r, 30));
  const modalBackdrop = document.getElementById('route-rename-backdrop');
  const modalInput = document.getElementById('route-rename-input');
  const modalOpened = !modalBackdrop.hidden;
  modalInput.value = '轻量・问答×AI';
  syncRouteRenamePreview();
  const previewDisplay = document.getElementById('route-rename-preview-display').textContent.trim();
  const previewId = document.getElementById('route-rename-preview-id').textContent.trim();
  dropNextGroupResponse = true;
  const accessSyncsBeforeRename = modelSurfaceSyncCalls.access;
  await submitRouteRenameModal();
  await new Promise(r => setTimeout(r, 30));
  const afterPrompt = {
    modalOpened,
    accessSyncDelta: modelSurfaceSyncCalls.access - accessSyncsBeforeRename,
    previewDisplay,
    previewId,
    posted2: posted[2] && posted[2].groups[0],
    chipText: document.querySelector('#groups-container .route-card[data-g="0"] .group-id-chip').textContent.trim(),
    inputVal: document.querySelector('#groups-container .route-card[data-g="0"] [data-action="rename"]').value
  };

  // 4. Unsaved empty draft group rename updates id locally without requiring targets
  addNewGroup();
  const emptyCard = document.querySelector('#groups-container .route-card[data-g="2"]');
  const emptyInp = emptyCard.querySelector('[data-action="rename"]');
  emptyInp.value = 'coding_fast';
  emptyInp.dispatchEvent(new Event('change', { bubbles: true }));
  await new Promise(r => setTimeout(r, 15));
  const afterEmpty = {
    draftId: groupDraft[2].id,
    draftName: groupDraft[2].name,
    chipText: document.querySelector('#groups-container .route-card[data-g="2"] .group-id-chip').textContent.trim()
  };

  // 5. Delete saved group while an empty draft group ("coding_fast") coexists:
  //    MUST filter out empty draft from POST /api/groups so server doesn't 400, and deleted card must vanish!
  window.confirm = () => true;
  const delSavedBtn = document.querySelector('#groups-container .route-card[data-group-card="轻量问答AI"] [data-action="delgroup"]');
  delSavedBtn.click();
  await new Promise(r => setTimeout(r, 30));
  const afterDeleteWithEmptySibling = {
    cardIds: Array.from(document.querySelectorAll('#groups-container .route-card')).map(c => c.getAttribute('data-group-card')),
    postedIds: posted[posted.length - 1].groups.map(g => g.id)
  };

  // 6. Delete empty draft group locally without extra POST
  const postCountBeforeEmptyDel = posted.length;
  const delEmptyBtn = document.querySelector('#groups-container .route-card[data-group-card="coding_fast"] [data-action="delgroup"]');
  delEmptyBtn.click();
  await new Promise(r => setTimeout(r, 20));
  const afterDeleteEmptyDraft = {
    cardIds: Array.from(document.querySelectorAll('#groups-container .route-card')).map(c => c.getAttribute('data-group-card')),
    postCountDelta: posted.length - postCountBeforeEmptyDel
  };

  document.getElementById('result').textContent = JSON.stringify({ afterChinese, afterCollision, afterPrompt, afterEmpty, afterDeleteWithEmptySibling, afterDeleteEmptyDraft, modelSurfaceSyncCalls, toasts });
})().catch(e => {
  document.getElementById('result').textContent = 'ERROR:' + (e && e.stack || e);
});
</script>
</body>
</html>`;

const dumped = browser.dom(page, 4000, { windowSize: [412, 915] });
const match = dumped.match(/<pre id="result">([\s\S]*?)<\/pre>/);
assert(match, 'missing #result');
const raw = match[1].replace(/&quot;/g, '"').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');
assert(!raw.startsWith('ERROR:'), raw);
const out = JSON.parse(raw);

assert.equal(out.afterChinese.posted0.id, '日常对话-高速');
assert.equal(out.afterChinese.posted0.name, '日常对话 高速');
assert.equal(out.afterChinese.posted0.previousId, 'my-group-1');
assert.equal(out.afterChinese.chipText, 'group/日常对话-高速');
assert.equal(out.afterChinese.cardAttr, '日常对话-高速');

assert.equal(out.afterCollision.posted1.id, '主力编程-2');
assert.equal(out.afterCollision.posted1.previousId, '日常对话-高速');
assert.equal(out.afterCollision.chipText, 'group/主力编程-2');

assert.equal(out.afterPrompt.modalOpened, true);
assert.equal(out.afterPrompt.previewDisplay, '轻量・问答×AI');
assert.equal(out.afterPrompt.previewId, 'group/轻量问答AI');
assert.equal(out.afterPrompt.posted2.id, '轻量问答AI');
assert.equal(out.afterPrompt.posted2.name, '轻量・问答×AI');
assert.equal(out.afterPrompt.posted2.previousId, '主力编程-2');
assert.equal(out.afterPrompt.chipText, 'group/轻量问答AI');
assert.equal(out.afterPrompt.inputVal, '轻量・问答×AI');
assert.equal(out.afterPrompt.accessSyncDelta, 1, 'confirmed readback refreshes model surfaces exactly once');

assert.equal(out.afterEmpty.draftId, 'coding_fast');
assert.equal(out.afterEmpty.draftName, 'coding_fast');
assert.equal(out.afterEmpty.chipText, 'group/coding_fast');

assert.deepEqual(out.afterDeleteWithEmptySibling.postedIds, ['主力编程']);
assert.deepEqual(out.afterDeleteWithEmptySibling.cardIds, ['主力编程', 'coding_fast']);
assert.deepEqual(out.afterDeleteEmptyDraft.cardIds, ['主力编程']);
assert.equal(out.afterDeleteEmptyDraft.postCountDelta, 0);
assert(out.modelSurfaceSyncCalls.access >= 4, 'deleting/renaming groups must invalidate gateway access model catalog');
assert(out.modelSurfaceSyncCalls.ping >= 4, 'deleting/renaming groups must refresh home ping model selector');
assert(out.modelSurfaceSyncCalls.exposed >= 4, 'deleting/renaming groups must refresh exposed model list');
assert(out.modelSurfaceSyncCalls.eta >= 4, 'deleting/renaming groups must refresh ETA recommendation card');

console.log('dashboard-group-custom-name passed');
