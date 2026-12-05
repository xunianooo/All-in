'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const browser = require('./browser-fixture.cjs');

process.env.ALLIN_TEST_TMP ||= path.resolve('build');
const html = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/dashboard.html'), 'utf8');
const css = [...html.matchAll(/<style[^>]*>[\s\S]*?<\/style>/g)].map(m => m[0]).join('');
const modalStart = html.indexOf('<!-- 治理页 CSV 日志导出底部面板');
const modalEnd = html.indexOf('<!-- 供应商账号管理与移除弹窗 -->');
assert.ok(modalStart > 0 && modalEnd > modalStart, 'csv export modal markup present');
const modalMarkup = html.slice(modalStart, modalEnd);

const jsStart = html.indexOf('    const csvExportState = {');
const jsEnd = html.indexOf('    function fmtNum(n) {');
assert.ok(jsStart > 0 && jsEnd > jsStart, 'csv export controller script present');
const csvScript = html.slice(jsStart, jsEnd);

const fixture = `<!doctype html><html class="glass-ui"><head>${css}</head><body class="liquid-glass" style="width:360px;margin:0">
<div data-sub-pane="logs:sessions"></div>
<button id="diag-mode-failed" aria-pressed="true"></button>
<select id="diag-provider-filter">
  <option value="">全部供应商</option>
  <option value="workbuddy">WorkBuddy</option>
  <option value="openai">OpenAI</option>
</select>
${modalMarkup}
<pre id="result">WAIT</pre>
<script>
window.addEventListener('error', e => { document.getElementById('result').textContent = 'ERR ' + e.message; });
window.requestAnimationFrame = fn => { fn(); return 1; };
const API_BASE = '';
let usageDays = 7;
let usageGroup = 'provider';
let appConfig = {
  providers: [
    { id: 'minimax-code', name: 'MiniMax Code', accounts: [{ token: 't' }] },
    { id: 'catpaw', name: '妙手 CatPaw (美团)', accounts: [{ token: 't' }] },
    { id: 'custom-610da454-f05b-4313-8f75-a9ebf61f6783', name: '我的中转站', type: 'custom-api', keys: ['k'] },
    { id: 'agentmore', name: 'AgentMore', status: 'placeholder', accounts: [], keys: [] },
    { id: 'dangbei', name: '当贝 AI', status: 'placeholder', accounts: [], keys: [] },
    { id: 'anthropic', name: 'Anthropic', accounts: [], keys: [] }
  ]
};
const toasts = [];
const nativeCalls = [];
const fetchCalls = [];
const downloads = [];
function showToast(msg) { toasts.push(String(msg)); }
window.AllInNative = {
  openUsageCsvExport: (range, day, scope, group, provider) => {
    nativeCalls.push({ range, day, scope, group, provider });
    return true;
  }
};
window.fetch = async url => {
  fetchCalls.push(url);
  return {
    ok: true,
    status: 200,
    headers: {
      get: k => ({
        'X-AllIn-Export-Filename': 'allin-failed-workbuddy-1d-2026-12-05.csv',
        'X-AllIn-Export-Rows': '5',
        'X-AllIn-Export-Truncated': 'false'
      })[k] || null
    },
    blob: async () => new Blob(['\\uFEFFtime,provider\\n2026-12-05,workbuddy\\n'], { type: 'text/csv' })
  };
};
HTMLAnchorElement.prototype.click = function () {
  downloads.push(this.download);
};
${csvScript}
(async () => {
  const el = id => document.getElementById(id);
  const check = (cond, msg) => { if (!cond) throw new Error(msg); };
  const backdrop = el('csv-export-backdrop');
  const sheet = backdrop.querySelector('.csv-export-sheet');

  // 1) 从用量分析页打开：预选 summary + 继承 usageGroup=provider + usageDays=7
  openCsvExportModal('usage');
  await Promise.resolve();
  check(!backdrop.hidden && backdrop.classList.contains('is-open'), 'usage entry opens modal');
  check(el('csv-scope-seg').style.getPropertyValue('--seg-idx') === '2', 'summary scope active');
  check(el('csv-group-collapse').classList.contains('is-open'), 'summary opens group collapse');
  check(!el('csv-day-collapse').classList.contains('is-open'), '7d keeps day collapse closed');
  check(el('csv-group-seg').style.getPropertyValue('--seg-idx') === '1', 'inherits usageGroup=provider');
  check(el('csv-preview-file').textContent.startsWith('allin-summary-provider-7d-'), 'preview filename reflects summary provider 7d');
  check(el('csv-export-submit').textContent === '选择保存位置并导出', 'native SAF button label');

  // 2) 360px 窄屏明暗主题零横向溢出 + 弹窗层级严格低于玻璃下拉菜单(.glass-menu-overlay)
  for (const theme of ['light', 'dark']) {
    document.documentElement.dataset.theme = theme;
    check(sheet.scrollWidth <= sheet.clientWidth + 1, 'no horizontal overflow in ' + theme);
  }
  const backdropZ = Number(getComputedStyle(backdrop).zIndex) || 0;
  const menuProbe = document.createElement('div');
  menuProbe.className = 'glass-menu-overlay';
  document.body.appendChild(menuProbe);
  const glassMenuZ = Number(getComputedStyle(menuProbe).zIndex) || 0;
  menuProbe.remove();
  check(backdropZ > 0 && glassMenuZ > backdropZ, 'glass-menu-overlay z-index (' + glassMenuZ + ') must stay above csv-export-backdrop (' + backdropZ + ')');

  // 2.5) 供应商列表仅展示已配置/有记录的正式名称，绝不出现 placeholder 占位项或自定义裸 UUID
  const provOpts = Array.from(el('csv-export-provider').options).map(o => ({ value: o.value, label: o.textContent }));
  check(!provOpts.some(o => o.value === 'agentmore' || o.value === 'dangbei' || o.value === 'anthropic'), 'excludes placeholder and unconfigured stubs');
  check(provOpts.some(o => o.value === 'catpaw' && o.label === '妙手 CatPaw'), 'catpaw displays canonical name');
  check(provOpts.some(o => o.value === 'minimax-code' && o.label === 'MiniMax Code'), 'minimax-code displays canonical name');
  check(provOpts.some(o => o.value === 'custom-610da454-f05b-4313-8f75-a9ebf61f6783' && o.label === '我的中转站'), 'custom provider displays user name instead of raw UUID');
  onCsvExportProviderChange('custom-610da454-f05b-4313-8f75-a9ebf61f6783');
  check(el('csv-preview-main').textContent.includes('我的中转站') && !el('csv-preview-main').textContent.includes('custom-610da454'), 'preview shows friendly provider name');
  onCsvExportProviderChange('');

  // 3) 切换全部 6 个时间范围与指定日期展开/收起
  for (const range of ['today', '1d', '7d', '30d', 'day', 'all']) {
    setCsvExportRange(range);
    check(el('csv-day-collapse').classList.contains('is-open') === (range === 'day'), 'day collapse state for ' + range);
  }
  setCsvExportRange('day');
  onCsvExportDayChange('2026-11-30');
  check(el('csv-preview-file').textContent === 'allin-summary-provider-day-2026-11-30.csv', 'day filename preview');

  // 4) 原生 SAF 提交 -> 取消保留面板 -> 再提交成功关闭并 toast
  await submitCsvExport();
  check(nativeCalls.length === 1 && nativeCalls[0].range === 'day' && nativeCalls[0].day === '2026-11-30' && nativeCalls[0].scope === 'summary' && nativeCalls[0].group === 'provider', 'native SAF call args');
  check(el('csv-export-submit').disabled === true, 'button locked while SAF active');
  window.__onUsageCsvExportResult({ ok: false, cancelled: true });
  check(!backdrop.hidden && el('csv-export-submit').disabled === false, 'cancel keeps sheet open and unlocks');
  await submitCsvExport();
  window.__onUsageCsvExportResult({ ok: true, rows: 12, size: 4096, truncated: false, name: 'allin-summary-provider-day-2026-11-30.csv' });
  check(!backdrop.classList.contains('is-open'), 'success closes sheet');
  check(toasts.some(t => t.includes('已导出 12 条') && t.includes('4 KB')), 'success toast formatted');

  // 5) 从运行明细（仅失败 + workbuddy 筛选）打开 + 浏览器端 fetch/Blob 降级
  el('diag-provider-filter').value = 'workbuddy';
  delete window.AllInNative;
  openCsvExportModal('ops');
  check(csvExportState.scope === 'failed', 'ops failed tab preselects failed scope');
  check(csvExportState.provider === 'workbuddy', 'ops inherits diag provider filter');
  check(!el('csv-group-collapse').classList.contains('is-open'), 'failed scope hides group collapse');
  check(el('csv-export-submit').textContent === '立即下载 CSV', 'web fallback button label');
  setCsvExportRange('1d');
  await submitCsvExport();
  check(fetchCalls.length === 1 && fetchCalls[0].includes('range=1d') && fetchCalls[0].includes('scope=failed') && fetchCalls[0].includes('provider=workbuddy'), 'web fetch query params');
  check(downloads[0] === 'allin-failed-workbuddy-1d-2026-12-05.csv', 'web blob download filename');

  // 6) Escape 快捷键关闭
  openCsvExportModal('usage');
  await Promise.resolve();
  document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
  check(!backdrop.classList.contains('is-open'), 'Escape closes sheet');

  el('result').textContent = 'PASS';
})().catch(e => { document.getElementById('result').textContent = 'FAIL ' + e.message; });
</script></body></html>`;

const result = browser.dom(fixture, 1700).match(/<pre id="result">([^<]*)<\/pre>/)?.[1];
assert.equal(result, 'PASS');
assert.ok(html.includes("source.closest('#csv-export-backdrop')"), 'glassMenu mounts select popover inside #csv-export-backdrop');
console.log('Governance CSV export modal, SAF bridge, web fallback and 360px layout passed');
