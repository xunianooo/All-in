'use strict';
const assert=require('node:assert/strict'),fs=require('node:fs'),path=require('node:path');
const {dom}=require('./browser-fixture.cjs');
process.env.ALLIN_TEST_TMP ||= path.resolve(__dirname,'../build');
const source=fs.readFileSync(path.join(__dirname,'../app/src/main/assets/dashboard.html'),'utf8');
const native=fs.readFileSync(path.join(__dirname,'../app/src/main/java/com/gaeul/allin/MainActivity.java'),'utf8');
const head=source.match(/<script>\s*\/\* 主题[\s\S]*?<\/script>/)[0];
const start=source.indexOf("    const THEME_KEY = 'allin_theme';");
const end=source.indexOf('    // ==================== 每日用量热力图',start);
assert(start>0&&end>start);
const theme=source.slice(start,end);
assert(native.includes('PanelThemePage.readAndSeed(getAssets().open("dashboard.html"), isSystemDark())'));
assert(native.includes('return bridgeAllowed() ? panelMotionMode() : "";'));
assert(native.includes('if (migrate && !panelMotionMode().isEmpty()) return true;'));
assert(native.includes('.putString(PREF_PANEL_MOTION_MODE, mode).commit()'));
assert(native.includes('if (view != webView || bridgeDestroyed || !bridgeAllowed() || isFinishing() || isDestroyed()) return;'));
assert(native.includes('window.__allinInitialSystemDark=null;'));
let checks=0;
for(const mode of ['auto','light','dark'])for(const systemDark of [true,false]){
 const expected=mode==='dark'||mode==='auto'&&systemDark;
 const setup=`<script>
 let mode='${mode}',live=false,bars=[],mqListeners=[];
 Object.defineProperty(window,'localStorage',{value:{getItem:()=>mode,setItem:(key,value)=>{mode=value;}}});
 window.matchMedia=()=>({matches:false,addEventListener:(type,fn)=>mqListeners.push(fn),addListener:fn=>mqListeners.push(fn)});
 window.AllInNative={isSystemDark:()=>live,applySystemBars:value=>bars.push(value)};
 window.__allinInitialSystemDark=${systemDark};
 </script>`;
 const exercise=`<script>
 ${theme}
 const check=(ok,label)=>{if(!ok)throw Error(label);};
 try {
  check(document.documentElement.getAttribute('data-theme')==='${expected?'dark':'light'}','first document theme before readiness');
  check(document.documentElement.getAttribute('data-theme-mode')==='${mode}','explicit mode preserved');
  check(bars[0]===${expected},'first system bar request');
  live=${systemDark};window.__allinInitialSystemDark=null;window.__onSystemThemeChanged();
  check(document.documentElement.getAttribute('data-theme')==='${expected?'dark':'light'}','ready reconciliation');
  if(mode==='auto'){
   live=!live;window.__onSystemThemeChanged();
   check(document.documentElement.getAttribute('data-theme')===(live?'dark':'light'),'live system theme update');
   check(document.getElementById('theme-hint').innerText.includes(live?'深色':'浅色'),'hint agrees with actual theme');
   setThemeMode('light');live=true;window.__onSystemThemeChanged();
   check(document.documentElement.getAttribute('data-theme')==='light','manual light cannot be overridden');
   setThemeMode('dark');live=false;window.__onSystemThemeChanged();
   check(document.documentElement.getAttribute('data-theme')==='dark','manual dark cannot be overridden');
   setThemeMode('auto');
   check(document.documentElement.getAttribute('data-theme')==='light','return to auto uses live bridge');
  }else{
   live=!live;window.__onSystemThemeChanged();
   check(document.documentElement.getAttribute('data-theme')==='${expected?'dark':'light'}','system update leaves manual mode alone');
  }
  document.getElementById('result').textContent='PASS';
 }catch(e){document.getElementById('result').textContent='FAIL '+e.message;}
 </script>`;
 const page='<!doctype html><html><head><meta charset="UTF-8">'+setup+head+'</head><body><div id="theme-seg"><button class="seg-btn" data-mode="auto"></button><button class="seg-btn" data-mode="dark"></button><button class="seg-btn" data-mode="light"></button></div><p id="theme-hint"></p><pre id="result">WAIT</pre>'+exercise+'</body></html>';
 const out=dom(page,500);assert.equal(out.match(/id="result"[^>]*>([^<]+)/)?.[1],'PASS',mode+' nativeDark='+systemDark);checks++;
}
// Desktop/browser-only fallback remains available without any native bootstrap.
for(const dark of [true,false]){
 const setup=`<script>Object.defineProperty(window,'localStorage',{value:{getItem:()=>null}});window.matchMedia=()=>({matches:${dark}});</script>`;
 const page='<!doctype html><html><head>'+setup+head+'</head><body><pre id="result">'+(dark?'dark':'light')+'</pre><script>document.getElementById("result").textContent=document.documentElement.getAttribute("data-theme");</script></body></html>';
 assert.equal(dom(page,100).match(/id="result"[^>]*>([^<]+)/)?.[1],dark?'dark':'light');checks++;
}
// Exercise the actual early bootstrap and settings code with independently failing storage operations.
const motionStart=source.indexOf("    const MOTION_KEY = 'allin_motion_mode';",end-4000);
const motionEnd=source.indexOf('    // ==================== 每日用量热力图',motionStart);
assert(motionStart>0&&motionEnd>motionStart);
const motion=source.slice(motionStart,motionEnd);
for(const scenario of ['existing-write-fails','read-fails','read-fails-after-start']){
 const setup=`<script>
 let stored='standard',failRead=${scenario==='read-fails'},failWrite=${scenario==='existing-write-fails'},system=false,systemListener;
 Object.defineProperty(window,'localStorage',{value:{getItem:key=>{if(key==='allin_motion_mode'&&failRead)throw Error('read');return key==='allin_motion_mode'?stored:null;},setItem:(key,value)=>{if(failWrite)throw Error('write');stored=value;}}});
 window.matchMedia=query=>({get matches(){return query.includes('motion')&&system;},addEventListener:(type,fn)=>{if(query.includes('motion'))systemListener=fn;}});
 </script>`;
 const exercise=`<script>${motion}
 try {
 const check=(ok,label)=>{if(!ok)throw Error(label)};
 check(document.documentElement.dataset.motionMode==='${scenario==='read-fails'?'auto':'standard'}','startup mode');
 ${scenario==='read-fails-after-start'?'failRead=true;':''}
 setReducedMotionEnabled(true);
 check(document.documentElement.dataset.motion==='reduced'&&motionModeNow()==='reduced','manual mode after storage error');
 check(document.getElementById('reduced-motion-toggle').checked,'toggle reflects manual choice');
 system=true;systemListener();system=false;systemListener();
 check(document.documentElement.dataset.motion==='reduced'&&motionModeNow()==='reduced','system event overwrote manual choice');
 check(document.getElementById('motion-hint').innerText.includes('已开启'),'manual hint lost');
 ${scenario==='existing-write-fails'?"check(stored==='standard','failed write did not preserve old stored value');":''}
 document.getElementById('result').textContent='PASS';
 }catch(e){document.getElementById('result').textContent='FAIL '+e.message;}</script>`;
 const page='<!doctype html><html><head>'+setup+head+'</head><body><input type="checkbox" id="reduced-motion-toggle"><p id="motion-hint"></p><pre id="result">WAIT</pre>'+exercise+'</body></html>';
 assert.equal(dom(page,500).match(/id="result"[^>]*>([^<]+)/)?.[1],'PASS',scenario);checks++;
}

