'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const browser = require('./browser-fixture.cjs');
process.env.ALLIN_TEST_TMP ||= path.resolve('build');
const source = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/dashboard.html'), 'utf8');
const css = source.slice(0, source.indexOf('</head>')).match(/<style[^>]*>[\s\S]*?<\/style>/g).join('\n');
const navigation = source.match(/<nav[^>]*id="bottom-nav"[\s\S]*?<\/nav>/)[0];
const script = source.slice(source.indexOf('    function moveNavPill('), source.indexOf("    window.addEventListener('resize', () => moveNavPill"));
function run() {
  const result = document.getElementById('result');
  const assert = (ok, message) => { if (!ok) throw Error(message); };
  const nav = document.getElementById('bottom-nav');
  const buttons = [...nav.querySelectorAll('.tab-btn')];
  const pill = nav.querySelector('#nav-pill');
  const stage = nav.querySelector('.nav-lens-gl');
  const stageAlpha = () => {
    const gl = stage.getContext('webgl');
    let hits = 0;
    for (let y = 0; y < stage.height; y += 8) {
      for (let x = 0; x < stage.width; x += 8) {
        const pixel = new Uint8Array(4);
        gl.readPixels(x, y, 1, 1, gl.RGBA, gl.UNSIGNED_BYTE, pixel);
        if (pixel[3] > 0) hits++;
      }
    }
    return hits;
  };
  const selected = () => buttons.findIndex(button => button.getAttribute('aria-current') === 'page');
  const center = el => { const rect = el.getBoundingClientRect(); return rect.x + rect.width / 2; };
  const event = (type, source, target = source) => buttons[source].dispatchEvent(new PointerEvent(type, {
    bubbles: true, pointerId: 7, isPrimary: true, button: 0, clientX: center(buttons[target]), clientY: 200
  }));
  const click = (index, detail) => buttons[index].dispatchEvent(new MouseEvent('click', {bubbles:true, cancelable:true, detail}));
  let calls = 0;
  window.switchTab = (name, button) => {
    calls++;
    buttons.forEach(item => item.classList.toggle('active', item === button));
    moveNavPill(button);
  };
  try {
    assert(nav.hasAttribute('data-lens-ready'), 'dock did not initialize');
    assert(nav.querySelectorAll('.nav-lens-item').length === 6 && pill.getAttribute('aria-hidden') === 'true', 'decorative layer leaks into accessibility');
    assert(getComputedStyle(nav.querySelector('.nav-lens-icon')).maskImage !== 'none', 'icons missing from lens');
    assert(stage && stage.width > nav.clientWidth && stage.height > nav.clientHeight, 'fixed lens stage was not created');
    const stageWidth = stage.width, stageHeight = stage.height;
    event('pointerdown', 0); advance(12);
    assert(nav.hasAttribute('data-lens-lifted') && stageAlpha() > 0, 'press failed to raise the glass lens');
    event('pointermove', 0, 3); advance(14);
    assert(nav.hasAttribute('data-preview-away') && stageAlpha() > 0, 'drag failed to follow pointer with the raised lens');
    assert(calls === 0 && selected() === 0, 'drag preview navigated prematurely');
    event('pointerup', 0, 3); click(0, 1); advance(66);
    assert(calls === 1 && selected() === 3, 'drag did not navigate exactly once');
    assert(!nav.hasAttribute('data-lens-lifted') && stage.width === stageWidth && stage.height === stageHeight, 'lens did not settle on the fixed stage');
    event('pointerdown', 3); event('pointermove', 3, 5); advance(8);
    event('pointercancel', 3, 5); click(3, 1); advance(66);
    assert(calls === 1 && selected() === 3 && !nav.hasAttribute('data-lens-lifted'), 'gesture cancellation changed tabs');
    const tap = index => {
      event('pointerdown', index);
      event('pointerup', index);
      click(index, 1);
    };
    // A quick tap can release before even one animation frame has run.
    tap(0);
    assert(calls === 2 && selected() === 0, 'tap did not activate its tab immediately');
    const samples = [];
    for (let i = 0; i < 36; i++) {
      advance(1);
      samples.push({lifted: nav.hasAttribute('data-lens-lifted'), alpha: stageAlpha()});
    }
    const inTransit = samples.filter(frame => frame.lifted && frame.alpha > 0);
    assert(inTransit.length >= 3, 'quick tap did not keep the glass lens raised through travel');
    assert(stage.width === stageWidth && stage.height === stageHeight, 'tap rebuilt the fixed lens stage');
    advance(40);
    assert(!nav.hasAttribute('data-lens-lifted') && selected() === 0, 'tapped lens did not land');

    tap(5); advance(5);
    const callsBeforeRetarget = calls;
    tap(1);
    assert(selected() === 1 && nav.hasAttribute('data-lens-lifted'), 'rapid tap lost the in-flight lens or selection');
    advance(66);
    assert(calls === callsBeforeRetarget + 1 && selected() === 1 && !nav.hasAttribute('data-lens-lifted'), 'rapid tap did not land once at the latest destination');
    click(4, 0); advance(6);
    assert(selected() === 4 && nav.hasAttribute('data-lens-lifted'), 'keyboard activation did not use the glass travel motion');
    click(1, 0); advance(66);
    assert(selected() === 1 && !nav.hasAttribute('data-lens-lifted'), 'keyboard click stopped working');

    motion.matches = true; motion.changed();
    tap(2);
    assert(!nav.hasAttribute('data-lens-lifted') && selected() === 2, 'reduced motion tap did not move immediately');
    const callsBeforeDrag = calls;
    event('pointerdown', 2); event('pointermove', 2, 4); advance(10);
    assert(!nav.hasAttribute('data-lens-lifted') && selected() === 2, 'reduced motion still animates');
    event('pointerup', 2, 4); click(2, 1);
    assert(calls === callsBeforeDrag + 1 && selected() === 4, 'reduced motion drag could not navigate');
    result.textContent = 'PASS';
  } catch (err) { result.textContent = 'FAIL ' + err.message; }
}
const setup = `
const motion = {matches:false, addEventListener(type, listener) { this.changed = listener; }};
window.matchMedia = () => motion;
Element.prototype.setPointerCapture = function() {};
let pending = new Map(), identifier = 0, clock = performance.now();
window.requestAnimationFrame = callback => { pending.set(++identifier,callback); return identifier; };
window.cancelAnimationFrame = id => pending.delete(id);
function advance(frames) {
  for (let i = 0; i < frames && pending.size; i++) {
    const queue = [...pending.values()]; pending.clear(); clock += 16;
    queue.forEach(callback => callback(clock));
  }
}
`;
for (const theme of ['light','dark']) {
  const page = `<!doctype html><html class="glass-ui" data-theme="${theme}"><head>${css}<style>#bottom-nav{width:336px}</style></head><body class="liquid-glass">${navigation}<pre id="result">WAIT</pre><script>${setup}${script}(${run.toString()})();</script></body></html>`;
  const outcome = browser.dom(page, 1500).match(/id="result"[^>]*>([^<]*)<\/pre>/)?.[1];
  assert.equal(outcome, 'PASS', theme + ': ' + outcome);
}

