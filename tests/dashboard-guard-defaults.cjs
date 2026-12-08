const fs=require('fs'),vm=require('vm'),assert=require('assert'),path=require('path');
const root=path.join(__dirname,'..');
const html=fs.readFileSync(path.join(root,'app/src/main/assets/dashboard.html'),'utf8');
const defaults=JSON.parse(fs.readFileSync(path.join(root,'app/src/main/assets/default_config.json'),'utf8')).guard;
let checks=0;const eq=(a,b)=>{checks++;assert.equal(a,b);};
eq(defaults.maxBodyBytes,0);eq(defaults.maxContextTokens,0);eq(defaults.maxOutputTokens,0);
assert(html.includes('id="guard-max-body" min="0" step="0.1" placeholder="0"'));checks++;
const elements={};
const context={document:{getElementById:id=>elements[id]||null},API_BASE:'',esc:s=>String(s),showToast:()=>{},alert:()=>{throw new Error('unexpected alert');},console};
vm.createContext(context);
const from=html.indexOf('    function guardFormValues() {'),to=html.indexOf('    // ============ 隐私脱敏开关',from);
vm.runInContext(html.slice(from,to),context);
eq(context.guardFormValues().maxBodyBytes,0);eq(context.guardFormValues().requestTimeoutSeconds,180);
for(const value of ['','0','bad','Infinity','-2']){elements['guard-max-body']={value};eq(context.guardFormValues().maxBodyBytes,0);eq(context.guardFormValues().requestTimeoutSeconds,180);}
elements['guard-max-body']={value:'3'};eq(context.guardFormValues().maxBodyBytes,3*1048576);
elements['guard-status']={innerHTML:''};
context.renderGuardStatus(defaults);assert(elements['guard-status'].innerHTML.includes('请求体裁剪 <b style="color:#38bdf8;">不裁剪</b>'));checks++;
context.renderGuardStatus({...defaults,ingressMaxBodyBytes:32*1048576});assert(elements['guard-status'].innerHTML.includes('单请求入站上限 32.0 MB，受并发预算约束'));checks++;
// A225-05: disabled guard shows explicit disabled banner instead of active crop settings
context.renderGuardStatus({...defaults,enabled:false,ingressMaxBodyBytes:32*1048576});
assert(elements['guard-status'].innerHTML.includes('上下文保护 <b style="color:#f59e0b;">已关闭</b>') && !elements['guard-status'].innerHTML.includes('当前生效'));checks++;
assert(html.includes('仅汇总各账号常规积分余额（不含专属资源包）') && html.includes('仅含专属积分（见下方单列，不并入常规总计）'));checks++;
// A225-09 & A225-10: explicit unit label & read-timeout empty-default hint in dashboard HTML
assert(html.includes('<strong id="home-quota-total">—</strong><span>常规积分</span>'));checks++;
assert(html.includes('上游读超时 (秒，留空=默认180)'));checks++;
context.renderGuardStatus({...defaults,maxBodyBytes:1945600});assert(elements['guard-status'].innerHTML.includes('1.86 MB'));checks++;
assert(html.includes('/api/account-ops/antigravity/disabled-status') && html.includes('/api/account-ops/antigravity/clear-disabled') && html.includes('已停用 (403 ToS)') && html.includes('解除停用'));checks++;
assert(html.includes('function qoderDedicatedCreditsTotal(') && html.includes('.ag-clear-disabled'));checks++;
// Execute real JS helpers for Qoder dedicated credits (including multi-regular-pool non-double-counting!) & DOM homeQuotaValueNode
const qStart = html.indexOf('    function homeQuotaCredits(');
const qEnd = html.indexOf('    function homeQuotaIsStacked(', qStart);
const qCtx = { homeQuotaFormat: new Intl.NumberFormat('en-US'), billingNumber: (v) => { if ((typeof v !== 'number' && typeof v !== 'string') || (typeof v === 'string' && !v.trim())) return null; const n = Number(v); return Number.isFinite(n) && n >= 0 ? n : null; }, billingUnit: (u) => ({ gift_units: '赠送单位', USD: '美元', usd: '美元', credits: '积分', request: '次数', requests: '次数', count: '个' }[u] || (typeof u === 'string' ? u : '')), homeQuotaAllowanceText: () => '', billingAllowanceText: () => '', homeQuotaBusy: false };
vm.createContext(qCtx);
vm.runInContext(html.slice(qStart, qEnd), qCtx);
const qRegularOnly = { scope: 'account', unit: 'credits', remaining: 1200, windows: [
  { name: 'Total credits', unit: 'credits', remaining: 1200 },
  { name: 'Credits', unit: 'credits', remaining: 800, aside: true },
  { name: 'Add-on credits', unit: 'credits', remaining: 400, aside: true }
] };
eq(qCtx.qoderDedicatedCreditsTotal('qoder_cn', qRegularOnly), null);
eq(qCtx.homeQuotaValue({ provider: 'qoder_cn' }, { allowance: qRegularOnly }, 1200), '剩 1,200 积分');
const qMixed = { scope: 'account', unit: 'credits', remaining: 1200, windows: [
  ...qRegularOnly.windows,
  { name: '专项包', unit: 'credits', remaining: 500, aside: true, dedicated: true }
] };
eq(qCtx.qoderDedicatedCreditsTotal('qoder_cn', qMixed), 500);
eq(qCtx.homeQuotaValue({ provider: 'qoder_cn' }, { allowance: qMixed }, 1200), '剩 1,200 积分 · 专属 500');
// Verify homeQuotaValueNode renders dedicated DOM span
const nStart = html.indexOf('    function homeQuotaValueNode(');
const nEnd = html.indexOf('    function renderHomeQuota(', nStart);
const mkEl = (tag) => {
  const el = { tag, className: '', textContent: '', children: [], append(...args){ this.children.push(...args); } };
  return el;
};
const nCtx = { homeQuotaFormat: new Intl.NumberFormat('en-US'), document: { createElement: mkEl, createTextNode: (t) => ({ text: t }) }, catPawReloginButton: () => null };
vm.createContext(nCtx);
vm.runInContext(html.slice(nStart, nEnd), nCtx);
const domNode = nCtx.homeQuotaValueNode({ provider: 'qoder_cn', amount: 1200, dedicated: 500, stale: false, errorKind: '' });
assert(domNode.className.includes('has-dedicated') && domNode.children.some(c => c.className === 'hq-ded' && c.textContent === '· 专属 500'));checks++;
const agStart = html.indexOf('    let antigravityDisabledMap = {};');
const agEnd = html.indexOf('    function renderAllProvidersCards()', agStart);
let agRerenders = 0, agModalRerenders = 0, clearMode = 'ok';
const agFetches = [];
const agCtx = {
  API_BASE: '', currentModalProviderId: 'antigravity',
  appConfig: { providers: [{ id: 'antigravity', accounts: [{ id: 'ag-1' }] }] },
  renderAllProvidersCards: () => { agRerenders++; },
  renderAccountModalList: (p) => { if (p === 'antigravity') agModalRerenders++; },
  showToast: () => {},
  fetch: async (url, opts) => {
    agFetches.push({ url, method: (opts && opts.method) || 'GET', body: opts && opts.body });
    return {
      json: async () => url.includes('disabled-status')
        ? { ok: true, entries: { 'antigravity:ag-1': { provider: 'antigravity', accountId: 'ag-1', until: Date.now() + 60000 } } }
        : (clearMode === 'fail' ? { ok: false, persisted: false, error: 'disk full' } : { ok: true, accountId: 'ag-1', cleared: true, persisted: true })
    };
  }
};
vm.createContext(agCtx);
vm.runInContext(html.slice(agStart, agEnd) + '\nthis.__getAgMap = () => antigravityDisabledMap;', agCtx);

