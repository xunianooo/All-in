'use strict';
const fs=require('fs'),assert=require('assert');
const {readFunction}=require('./model-selection-fixture.cjs'),browser=require('./browser-fixture.cjs');
const html=fs.readFileSync('app/src/main/assets/dashboard.html','utf8');
const code=readFunction(html,'renderAccountRouting')+'\n'+readFunction(html,'saveAccountRouting');
const page=String.raw`<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1"><div id="settings"></div><pre id="result">WAIT</pre><script>
const API_BASE='',accountRoutingExpanded=new Set(),ACCOUNT_ROUTING_MODES={rotate:'轮流使用',usage:'用量均衡',pace:'到期优先'},providerWrites=new Set(),providerUnknown=new Set(),toasts=[],calls=[];
let deferred=false,pending=[];
let providerWriteRevision=0,fail=0,getFail='',basisKind='recent_tokens',appConfig={providers:[{id:'workbuddy',accountRouting:'rotate'},{id:'openai',accountRouting:'pace'}]};let server=JSON.parse(JSON.stringify(appConfig));
function providerToken(){return 'state-one'}function withProviderToken(o,t){return {...o,expectedStateToken:t}}function acknowledgeProviderToken(){}function showToast(s){toasts.push(s)}function applyProviderView(){}async function loadConfig(){appConfig=JSON.parse(JSON.stringify(server))}
async function fetch(url,options){calls.push({url,options});if(!options){if(deferred)return new Promise((resolve,reject)=>pending.push({resolve,reject}));if(getFail==='network')throw Error('offline');return {ok:getFail!=='http',json:async()=>{if(getFail==='json')throw Error('bad json');return {ok:getFail!=='ok',providerId:getFail==='provider'?'other':'workbuddy',mode:getFail==='mode'?'pace':server.providers[0].accountRouting,basis:basisKind,model:'synthetic-model'}}};}
 const body=JSON.parse(options.body);if(fail===1)return {ok:false,status:500,json:async()=>({ok:false})};if(fail===2)throw Error('synthetic disconnect');if(fail===3)return {ok:false,status:409,json:async()=>({ok:false})};server.providers.find(p=>p.id===body.providerId).accountRouting=body.mode;return {ok:true,status:200,json:async()=>({ok:true,providerId:body.providerId,mode:body.mode,stateToken:'state-two'})};}
${code}
let n=0;function check(v,m){n++;if(!v)throw Error(m)}
(async()=>{
 const root=document.getElementById('settings');renderAccountRouting(root,appConfig.providers[0]);
 const details=root.querySelector('details');check(details.querySelectorAll('button').length===3,'three modes');check(details.textContent.includes('不能保证积分严格等额'),'precision boundary missing');
 getFail='http';details.open=true;await details.ontoggle();check(details.querySelector('[role=status]').textContent.includes('暂不可用'),'initial invalid response stuck loading');
 getFail='';await details._refreshBasis();check(details.textContent.includes('已回退'),'fallback basis not visible');
 basisKind='allowance';await details._refreshBasis();check(details.textContent.includes('新鲜的账号额度比例'),'billing refresh did not update open routing basis');
 details.open=false;const callsBeforeClosedRefresh=calls.length;await details._refreshBasis();check(calls.length===callsBeforeClosedRefresh,'closed routing panel fetched basis unnecessarily');
 details.open=true;
 const rerender=document.createElement('div');renderAccountRouting(rerender,appConfig.providers[0]);check(rerender.querySelector('details').open,'polling closed the routing settings');
 check(rerender.querySelector('[role=status]').textContent.includes('上次依据（刷新中）') && rerender.querySelector('[role=status]').textContent.includes('新鲜的账号额度比例'),'rerender did not label cached basis');
 for(const failure of ['http','ok','provider','mode','network','json']){getFail='';await details._refreshBasis();getFail=failure;await details._refreshBasis();check(details.querySelector('[role=status]').textContent.includes('暂不可用'),'failed refresh retained current basis: '+failure);const box=document.createElement('div');renderAccountRouting(box,appConfig.providers[0]);check(!box.textContent.includes('新鲜的账号额度比例'),'failure retained cached basis: '+failure);}
 getFail='';await details._refreshBasis();const changed=document.createElement('div');renderAccountRouting(changed,{id:'workbuddy',accountRouting:'usage'});check(!changed.textContent.includes('新鲜的账号额度比例'),'old policy basis shown for new policy');
 // Keep the panel connected and release requests in deliberately chosen order.
 details.ontoggle=null;details.open=true;deferred=true;
 const response=(basis,model)=>({ok:true,json:async()=>({ok:true,providerId:'workbuddy',mode:'rotate',basis,model})});
 let old=details._refreshBasis(),newer=details._refreshBasis();
 check(pending.length===2,'two concurrent requests not issued');
 pending[1].resolve(response('allowance','newest'));await newer;
 pending[0].resolve(response('requests','old'));await old;pending=[];
 check(details.isConnected&&details.textContent.includes('newest')&&!details.textContent.includes('old'),'late success overwrote newer DOM');
 old=details._refreshBasis();newer=details._refreshBasis();
 pending[1].resolve(response('allowance','success'));await newer;pending[0].reject(Error('late failure'));await old;pending=[];
 check(details.textContent.includes('success')&&!details.textContent.includes('暂不可用'),'late failure overwrote newer DOM');
 old=details._refreshBasis();details.open=false;pending[0].resolve(response('requests','closed'));await old;pending=[];
 check(!details.textContent.includes('closed'),'closed panel accepted response');
 details.open=true;old=details._refreshBasis();
 root.replaceChildren();renderAccountRouting(root,appConfig.providers[0]);const rebuilt=root.querySelector('details');rebuilt.ontoggle=null;rebuilt.open=true;
 newer=rebuilt._refreshBasis();pending[1].resolve(response('allowance','rebuilt'));await newer;
 pending[0].resolve(response('requests','detached'));await old;pending=[];
 check(rebuilt.isConnected&&rebuilt.textContent.includes('rebuilt')&&!rebuilt.textContent.includes('detached'),'detached panel overwrote rebuilt DOM');
 const cached=document.createElement('div');accountRoutingExpanded.add('workbuddy');renderAccountRouting(cached,appConfig.providers[0]);
 check(cached.textContent.includes('rebuilt')&&!cached.textContent.includes('detached'),'detached response contaminated cache');
 old=rebuilt._refreshBasis();root.replaceChildren();renderAccountRouting(root,appConfig.providers[0]);
 const replacement=root.querySelector('details');replacement.ontoggle=null;replacement.open=true;
 newer=replacement._refreshBasis();pending[1].resolve(response('allowance','replacement'));await newer;
 pending[0].reject(Error('detached failure'));await old;pending=[];
 const afterFailure=document.createElement('div');renderAccountRouting(afterFailure,appConfig.providers[0]);
 check(replacement.textContent.includes('replacement')&&afterFailure.textContent.includes('replacement'),'detached failure cleared replacement cache');
 deferred=false;
 await saveAccountRouting('workbuddy','usage');check(server.providers[0].accountRouting==='usage'&&appConfig.providers[0].accountRouting==='usage','real save did not stick');check(server.providers[1].accountRouting==='pace','other supplier changed');
 const request=JSON.parse(calls.find(x=>x.options).options.body);check(request.expectedStateToken==='state-one'&&request.providerId==='workbuddy','CAS/provider scope missing');
 fail=1;await saveAccountRouting('workbuddy','pace');check(appConfig.providers[0].accountRouting==='usage','failed save published');
 fail=3;await saveAccountRouting('workbuddy','pace');check(appConfig.providers[0].accountRouting==='usage'&&toasts.at(-1).includes('状态已变化'),'conflict not handled');
 fail=2;await saveAccountRouting('workbuddy','pace');check(providerUnknown.has('workbuddy'),'unknown write not fenced');
 const before=calls.length;await saveAccountRouting('workbuddy','rotate');check(calls.length===before,'uncertain account settings overwritten');
 providerUnknown.clear();await saveAccountRouting('workbuddy','<img>');check(calls.length===before,'unknown strategy accepted');
 for(const id of ['workbuddy','workbuddy-ai','zcode','trae-cn','doubao-work','catpaw','deepseek_web','raccoon','loomy','deepseek','siliconflow','openai','anthropic','openrouter','tencent','qoder_cn','cline','codex','antigravity','github-copilot','minimax-code']){const box=document.createElement('div');renderAccountRouting(box,{id});check(box.querySelectorAll('button').length===3,'missing '+id);}
 document.getElementById('result').textContent='PASS '+n;
})().catch(e=>document.getElementById('result').textContent='FAIL '+e.message);
</script>`;
const out=browser.dom(page,4000);assert(/<pre id="result">PASS \d+<\/pre>/.test(out),out.match(/<pre id="result">.*?<\/pre>/)?.[0]);console.log('Account routing DOM: three modes, 20 suppliers, CAS, conflict, write failure, fallback and uncertain-result fence PASS');