const fallbackSetup = setup + `
const nativeGetContext = HTMLCanvasElement.prototype.getContext;
HTMLCanvasElement.prototype.getContext = function(type, ...args) {
  if (type === 'webgl' && this.className === 'nav-lens-gl') return null;
  return nativeGetContext.apply(this, [type, ...args]);
};
`;
const fallbackRun = `function run() {
  const result = document.getElementById('result');
  const assert = (ok, message) => { if (!ok) throw Error(message); };
  const nav = document.getElementById('bottom-nav');
  const button = nav.querySelector('.tab-btn');
  const pill = nav.querySelector('#nav-pill');
  const rest = pill.getBoundingClientRect().width;
  const center = button.getBoundingClientRect().x + button.getBoundingClientRect().width / 2;
  button.dispatchEvent(new PointerEvent('pointerdown', {bubbles:true, pointerId:7, isPrimary:true, button:0, clientX:center, clientY:200}));
  advance(12);
  assert(nav.hasAttribute('data-lens-lifted') && pill.getBoundingClientRect().width > rest * 1.4,
    'DOM lens did not take over when WebGL renderFrame is unavailable');
  result.textContent = 'PASS';
}`;
const fallbackPage = `<!doctype html><html class="glass-ui" data-theme="light"><head>${css}<style>#bottom-nav{width:336px}</style></head><body class="liquid-glass">${navigation}<pre id="result">WAIT</pre><script>${fallbackSetup}${script}(${fallbackRun})();</script></body></html>`;
const fallbackOutcome = browser.dom(fallbackPage, 1500).match(/id="result"[^>]*>([^<]*)<\/pre>/)?.[1];
assert.equal(fallbackOutcome, 'PASS', 'renderFrame false fallback: ' + fallbackOutcome);