// A-008 & A-021: expired dedicated package filtering + standalone dedicated render + cardAccountAllowanceText freshness
const nowMs = Date.now();
const qExpAndLive = { scope: 'account', unit: 'credits', remaining: 1000, observedAt: nowMs - 1000, windows: [
  { name: 'Total credits', unit: 'credits', remaining: 1000 },
  { name: 'Expired Ded', unit: 'credits', remaining: 900, aside: true, dedicated: true, runsOutAt: nowMs - 60000 },
  { name: 'Live Ded', unit: 'credits', remaining: 350, aside: true, dedicated: true, runsOutAt: nowMs + 86400000 }
] };
eq(qCtx.qoderDedicatedCreditsTotal('qoder_cn', qExpAndLive), 350);
const qDedOnly = { scope: 'account', unit: 'credits', observedAt: nowMs, windows: [
  { name: 'Dedicated Only', unit: 'credits', remaining: 420, aside: true, dedicated: true, runsOutAt: nowMs + 86400000 }
] };
eq(qCtx.qoderDedicatedCreditsTotal('qoder_cn', qDedOnly), 420);
assert(qCtx.homeQuotaValue({ provider: 'qoder_cn' }, { allowance: qDedOnly }, null).includes('420'));checks++;

const cardStart = html.indexOf('    function cardAccountAllowanceText(pid, acc) {');
const cardEnd = html.indexOf('    let antigravityDisabledMap = {};', cardStart);
const cardCtx = {
  homeQuotaFormat: new Intl.NumberFormat('en-US'),
  homeQuotaCredits: qCtx.homeQuotaCredits,
  qoderDedicatedCreditsTotal: qCtx.qoderDedicatedCreditsTotal,
  isExpiredQoderDedicatedWindow: qCtx.isExpiredQoderDedicatedWindow,
  billingAllowanceText: () => '',
  providerBillingCache: { qoder_cn: { observedAt: nowMs - 5000, accounts: [{ accountId: 'q1', snapshotAt: nowMs - 5000, allowance: qExpAndLive }] } },
  homeQuotaCache: new Map([[JSON.stringify(['qoder_cn', 'q1']), { observed: nowMs, allowance: { scope: 'account', unit: 'credits', remaining: 1500, observedAt: nowMs, windows: [{ name: 'Total credits', unit: 'credits', remaining: 1500 }] } }]])
};
vm.createContext(cardCtx);
vm.runInContext(html.slice(cardStart, cardEnd), cardCtx);
assert(cardCtx.cardAccountAllowanceText('qoder_cn', { id: 'q1' }).includes('1,500'));checks++;
cardCtx.providerBillingCache = {};
cardCtx.homeQuotaCache = new Map([[JSON.stringify(['qoder_cn', 'q2']), { observed: nowMs, allowance: qDedOnly }]]);
assert(cardCtx.cardAccountAllowanceText('qoder_cn', { id: 'q2' }).includes('420'));checks++;