// Run the first-frame script, post-load legacy migration, and setter with a native store.
for(const [snapshot,legacy,expected,migration,failSave,lateBridge] of [
 ['', 'reduced', 'reduced', true, false],
 ['', 'standard', 'standard', true, false],
 ['', null, 'auto', false, false],
 ['reduced', null, 'reduced', false, false],
 ['standard', 'reduced', 'standard', false, false],
 ['reduced', null, 'reduced', false, true],
 ['reduced', 'standard', 'reduced', false, false, true],
]){
 const setup=`<script>
 let stored=${JSON.stringify(legacy)}, saved=${JSON.stringify(snapshot)}, calls=[], toasts=[], system=false, systemListener;
 let ready=${!lateBridge};
 Object.defineProperty(window,'localStorage',{value:{
  getItem:key=>key==='allin_motion_mode'?stored:null,
  setItem:()=>{throw Error('native panel should not depend on local storage writing');}
 }});
 window.AllInNative={getPanelMotionMode:()=>ready?saved:'',savePanelMotionMode:(mode,migrate)=>{
  calls.push([mode,migrate]);
  if(${failSave})return false;
  if(!migrate||!saved)saved=mode;
  return true;
 }};
 function showToast(message){toasts.push(message);}
 window.matchMedia=query=>({get matches(){return query.includes('motion')&&system;},addEventListener:(type,fn)=>{if(query.includes('motion'))systemListener=fn;}});
 </script>`;
 const exercise=`<script>${motion}
 try {
  const check=(ok,message)=>{if(!ok)throw Error(message);};
  const root=document.documentElement;
  const toggle=document.getElementById('reduced-motion-toggle');
  refreshMotionUI();
  const firstMode='${lateBridge?legacy:expected}';
  check(root.dataset.motionMode===firstMode && toggle.checked===(firstMode==='reduced'),'first frame');
  ready=true;
  window.__restorePanelMotionMode();
  window.__restorePanelMotionMode();
  check(root.dataset.motionMode==='${expected}' && toggle.checked===${expected==='reduced'},'reconcile after the bridge is ready');
  check(calls.length===${migration?1:0},'migrate only one valid legacy choice when native is unset');
  ${migration?`check(saved==='${expected}'&&calls[0][1],'save migrated value');`:''}
  stored=null;
  system=true;systemListener();system=false;systemListener();
  check(root.dataset.motionMode==='${expected}' && toggle.checked===${expected==='reduced'},'storage clearance and system event');
  toggle.checked=${expected!=='reduced'};
  setReducedMotionEnabled(toggle.checked);
  check(calls.length===${migration?2:1}&&!calls[calls.length-1][1],'explicit switch invokes only native save');
  const finalMode='${failSave?expected:expected==='reduced'?'standard':'reduced'}';
  check(saved===finalMode&&root.dataset.motionMode===finalMode&&toggle.checked===(finalMode==='reduced'),'switch reflects saved native choice');
  check(toasts.length===${failSave?1:0},'report native write failure');
  document.getElementById('result').textContent='PASS';
 }catch(e){document.getElementById('result').textContent='FAIL '+e.message;}
 </script>`;
 const page='<!doctype html><html><head>'+setup+head+'</head><body><input type="checkbox" id="reduced-motion-toggle"><p id="motion-hint"></p><pre id="result">WAIT</pre>'+exercise+'</body></html>';
 assert.equal(dom(page,500).match(/id="result"[^>]*>([^<]+)/)?.[1],'PASS',JSON.stringify({snapshot,legacy,failSave}));
 checks++;
}
console.log('Startup theme and motion: '+checks+' browser scenarios passed, including native migration and storage failures.');