const falseFrameScript = script.replace('    dockLens = setupDockLens();', `
    const nativeCompileGlassLensGL = compileGlassLensGL;
    compileGlassLensGL = function(canvas, segMode, hooks) {
      const core = nativeCompileGlassLensGL(canvas, segMode, hooks);
      if (!core) return null;
      const nativeRenderFrame = core.renderFrame;
      core.renderFrame = function() { try { nativeRenderFrame.apply(core, arguments); } catch (_) {} return false; };
      return core;
    };
    dockLens = setupDockLens();`);
const falseFrameRun = `function run() {
  const result = document.getElementById('result');
  const assert = (ok, message) => { if (!ok) throw Error(message); };
  const nav = document.getElementById('bottom-nav');
  const button = nav.querySelector('.tab-btn');
  const pill = nav.querySelector('#nav-pill');
  const stage = nav.querySelector('.nav-lens-gl');
  const rest = pill.getBoundingClientRect().width;
  const center = button.getBoundingClientRect().x + button.getBoundingClientRect().width / 2;
  assert(stage && stage.width > nav.clientWidth, 'fixed GL stage missing');
  button.dispatchEvent(new PointerEvent('pointerdown', {bubbles:true, pointerId:9, isPrimary:true, button:0, clientX:center, clientY:200}));
  advance(12);
  assert(nav.hasAttribute('data-lens-lifted'), 'failed renderFrame lost the raised lens state');
  assert(!nav.hasAttribute('data-lens-gl'), 'failed renderFrame must clear the GL lens flag');
  assert(pill.getBoundingClientRect().width > rest * 1.4, 'DOM lens did not take over on a failed renderFrame');
  result.textContent = 'PASS';
}`;
const falseFramePage = `<!doctype html><html class="glass-ui" data-theme="light"><head>${css}<style>#bottom-nav{width:336px}</style></head><body class="liquid-glass">${navigation}<pre id="result">WAIT</pre><script>${setup}${falseFrameScript}(${falseFrameRun})();</script></body></html>`;
const falseFrameOutcome = browser.dom(falseFramePage, 1500).match(/id="result"[^>]*>([^<]*)<\/pre>/)?.[1];
assert.equal(falseFrameOutcome, 'PASS', 'renderFrame false DOM fallback: ' + falseFrameOutcome);