// A225-09: real renderHomeQuota DOM verification for dedicated-only, regular+dedicated, and gateway-closed states
const rqStart = html.indexOf('    function renderHomeQuota(accounts) {');
const rqEnd = html.indexOf('    function markHomeQuotaOffline()', rqStart);
const mkDom = (tag) => {
  const classes = new Set();
  return {
    tag, className: '', textContent: '', hidden: false, disabled: false, attrs: {}, children: [],
    style: { setProperty: () => {} },
    classList: { add: (c) => classes.add(c), contains: (c) => classes.has(c) },
    setAttribute(k, v) { this.attrs[k] = v; },
    append(...args) { this.children.push(...args); },
    replaceChildren(...args) { this.children = args; }
  };
};
const rqEls = {
  'home-quota': mkDom('section'),
  'home-quota-refresh': mkDom('button'),
  'home-quota-status': mkDom('div'),
  'home-quota-details': mkDom('details'),
  'home-quota-total': mkDom('strong'),
  'home-quota-list': mkDom('ul'),
  'home-quota-summary-pill': mkDom('span')
};
const rqCtx = {
  document: { getElementById: (id) => rqEls[id] || null, createElement: mkDom, createTextNode: (t) => ({ text: t }) },
  homeQuotaFormat: new Intl.NumberFormat('en-US'),
  homeQuotaCache: new Map(),
  homeQuotaExpandedGroups: new Set(),
  homeQuotaCredits: qCtx.homeQuotaCredits,
  qoderDedicatedCreditsTotal: qCtx.qoderDedicatedCreditsTotal,
  homeQuotaValue: qCtx.homeQuotaValue,
  homeQuotaPercentWindows: () => [],
  homeQuotaChips: () => [],
  homeQuotaShortProvider: (l) => l,
  homeQuotaIsStacked: () => false,
  homeQuotaValueNode: nCtx.homeQuotaValueNode,
  gatewayRunning: true,
  homeQuotaBusy: false,
  homeQuotaAttempt: 'done',
  homeQuotaRecent: '',
  appConfig: { providers: [] }
};
vm.createContext(rqCtx);
vm.runInContext(html.slice(rqStart, rqEnd), rqCtx);
rqCtx.homeQuotaCache.set('q1', { observed: nowMs, allowance: qDedOnly });
rqCtx.renderHomeQuota([{ key: 'q1', provider: 'qoder_cn', id: 'q1', label: 'Qoder CN', name: '专属号', readable: true }]);
eq(rqEls['home-quota-total'].textContent, '—');
assert(rqEls['home-quota-status'].textContent.includes('1 个账号仅含专属积分（见下方单列，不并入常规总计）'));checks++;
rqCtx.homeQuotaCache.set('q2', { observed: nowMs, allowance: qMixed });
rqCtx.renderHomeQuota([{ key: 'q2', provider: 'qoder_cn', id: 'q2', label: 'Qoder CN', name: '混合号', readable: true }]);
eq(rqEls['home-quota-total'].textContent, '1,200');
assert(rqEls['home-quota-status'].textContent.includes('1/1 个账号计入常规积分（专属包单列）'));checks++;
rqCtx.gatewayRunning = false;
rqCtx.renderHomeQuota([{ key: 'q2', provider: 'qoder_cn', id: 'q2', label: 'Qoder CN', name: '混合号', readable: true }]);
assert(rqEls['home-quota-status'].textContent.includes('网关关闭'));checks++;
// A225-09: zero regular balance renders '0' (not '—'), and no-credit account shows '暂无可汇总的积分'
rqCtx.gatewayRunning = true;
rqCtx.homeQuotaCache.set('q0', { observed: nowMs, allowance: { scope: 'account', unit: 'credits', remaining: 0, windows: [{ name: 'Total credits', unit: 'credits', remaining: 0 }] } });
rqCtx.renderHomeQuota([{ key: 'q0', provider: 'qoder_cn', id: 'q0', label: 'Qoder CN', name: '零余额号', readable: true }]);
eq(rqEls['home-quota-total'].textContent, '0');
rqCtx.homeQuotaCache.delete('q_none');
rqCtx.renderHomeQuota([{ key: 'q_none', provider: 'qoder_cn', id: 'q_none', label: 'Qoder CN', name: '无额度号', readable: true }]);
eq(rqEls['home-quota-total'].textContent, '—');
assert(rqEls['home-quota-status'].textContent.includes('暂无可汇总的积分'));checks++;

