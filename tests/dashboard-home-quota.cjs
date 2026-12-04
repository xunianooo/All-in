const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {dom} = require('./browser-fixture.cjs');
const root = path.resolve(__dirname, '..');
const html = fs.readFileSync(path.join(root, 'app/src/main/assets/dashboard.html'), 'utf8');

function part(start, end) {
  const from = html.indexOf(start), to = html.indexOf(end, from);
  assert(from >= 0 && to > from, start);
  return html.slice(from, to);
}

const card = part('      <section class="card home-quota"', '      <div class="glass-section-heading"><h2>快捷入口');
assert(html.indexOf(card) > html.indexOf('<div class="grid-stats">'));
const script = part('    // A home refresh only reads billing;', '    const providerBillingCache =');
const helpers = part('    function billingNumber(', '    function billingFreshness(');
const logos = part('    const PROVIDER_ICON_FILES = Object.freeze({', '    document.querySelectorAll(\'[data-provider-logo]\')');
const assetsBase = require('url').pathToFileURL(path.join(root, 'app/src/main/assets') + path.sep).href;
const css = html.match(/<style>([\s\S]*?)<\/style>/)[1];
const test = String.raw`
let checks=0;
const node=id=>document.getElementById(id);
const verify=(value,message)=>{checks++;if(!value)throw new Error(message);};
const esc=x=>{const n=document.createElement('div');n.textContent=String(x??'');return n.innerHTML.replaceAll('"','&quot;').replaceAll("'",'&#39;');};
const money=(remaining,windows=[])=>({scope:'account',unit:'credits',remaining,windows});
const wb={id:'workbuddy',name:'WorkBuddy',accounts:[{id:'a',name:'主账号'},{id:'off',enabled:false}]};
const trae={id:'trae-cn',name:'Trae CN',accounts:[{id:'a',name:'工作账号'}]};
const raccoon={id:'raccoon',name:'小浣熊',accounts:[{id:'r',name:'<img src=x onerror=alert(1)>'}]};
const loomy={id:'loomy',name:'Loomy',accounts:[{id:'l',name:'钱包'}]};
const codex={id:'codex',name:'Codex',accounts:[{id:'c',name:'订阅账号'}]};
const account=(accountId,allowance)=>({accountId,allowance});
const data={workbuddy:[account('a',money(2223.41,[{remaining:2223.41,unit:'credits'}])),account('off',money(99999))],
 'trae-cn':[account('a',money(undefined,[{name:'Credits',remaining:2062.06,unit:'credits'}]))],
 raccoon:[account('r',{...money(3474),dailyGrantRemaining:30})],
 loomy:[account('l',money(0,[{name:'daily',remaining:0,unit:'credits'}]))],
 codex:[account('c',{scope:'account',unit:'percent',windows:[{name:'weekly',remainingPercent:80}]})]};
let gatewayRunning=true,statusRevision=0,providerWriteRevision=0;
let appConfig={providers:[wb,trae,raccoon,loomy,codex]};
const API_BASE='';
const requests=[];
let error='',active=0,peak=0,heldProvider='',release;
const providerBillingCache={}, billingRequests={}, billingPending=new Map(), billingCatalogPending=new Map();
const notices=[], authCalls=[], authPaths=[], migrationNotices=[];
function alert(text) { migrationNotices.push(text); }
let authUrl='', authClosed=false, closeDuringPoll=false, reloads=0;
let holdPrepare=false, holdOpen=false, holdPoll=false, releasePrepare, releaseOpen, openStarted, pollStarted, cancelOptions=[];
function showToast(text) { notices.push(text); }
function updateBillingPanel() {}
function renderAllProvidersCards() {}
async function loadConfig() { reloads++; }
async function fetch(url,opts) {
 if(/^\/api\/auth\/catpaw\/(relogin|login)\//.test(url)) {
   const action=url.split('/').at(-1);
   const ordinary=url.includes('/catpaw/login/');
   authPaths.push(url);
   authCalls.push([action, JSON.parse(opts.body)]);
   let result;
   if(action==='prepare') {
     if(holdPrepare) await new Promise(resolve=>releasePrepare=resolve);
     result={ok:true,flowId:'fixture-flow'};
   }
   else if(action==='open') {
     if(holdOpen) {
       openStarted();
       await new Promise(resolve=>releaseOpen=resolve);
     }
     result={ok:true,flowId:'fixture-flow',url:'https://auth.fixture.invalid/login'};
   }
   else if(action==='poll' && holdPoll) {
     pollStarted();
     await new Promise((_,reject)=>opts.signal.addEventListener('abort',()=>reject(new Error('poll aborted')),{once:true}));
   }
   else if(closeDuringPoll && action==='poll') {
     authClosed=true;
     await new Promise((_,reject)=>opts.signal.addEventListener('abort',()=>reject(new Error('poll aborted')),{once:true}));
   } else if(action==='cancel') {
     cancelOptions.push(opts);
     result=ordinary ? {ok:false,status:'cancelled'} : {ok:true,status:'pending'};
   }
   else if(action==='status') result={ok:true,status:'committed',accountId:'target/id'};
   else result=ordinary ? {ok:true,status:'ready',accountId:'new-id',migrationNotice:'原记录未恢复，请核对后停用旧记录'}
     : {ok:true,status:'ready',accountId:'target/id',balance:account('target/id',money(42))};
   return {ok:true,json:async()=>result};
 }
 const provider=new URL(url,'http://fixture').searchParams.get('provider');
 requests.push({url,method:opts.method||'GET'});
 peak=Math.max(peak,++active);
 try {
   if(provider===heldProvider)await new Promise(resolve=>release=resolve);
   else await new Promise(resolve=>setTimeout(resolve,8));
   if(provider===error)throw new Error('fixture unavailable');
   return {ok:true,json:async()=>({ok:true,provider,accounts:data[provider]})};
 } finally {active--;}
}
`;
const assertions = String.raw`
(async()=>{
 await refreshHomeQuota();
 verify(node('home-quota-total').textContent==='7,759.47','expected total ignores repeating windows and disabled accounts');
 verify(node('home-quota-status').textContent.includes('4/5')&&node('home-quota-status').textContent.includes('最近更新'),'actual coverage and timestamp');
 verify(node('home-quota-list').textContent.includes('80%'),'percentage visible in details');
 verify(!node('home-quota-list').querySelector('img[src="x"],.hq-acc img,.hq-single-a img')&&node('home-quota-list').textContent.includes('<img src=x'),'account name rendered as text');
 verify(node('home-quota-list').querySelectorAll('.hq-single .hq-icon,.hq-group .hq-icon').length===5,'each displayed account/provider shows a circular icon');
 verify(node('home-quota-list').querySelector('.hq-single .provider-logo')?.dataset.providerLogoId==='workbuddy','single row uses provider icon');
 verify(node('home-quota-list').querySelector('.hq-group .provider-logo')?.dataset.providerLogoId==='codex','window group uses provider icon');
 verify(peak===3&&requests.length===5&&requests.every(r=>r.method==='GET'&&r.url.startsWith('/api/providers/billing?')),'three-way read-only batching');
 for(let i=0;i<5;i++)await refreshHomeQuota();
 verify(requests.length===5,'poll does not refetch unchanged accounts');
 node('home-quota-details').open=true;
 verify([...node('home-quota-list').children].every(row=>row.scrollWidth<=row.clientWidth),'account rows fit the narrow card');
 error='raccoon';
 const first=refreshHomeQuota(true); await refreshHomeQuota(true); await first;
 verify(requests.length===10&&!node('home-quota-refresh').disabled,'refresh double-click sends one batch');
 verify(node('home-quota-total').textContent==='7,759.47'&&node('home-quota-status').textContent.includes('上次结果'),'failed account keeps marked snapshot');
 verify(node('home-quota-details').open,'refresh keeps disclosure expanded');
 data.loomy=[account('l',money(1.25,[{name:'daily',remaining:2.25,unit:'credits'}]))];
 appConfig.providers=appConfig.providers.filter(p=>p.id!=='raccoon');
 await refreshHomeQuota();
 verify(node('home-quota-total').textContent==='4,288.97'&&!node('home-quota-list').textContent.includes('小浣熊'),'removed accounts vanish and independent Loomy wallets add');
 heldProvider='trae-cn';
 const busy=refreshHomeQuota(true);
 verify(node('home-quota-refresh').disabled,'refresh disabled while busy');
 gatewayRunning=false; statusRevision++;
 data['trae-cn']=[account('a',money(700000))];
 release(); await busy;
 verify(node('home-quota-total').textContent==='4,288.97'&&node('home-quota-status').textContent.includes('网关关闭'),'late response cannot repopulate stopped gateway');
 verify(node('home-quota-refresh').disabled,'closed gateway cannot refresh');
 heldProvider=''; gatewayRunning=true;
 appConfig.providers=[trae]; data['trae-cn']=[account('a',{...money(undefined),unlimited:true})];
 await refreshHomeQuota();
 verify(node('home-quota-total').textContent==='—'&&node('home-quota-list').textContent.includes('不限额'),'unlimited is not numeric zero');
 data['trae-cn']=[account('a',money(0))]; await refreshHomeQuota(true);
 verify(node('home-quota-total').textContent==='0','known zero remains numeric');
 appConfig.providers=[]; await refreshHomeQuota();
 verify(node('home-quota-details').hidden&&node('home-quota-status').textContent==='暂无启用账号','empty state hides disclosure');
 verify(homeQuotaCredits('loomy',money(undefined,[{name:'daily',remaining:4,unit:'credits'}]))===null,'partial wallet excluded');
 verify(homeQuotaCredits('zcode',{scope:'account',unit:'gift_units',remaining:200})===null,'gift units excluded');
 verify(homeQuotaCredits('trae-cn',money(undefined,[{name:'Credits',remaining:20,unit:'credits',scope:'model'}]))===null,'model windows excluded');
 data['trae-cn']=[account('a',money(0)),account('b',money(12))];
 appConfig={providers:[{id:'trae-cn',name:'Trae CN',accounts:[{id:'a',name:'A'},{id:'b',name:'B'}]},{id:'unknown_vendor',name:'FutureAI',accounts:[{id:'u1',name:'f1@demo'}]}]};
 await refreshHomeQuota();
 verify(node('home-quota-list').querySelector('.hq-group .hq-gname .hq-icon.provider-logo')?.dataset.providerLogoId==='trae-cn','multi-account group renders circular provider icon');
 verify(node('home-quota-list').querySelector('.hq-single .hq-icon .provider-logo-fallback')?.textContent==='F','unknown future provider renders circular initial fallback');
 appConfig.providers=[trae,{id:'catpaw',name:'妙手 CatPaw',accounts:[{id:'target/id',name:'Original'},{id:'other',name:'Other'}]}];
 data['trae-cn']=[{accountId:'a',errorKind:'sign_in_required'}];
 data.catpaw=[{accountId:'target/id',errorKind:'sign_in_required'},{accountId:'other',errorKind:'unavailable'}];
 await refreshHomeQuota(true);
 const actions=node('home-quota-list').querySelectorAll('button.catpaw-relogin');
 verify(actions.length===1 && actions[0].closest('.hq-row').textContent.includes('Original'),'only the explicitly expired CatPaw row is actionable');
 window.open=()=>({get closed(){return authClosed;},location:{replace(url){authUrl=url;}},close(){authClosed=true;}});
 const handler = actions[0].onclick;
 let completion;
 actions[0].onclick = event => { completion = handler(event); };
 actions[0].click();
 await completion;
 verify(JSON.stringify(authCalls)===JSON.stringify([['prepare',{accountId:'target/id'}],['open',{flowId:'fixture-flow'}],['poll',{flowId:'fixture-flow'}]]),'exact quota action pins its original account ID');
 verify(authUrl==='https://auth.fixture.invalid/login' && authClosed,'official popup opens and closes on verified return');
 verify(node('home-quota-total').textContent==='42' && notices.at(-1).includes('额度已刷新'),'balance refresh is reflected in the original row');
 authClosed=false; closeDuringPoll=true; authCalls.length=0;
 await startCatPawRelogin('target/id');
 verify(authCalls.map(([action])=>action).join(',')==='prepare,open,poll,cancel,status','closing during a poll cancels and confirms ambiguous status');
 verify(authCalls.slice(1).every(([,body])=>body.flowId==='fixture-flow'),'close and status query use the original flow');
 verify(reloads===2 && notices.at(-1)==='妙手账号已更新，额度仍在刷新','committed close reloads config and reports refresh in progress');
 verify(node('home-quota-total').textContent==='42' && homeQuotaCache.get(JSON.stringify(['catpaw','target/id']))?.stale,
   'committed status retains a previously observed balance marked stale');
 const expired={accountId:'target/id',errorKind:'sign_in_required'};
 const sibling={accountId:'other',errorKind:'unavailable'};
 providerBillingCache.catpaw={accounts:[expired,sibling]};
 homeQuotaCache.set(JSON.stringify(['catpaw','target/id']),expired);
 await catPawReloginReturned({ok:true,status:'committed',accountId:'target/id'});
 verify(!node('home-quota-list').querySelector('button.catpaw-relogin') && !homeQuotaCache.has(JSON.stringify(['catpaw','target/id'])),
   'committed result clears the old sign-in action');
 verify(providerBillingCache.catpaw.accounts.length===1 && providerBillingCache.catpaw.accounts[0]===sibling,
   'committed result invalidates only the original account in the billing cache');
 authClosed=false; closeDuringPoll=false; holdPoll=true; authCalls.length=0; cancelOptions.length=0;
 const started=new Promise(resolve=>pollStarted=resolve);
 const hiddenPoll=startCatPawRelogin('target/id');
 await started;
 const beforeHiddenReloads=reloads, beforeHiddenNotices=notices.length;
 window.dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true}));
 window.dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true}));
 await hiddenPoll;
 verify(authClosed && authCalls.map(([action])=>action).join(',')==='prepare,open,poll,cancel','pagehide closes popup and cancels an in-flight poll only once');
 verify(cancelOptions.length===1 && cancelOptions[0].keepalive===true && cancelOptions[0].body===JSON.stringify({flowId:'fixture-flow'}),'pagehide cancellation is keepalive and pins the flow');
 verify(reloads===beforeHiddenReloads && notices.length===beforeHiddenNotices,'hidden page receives no result callback');
 holdPoll=false; holdPrepare=true; authClosed=false; authCalls.length=0; cancelOptions.length=0;
 const hiddenPrepare=startCatPawRelogin('target/id');
 window.dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true}));
 releasePrepare(); await hiddenPrepare;
 verify(authClosed && authCalls.map(([action])=>action).join(',')==='prepare,cancel' && cancelOptions[0].keepalive,'late reservation never starts the vendor request');
 holdPrepare=false; holdOpen=true; authClosed=false; authCalls.length=0; cancelOptions.length=0;
 const opened=new Promise(resolve=>openStarted=resolve);
 const hiddenOpen=startCatPawRelogin('target/id');
 await opened;
 window.dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true}));
 await hiddenOpen;
 verify(authClosed && authCalls.map(([action])=>action).join(',')==='prepare,open,cancel' && cancelOptions[0].keepalive,'pagehide cancels before the slow vendor request returns');
 releaseOpen();
 holdOpen=false; authClosed=false; authCalls.length=0; cancelOptions.length=0;
 await startCatPawRelogin('target/id');
 window.dispatchEvent(new PageTransitionEvent('pagehide',{persisted:true}));
 verify(authCalls.map(([action])=>action).join(',')==='prepare,open,poll' && cancelOptions.length===0,'restored page permits a fresh flow and completed flow removes its listener');
 authClosed=false; closeDuringPoll=true; authCalls.length=0; authPaths.length=0;
 const beforeOrdinaryClose=reloads;
 await startCatPawBrowserLogin();
 verify(authCalls.map(([action])=>action).join(',')==='prepare,open,poll,cancel' && authPaths.every(p=>p.startsWith('/api/auth/catpaw/login/')),
   'ordinary popup closes via its own scoped cancellation endpoint');
 verify(reloads===beforeOrdinaryClose,'accepted ordinary cancellation does not report a save');
 authClosed=false; closeDuringPoll=false; authCalls.length=0;
 await startCatPawBrowserLogin();
 verify(reloads===beforeOrdinaryClose+1 && migrationNotices.at(-1)?.includes('原记录未恢复'),
   'ordinary success reloads accounts and explains manual migration');
 const nativeAccounts=[];
 window.AllInNative={openCatPawRelogin(id){nativeAccounts.push(id); return true;}};
 authCalls.length=0;
 await startCatPawRelogin('target/id');
 verify(nativeAccounts.length===1 && nativeAccounts[0]==='target/id' && authCalls.length===0,'native action passes only the pinned account to Android');
 node('result').textContent='PASS '+checks;
})().catch(e=>node('result').textContent='FAIL '+e.message);
`;
const harness = `<!doctype html><html lang="zh-CN" class="glass-ui" data-theme="dark"><meta charset="utf-8"><base href="${assetsBase}"><style>${css}</style>
<body class="liquid-glass"><section id="tab-overview" class="active"><div id="overview-main-view" style="width:360px;max-width:100%;margin:0 auto">${card}</div></section>
<pre id="result">WAIT</pre><script>(function(location){${test}${logos}${helpers}${script}${assertions}})({protocol:'https:',hostname:'127.0.0.1'});</script></body></html>`;
process.env.ALLIN_TEST_TMP ||= path.join(root,'build');
const output = dom(harness, 3000, {windowSize:[390,900]});
const result = output.match(/<pre id="result">([^<]+)<\/pre>/)?.[1];
assert(result?.startsWith('PASS '), result || 'Missing browser result');
console.log('Home quota browser regression:', result);