// 方案 A：弱动效模式（data-motion="reduced"）冷启动不创建 WebGL 画布、隐藏 #nav-pill、0 rAF 帧、支持点按与拖动切 Tab，且支持运行期动态来回切换
const staticDockRun = `function run() {
  const result = document.getElementById('result');
  const assert = (ok, message) => { if (!ok) throw Error(message); };
  const nav = document.getElementById('bottom-nav');
  const buttons = [...nav.querySelectorAll('.tab-btn')];
  const pill = nav.querySelector('#nav-pill');
  const center = el => { const rect = el.getBoundingClientRect(); return rect.x + rect.width / 2; };
  const event = (type, source, target = source) => buttons[source].dispatchEvent(new PointerEvent(type, {
    bubbles: true, pointerId: 11, isPrimary: true, button: 0, clientX: center(buttons[target]), clientY: 200
  }));
  const click = (index, detail) => buttons[index].dispatchEvent(new MouseEvent('click', {bubbles:true, cancelable:true, detail}));
  let calls = 0;
  window.switchTab = (name, button) => {
    calls++;
    buttons.forEach(item => item.classList.toggle('active', item === button));
    moveNavPill(button);
  };
  try {
    assert(nav.querySelector('.nav-lens-gl') === null, 'reduced motion cold boot should not create WebGL canvas');
    assert(!nav.hasAttribute('data-lens-gl'), 'reduced motion must not set data-lens-gl');
    assert(getComputedStyle(pill).display === 'none', 'Option A static dock must hide #nav-pill');
    assert(pending.size === 0, 'reduced motion cold boot must schedule 0 rAF frames');
    // Tap tab 3
    event('pointerdown', 3); event('pointerup', 3); click(3, 1);
    assert(calls === 1 && buttons[3].classList.contains('active'), 'static dock tap failed');
    assert(pending.size === 0 && !nav.hasAttribute('data-lens-lifted'), 'static dock tap must stay 0 rAF and unlifted');
    // Drag 3 -> 5
    event('pointerdown', 3); event('pointermove', 3, 5); event('pointerup', 3, 5); click(3, 1);
    assert(calls === 2 && buttons[5].classList.contains('active'), 'static dock drag failed');
    assert(nav.querySelector('.nav-lens-gl') === null && pending.size === 0, 'static dock drag must not allocate WebGL or rAF');
    // Toggle OFF reduced motion -> WebGL stage restored
    document.documentElement.setAttribute('data-motion', 'standard');
    motion.matches = false; motion.changed();
    assert(nav.querySelector('.nav-lens-gl') !== null, 'exiting reduced motion should restore WebGL stage');
    // Toggle back ON -> WebGL stage disposed cleanly
    document.documentElement.setAttribute('data-motion', 'reduced');
    motion.matches = true; motion.changed();
    assert(nav.querySelector('.nav-lens-gl') === null && !nav.hasAttribute('data-lens-gl'), 're-entering reduced motion should dispose WebGL stage');
    result.textContent = 'PASS';
  } catch (err) { result.textContent = 'FAIL ' + err.message; }
}`;
const staticDockSetup = setup.replace('matches:false', 'matches:true');
for (const theme of ['light', 'dark']) {
  const staticPage = `<!doctype html><html class="glass-ui" data-theme="${theme}" data-motion="reduced"><head>${css}<style>#bottom-nav{width:336px}</style></head><body class="liquid-glass">${navigation}<pre id="result">WAIT</pre><script>${staticDockSetup}${script}(${staticDockRun})();</script></body></html>`;
  const staticOutcome = browser.dom(staticPage, 1500).match(/id="result"[^>]*>([^<]*)<\/pre>/)?.[1];
  assert.equal(staticOutcome, 'PASS', 'static dock (' + theme + '): ' + staticOutcome);
}

