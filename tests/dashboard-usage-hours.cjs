'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const browser = require('./browser-fixture.cjs');
const source = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/dashboard.html'), 'utf8');
const css = [...source.matchAll(/<style(?:\s[^>]*)?>([\s\S]*?)<\/style>/g)].map(match => match[1]).join('\n');
const render = source.slice(source.indexOf('    function renderUsageHours('), source.indexOf('    let usageRevision = 0;'));
process.env.ALLIN_TEST_TMP ||= path.resolve('build');
const frame = (theme, width) => '<!doctype html><html class="glass-ui" data-theme="'+theme+'"><style>'+css+'</style><body class="liquid-glass"><section class="container" style="width:'+width+'px;margin:0 auto"><div class="card"><div id="usage-hours"></div></div></section><pre id="result">WAIT</pre><script>'+render+`
function fmtFull(value) { return value.toLocaleString('en-US'); }
try {
  const check = (ok, message) => { if (!ok) throw Error(message); };
  const chart = document.getElementById('usage-hours');
  const get = selector => chart.querySelector(selector);
  check(document.querySelector('.container').getBoundingClientRect().width === ${width}, 'wrong content width');
  renderUsageHours([{hour: 0, tokens: 0, requests: 0}], 0, 7);
  check(chart.textContent === '所选时段暂无调用' && !get('.usage-clock-svg'), 'invalid empty state');
  renderUsageHours([], 2, 7);
  check(chart.textContent === '暂无可显示的时段数据', 'row without hour mistaken for empty ledger');
  const buckets = [{hour: 6, tokens: 0, requests: 1, tokensRecorded: true}, {hour: 10, tokens: 8500, requests: 3}, {hour: 12, tokens: 0, requests: 2, hasActivity: true}, {hour: 18, tokens: 15, requests: 0}, {hour: 23, tokens: 1, requests: 1}];
  renderUsageHours(buckets, 7, 7);
  const svg = get('.usage-clock-svg');
  const hours = [...chart.querySelectorAll('.usage-hour')];
  check(svg && hours.length === 24, 'wrong 24h clock rays');
  check(svg.getBoundingClientRect().width <= ${width}, 'clock overflows width');
  const zeroRay = hours[6].querySelector('.usage-clock-ray');
  const maxRay = hours[10].querySelector('.usage-clock-ray');
  const missingRay = hours[12].querySelector('.usage-clock-ray');
  const rayLen = r => Math.hypot(Number(r.getAttribute('x2')) - Number(r.getAttribute('x1')), Number(r.getAttribute('y2')) - Number(r.getAttribute('y1')));
  check(rayLen(maxRay) > rayLen(zeroRay) + 20, 'peak ray must be longer than zero ray');
  check(missingRay.getAttribute('stroke-dasharray') && !zeroRay.getAttribute('stroke-dasharray'), 'zero and missing rays must look distinct');
  hours[12].dispatchEvent(new MouseEvent('click', {bubbles: true})); check(get('.usage-hour-detail').textContent === '12:00 · 2 次请求 · Token 用量未记录', 'missing usage fabricated');
  hours[6].dispatchEvent(new MouseEvent('click', {bubbles: true})); check(get('.usage-hour-detail').textContent === '06:00 · 1 次请求 · 0 Token', 'real zero lost');
  hours[10].dispatchEvent(new MouseEvent('click', {bubbles: true})); check(get('.usage-hour-detail').textContent === '10:00 · 3 次请求 · 8,500 Token', 'incorrect click detail');
  hours[10].dispatchEvent(new KeyboardEvent('keydown', {key: 'End', bubbles: true}));
  check(document.activeElement === hours[23] && hours[23].getAttribute('aria-pressed') === 'true', 'keyboard selection');
  renderUsageHours(buckets, 7, 7); check(get('.usage-hour-detail').textContent.startsWith('23:00') && document.activeElement === get('[aria-pressed="true"]'), 'selection/focus lost on refresh');
  renderUsageHours(buckets, 7, 30); check(!get('[aria-pressed="true"]'), 'old selection carried across date range');
  renderUsageHours([{hour: 12, tokens: 0, requests: 2, hasActivity: true}], 2, 7);
  check(get('.usage-hour-detail').textContent.includes('暂无可绘制'), 'missing-only chart glosses over missing data');
  renderUsageHours([], 0, 7); check(!get('.usage-clock-svg') && !get('.usage-hour-detail'), 'stale data in empty state');
  document.getElementById('result').textContent = 'PASS';
} catch (err) { document.getElementById('result').textContent = 'FAIL ' + err.message; }
</script>`;
for (const theme of ['light', 'dark']) for (const width of [320, 360, 390]) {
  const dom = browser.dom(frame(theme, width), 2000);
  const result = dom.match(/id="result"[^>]*>([^<]*)<\/pre>/)?.[1];
  assert.equal(result, 'PASS', `${theme} ${width}px: ${result}`);
}
console.log('Usage chart passed in light/dark at 320, 360 and 390 CSS px content width.');
