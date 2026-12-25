'use strict';
// WPS Comate 手工模型清单：逐条改名 / 删除 / 清空，失败时保留输入并提示。
const fs = require('node:fs');
const assert = require('node:assert/strict');
const html = fs.readFileSync('app/src/main/assets/dashboard.html', 'utf8');
const render = html.slice(html.indexOf('    function renderAllModelsTags()'), html.indexOf('    // 标题行：'));
const editor = html.slice(html.indexOf('    /** Comate 模型清单的写操作统一入口'), html.indexOf('    function submitManualToken'));
assert(render.includes('renderComateModelEditor'), 'renderAllModelsTags must route comate to the editor');
assert(editor.includes('postComateModelAction') && editor.includes('deleteComateModel'), 'editor wiring missing');

const page = `<!doctype html><div class="pv-models-box"><div class="pv-models-head"><span id="model-pool-summary-comate"></span></div><div id="models-tags-comate" class="pv-models-tags"></div></div><pre id="result">WAIT</pre><script>
const API_BASE='', PROVIDER_CARD_IDS=['comate'];
let serverModels=['41000207/deepseek/a//public','41000207/deepseek/b//public'];
let appConfig=null, failNext=false;
const calls=[], toasts=[], confirms=[];
window.confirm=(m)=>{confirms.push(String(m));return true};
function showToast(m){toasts.push(String(m))}
function errText(e,f){return e&&e.message?e.message:(typeof e==='string'?e:(f||'未知错误'))}
async function loadConfig(){calls.push({url:'/api/config'});appConfig={providers:[{id:'comate',name:'WPS Comate',models:serverModels.slice(),accounts:[],keys:[]}]}}
async function fetch(url,opts){
  calls.push({url,opts});
  if(failNext){failNext=false;return {ok:false,status:409,json:async()=>({ok:false,error:{message:'模型 ID 已存在'}})}}
  const body=JSON.parse(opts.body);
  if(url==='/api/auth/comate/models'){
    if(body.action==='rename') serverModels=serverModels.map(m=>m===body.model?body.to:m);
    else if(body.action==='delete') serverModels=body.models?serverModels.filter(m=>!body.models.includes(m)):serverModels.filter(m=>m!==body.model);
    else if(body.action==='replace') serverModels=body.models.slice();
    return {ok:true,status:200,json:async()=>({ok:true,count:serverModels.length,models:serverModels})};
  }
  return {ok:true,status:200,json:async()=>({ok:true})};
}
${render}
${editor}
function check(x,m){if(!x)throw Error(m)}
function inputs(){return [...document.querySelectorAll('#models-tags-comate .comate-model-input')]}
function button(text){return [...document.querySelectorAll('#models-tags-comate button')].find(b=>b.textContent===text)}
async function flush(){for(let i=0;i<6;i++)await new Promise(r=>setTimeout(r,0))}
(async()=>{
  await loadConfig(); renderAllModelsTags();
  check(inputs().length===2,'two editable rows');
  check(document.getElementById('model-pool-summary-comate').innerText.includes('共 2 个'),'summary count');
  check(inputs()[0].value==='41000207/deepseek/a//public','original id shown');
  check(document.querySelectorAll('#models-tags-comate .model-tag').length===0,'no read-only tags for comate');

  // 改名
  inputs()[0].value='41000207/deepseek/renamed//public';
  [...document.querySelectorAll('#models-tags-comate .comate-model-row')][0].querySelectorAll('button')[0].click();
  await flush();
  const renameCall=calls.find(c=>c.url==='/api/auth/comate/models'&&JSON.parse(c.opts.body).action==='rename');
  check(renameCall&&JSON.parse(renameCall.opts.body).model==='41000207/deepseek/a//public'&&JSON.parse(renameCall.opts.body).to==='41000207/deepseek/renamed//public','rename payload');
  check(inputs()[0].value==='41000207/deepseek/renamed//public','row re-rendered from server state');
  check(toasts.some(t=>t.includes('已更新')),'rename toast');

  // 改名失败：不刷新、按钮恢复、给出提示
  failNext=true;
  inputs()[0].value='41000207/deepseek/collision//public';
  const saveAgain=[...document.querySelectorAll('#models-tags-comate .comate-model-row')][0].querySelectorAll('button')[0];
  saveAgain.click(); await flush();
  check(inputs()[0].value==='41000207/deepseek/collision//public','failed edit keeps input');
  check(!saveAgain.disabled,'failed edit re-enables save');
  check(toasts.some(t=>t.includes('修改失败')&&t.includes('模型 ID 已存在')),'failure toast');
  await loadConfig(); renderAllModelsTags();

  // 删除单条
  [...document.querySelectorAll('#models-tags-comate .comate-model-row')][1].querySelectorAll('button')[1].click();
  await flush();
  const delCall=calls.filter(c=>c.url==='/api/auth/comate/models').at(-1);
  check(JSON.parse(delCall.opts.body).action==='delete'&&JSON.parse(delCall.opts.body).model==='41000207/deepseek/b//public','delete payload');
  check(confirms.some(c=>c.includes('41000207/deepseek/b//public')),'delete confirmed');
  check(inputs().length===1,'row removed');

  // 清空（replace 空表）
  button('清空清单').click(); await flush();
  const clearCall=calls.filter(c=>c.url==='/api/auth/comate/models').at(-1);
  const clearBody=JSON.parse(clearCall.opts.body);
  check(clearBody.action==='replace'&&Array.isArray(clearBody.models)&&clearBody.models.length===0,'clear payload');
  check(inputs().length===0&&document.getElementById('models-tags-comate').innerText.includes('尚未添加模型'),'empty state');

  // 管理入口能重新载入并聚焦
  await showComateModelManager(); await flush();
  check(typeof showComateModelManager==='function','manager entry exists');
  document.getElementById('result').textContent='PASS';
})().catch(e=>{document.getElementById('result').textContent='FAIL '+e.message});
</script>`;
const out = require('./browser-fixture.cjs').dom(page, 3000);
assert(out.includes('<pre id="result">PASS</pre>'), out.match(/<pre id="result">.*?<\/pre>/)?.[0]);
console.log('Comate model editor DOM: rename/delete/clear/failure PASS');