// 243：真实 Headless Chromium 端到端链路（<head> 首帧脚本 → localStorage → setReducedMotionEnabled → __notifyMotionChange → Dock 实时销毁/重建 WebGL）
const headBootScript = source.slice(
  source.indexOf('    /* 弱动效模式（含非液态玻璃底栏'),
  source.indexOf('  </script>', source.indexOf('    /* 弱动效模式（含非液态玻璃底栏'))
);
const motionUiScript = source.slice(
  source.indexOf('    const MOTION_KEY ='),
  source.indexOf('    // ==================== 每日用量热力图')
);
const themeCardHtml = source.slice(
  source.indexOf('<div class="card" id="theme-card">'),
  source.indexOf('<!-- 实时模型连通性测试卡片')
);
const realChainRun = `function run() {
  const result = document.getElementById('result');
  const assert = (ok, message) => { if (!ok) throw Error(message); };
  const nav = document.getElementById('bottom-nav');
  const pill = nav.querySelector('#nav-pill');
  const toggle = document.getElementById('reduced-motion-toggle');
  const hint = document.getElementById('motion-hint');
  try {
    refreshMotionUI();
    assert(document.documentElement.getAttribute('data-motion') === 'standard', 'initial data-motion should be standard');
    assert(toggle.checked === false, 'initial toggle should be unchecked');
    assert(nav.querySelector('.nav-lens-gl') !== null, 'initial standard mode should mount WebGL stage');
    assert(window.matchMedia('(prefers-reduced-motion: reduce)').matches === false, 'initial matchMedia proxy should be false');

    // Toggle ON via real setter
    setReducedMotionEnabled(true);
    assert(localStorage.getItem('allin_motion_mode') === 'reduced', 'setter did not persist reduced mode');
    assert(document.documentElement.getAttribute('data-motion') === 'reduced', 'setter did not set data-motion=reduced');
    assert(window.matchMedia('(prefers-reduced-motion: reduce)').matches === true, 'matchMedia proxy did not flip true');
    assert(toggle.checked === true && hint.innerText.includes('已开启'), 'motion UI did not update on enable');
    assert(nav.querySelector('.nav-lens-gl') === null && !nav.hasAttribute('data-lens-gl'), 'setter ON did not dispose Dock WebGL');
    assert(getComputedStyle(pill).display === 'none', 'setter ON did not hide #nav-pill');

    // Toggle OFF via real setter
    setReducedMotionEnabled(false);
    assert(localStorage.getItem('allin_motion_mode') === 'standard', 'setter did not persist standard mode');
    assert(document.documentElement.getAttribute('data-motion') === 'standard', 'setter did not set data-motion=standard');
    assert(window.matchMedia('(prefers-reduced-motion: reduce)').matches === false, 'matchMedia proxy did not flip false');
    assert(toggle.checked === false, 'toggle did not uncheck on disable');
    assert(nav.querySelector('.nav-lens-gl') !== null, 'setter OFF did not restore Dock WebGL stage');
    result.textContent = 'PASS';
  } catch (err) { result.textContent = 'FAIL ' + err.message; }
}`;
const realChainPage = `<!doctype html><html class="glass-ui" data-theme="light"><head>${css}<style>#bottom-nav{width:336px}</style><script>try{localStorage.removeItem('allin_motion_mode');}catch(e){}(function(){var orig=window.matchMedia.bind(window);window.matchMedia=function(q){if(String(q).indexOf('prefers-reduced-transparency')>=0)return {media:q,matches:false,addEventListener:function(){},removeEventListener:function(){}};return orig(q);};})();${headBootScript}</script></head><body class="liquid-glass">${themeCardHtml}${navigation}<pre id="result">WAIT</pre><script>Element.prototype.setPointerCapture=function(){};${motionUiScript}${script}(${realChainRun})();</script></body></html>`;
const realChainOutcome = browser.dom(realChainPage, 1500).match(/id="result"[^>]*>([^<]*)<\/pre>/)?.[1];
assert.equal(realChainOutcome, 'PASS', 'real localStorage/setter chain: ' + realChainOutcome);
const blockedStoragePage = `<!doctype html><html><head><script>
let systemListener; const systemMotion={matches:false,addEventListener:(type,fn)=>systemListener=fn};
window.matchMedia=()=>systemMotion;
Object.defineProperty(Storage.prototype,'setItem',{value(){throw Error('storage blocked')}});
${headBootScript}</script></head><body><input id="reduced-motion-toggle" type="checkbox"><span id="motion-hint"></span><pre id="result">WAIT</pre><script>${motionUiScript}
try {
  setReducedMotionEnabled(true); systemMotion.matches=false; systemListener();
  if(document.documentElement.dataset.motion!=='reduced'||!document.getElementById('reduced-motion-toggle').checked||!document.getElementById('motion-hint').innerText.includes('已开启')) throw Error('manual reduced mode lost');
  setReducedMotionEnabled(false); systemMotion.matches=true; systemListener();
  if(document.documentElement.dataset.motion!=='standard'||document.getElementById('reduced-motion-toggle').checked) throw Error('manual standard mode lost');
  document.getElementById('result').textContent='PASS';
} catch(e) { document.getElementById('result').textContent='FAIL '+e.message; }</script></body></html>`;
assert.equal(browser.dom(blockedStoragePage, 1000).match(/id="result"[^>]*>([^<]*)<\/pre>/)?.[1], 'PASS', 'manual motion with blocked storage');
console.log('Dock lens press, drag, release, cancel, tap, keyboard, reduced motion, DOM fallback, Option A static dock, and real setter chain passed.');
