const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { dom } = require('./browser-fixture.cjs');

const root = path.resolve(__dirname, '..');
const html = fs.readFileSync(path.join(root, 'app/src/main/assets/dashboard.html'), 'utf8');

function part(start, end) {
  const from = html.indexOf(start);
  const to = html.indexOf(end, from);
  assert(from >= 0 && to > from, 'missing section: ' + start);
  return html.slice(from, to);
}

const section = part('      <section id="workbuddy-tasks-view"', '      <div id="gateway-advanced-view" hidden>');
const script = part('    const WBT_TIER2_SPECS = [', '    function checkinText(');
const css = html.match(/<style>([\s\S]*?)<\/style>/)[1];

const test = String.raw`
let checks = 0;
const verify = (ok, msg) => { checks++; if (!ok) throw new Error(msg); };
let wbtState = null;
const wbtExpanded = { acc1: true };
let wbtPollTimer = null;
function wbtVisible() { return false; }
function wbtStart() {}
`;

const assertions = String.raw`
(() => {
  const sample = {
    ok: true,
    ineligible: [],
    job: { running: false, logs: [] },
    accounts: [{
      accountId: 'acc1',
      displayName: '主号',
      loaded: true,
      completedCount: 1,
      totalCount: 4,
      claimableCount: 0,
      potentialCredit: 200,
      tasks: [
        { task_code: 'chat_5', title: '对话活跃 ×5', tier: 1, credit: 100, claimed: true, locked: false, automated: true },
        { task_code: 'Sequential_Tasks_1', title: '小程序首次对话', tier: 1, credit: 100, claimed: false, locked: false, automated: true },
        { task_code: 'Sequential_Tasks_2', title: '小程序选专家对话', tier: 1, credit: 200, claimed: false, locked: true, automated: true },
        { task_code: 'wb_wechat_oa_subscribe_task', title: '<img src=x onerror=alert(1)> 关注公众号', tier: 1, credit: 50, claimed: false, locked: false, automated: false },
        { task_code: 'expert_5', title: '体验 5 位平台专家', tier: 2, credit: 100, claimed: false, locked: false, automated: true }
      ]
    }]
  };

  wbtState = sample;
  wbtRender(sample);
  const pills = [...document.querySelectorAll('#wbt-accounts .wbt-task-pill')];
  verify(pills.length === 5, 'locked and passive tasks remain visible instead of hidden, got=' + pills.length);
  verify(pills.some(p => p.textContent.includes('小程序首次对话') && p.textContent.includes('+100c')), 'Sequential_Tasks_1 visible with reward');
  verify(pills.some(p => p.textContent.includes('小程序选专家对话') && p.textContent.includes('未解锁') && p.classList.contains('muted')), 'locked task shows 未解锁 pill');
  verify(pills.some(p => p.textContent.includes('+50c') && p.textContent.includes('<img src=x')), 'passive task renders reward and XSS safely as text');
  verify(!document.querySelector('#wbt-accounts img'), 'no HTML img injection inside wbt-accounts');

  document.getElementById('wbt-tier2-toggle').checked = true;
  wbtOnTier2Change();
  verify(document.querySelector('#wbt-accounts .wbt-tier2-sec'), 'tier2 drawer rendered when toggled on');
  const gridPills = [...document.querySelectorAll('#wbt-accounts .wbt-drawer-inner > .wbt-grid .wbt-task-pill')];
  verify(gridPills.length === 4 && gridPills.some(p => p.textContent.includes('未解锁')), 'tier1 tasks including locked stay visible in main grid when tier2 enabled');
  document.getElementById('result').textContent = 'PASS ' + checks;
})();
`;

const harness = `<!doctype html><html lang="zh-CN"><meta charset="utf-8"><style>${css}</style>
<body>${section.replace(' hidden ', ' ')}<pre id="result">WAIT</pre>
<script>${test}${script}${assertions}</script></body></html>`;

process.env.ALLIN_TEST_TMP ||= path.join(root, 'build');
const output = dom(harness, 3000, { windowSize: [390, 900] });
const result = output.match(/<pre id="result">([^<]+)<\/pre>/)?.[1];
assert(result?.startsWith('PASS '), result || 'Missing browser result');
console.log('WorkBuddy tasks browser regression:', result);