const start=html.indexOf('    async function loadGuard() {'),end=html.indexOf('    async function saveFailover()',start);
vm.runInContext(html.slice(start,end),context);
(async()=>{
 let stored={...defaults},posts=[];
 context.fetch=async(url,options)=>{assert.equal(url,'/api/guard');if(options&&options.method==='POST'){const patch=JSON.parse(options.body);posts.push(patch);stored={...stored,...patch.guard};}return {json:async()=>({ok:true,guard:stored})};};
 for(const id of ['guard-enabled','guard-max-context','guard-max-output','guard-max-body','guard-keep-recent','guard-reserve','guard-read-timeout','failover-enabled','failover-targets'])elements[id]={value:'',checked:false};
 eq(context.guardFormValues().requestTimeoutSeconds,180);
 eq(context.guardFormValues().keepRecent,12);
 eq(context.guardFormValues().reserveTokens,4096);
 elements['guard-read-timeout'].value='15';
 eq(context.guardFormValues().requestTimeoutSeconds,15);
 // A225-10: out-of-range low values clamp to 15, while clearing restores default 180
 elements['guard-read-timeout'].value='0';
 eq(context.guardFormValues().requestTimeoutSeconds,15);
 elements['guard-read-timeout'].value='-5';
 eq(context.guardFormValues().requestTimeoutSeconds,15);
 elements['guard-read-timeout'].value='1000';
 eq(context.guardFormValues().requestTimeoutSeconds,900);
 elements['guard-read-timeout'].value='45';
 eq(context.guardFormValues().requestTimeoutSeconds,45);
 elements['guard-read-timeout'].value='';
 eq(context.guardFormValues().requestTimeoutSeconds,180);
 await context.loadGuard();eq(Number(elements['guard-max-body'].value),0);eq(Number(elements['guard-read-timeout'].value),180);eq(elements['guard-enabled'].checked,true);
 await context.saveGuard();eq(posts.length,1);eq(posts[0].guard.maxBodyBytes,0);eq(posts[0].guard.requestTimeoutSeconds,180);eq(stored.maxBodyBytes,0);
 stored={...defaults,requestTimeoutSeconds:45};await context.loadGuard();eq(Number(elements['guard-read-timeout'].value),45);
 elements['guard-read-timeout'].value='';await context.saveGuard();eq(stored.requestTimeoutSeconds,180);
 stored={...defaults,maxBodyBytes:3*1048576};await context.loadGuard();eq(Number(elements['guard-max-body'].value),3);await context.saveGuard();eq(stored.maxBodyBytes,3*1048576);
 stored={...defaults,maxBodyBytes:1945600};await context.loadGuard();eq(Number(elements['guard-max-body'].value),1.86);
 await agCtx.refreshAntigravityDisabledStatus(true);
 assert(agCtx.__getAgMap()['ag-1'] && agRerenders >= 1 && agModalRerenders >= 1);checks++;
 assert(agFetches[0].url.includes('/api/account-ops/antigravity/disabled-status') && agFetches[0].method === 'POST');checks++;
 clearMode = 'fail';
 await agCtx.clearAntigravityDisabled('ag-1');
 assert(agCtx.__getAgMap()['ag-1']);checks++;
 clearMode = 'ok';
 await agCtx.clearAntigravityDisabled('ag-1');
 assert(!agCtx.__getAgMap()['ag-1']);checks++;
 const clearReq = agFetches[agFetches.length - 1];
 assert(clearReq.url.includes('/api/account-ops/antigravity/clear-disabled') && clearReq.method === 'POST' && JSON.parse(clearReq.body).accountId === 'ag-1');checks++;
 // Build 237 D-P1-6: Qoder dedicated-only credits window with remainingPercent must NOT be grouped into pctWindows progress bars
 const qDedEntry = { allowance: { scope: 'account', unit: 'credits', windows: [
   { name: 'Coding专属', unit: 'credits', remaining: 500, total: 1000, remainingPercent: 50, aside: true, dedicated: true, runsOutAt: nowMs + 86400000 },
   { name: '已过期专属', unit: 'credits', remaining: 200, total: 1000, remainingPercent: 20, aside: true, dedicated: true, runsOutAt: nowMs - 86400000 }
 ] } };
 assert.equal(rqCtx.homeQuotaPercentWindows(qDedEntry, 'qoder_cn').length, 0);checks++;
 console.log('dashboard guard defaults PASS checks='+checks);
})().catch(e=>{console.error(e);process.exitCode=1;});
