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
console.log('Dock lens press, drag, release, cancel, tap, keyboard, reduced motion, and DOM fallback passed.');
