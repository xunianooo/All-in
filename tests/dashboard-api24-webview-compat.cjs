'use strict';
// Guardrail: Android 7.0 (API 24) ships with Chrome 53-69 WebView, which does not support
// ES2020 optional chaining (?.), nullish coalescing (??), logical assignment (??=/||=/&&=),
// Array.prototype.at(), String.prototype.replaceAll(), Object.fromEntries(), Promise.allSettled(),
// Element.prototype.replaceChildren(), or Animation.prototype.finished.
const assert = require('assert');
const fs = require('fs');
const path = require('path');

function stripStringsAndComments(code) {
  let out = '';
  let i = 0;
  const n = code.length;
  while (i < n) {
    const ch = code[i];
    const next = i + 1 < n ? code[i + 1] : '';
    if (ch === '/' && next === '/') {
      while (i < n && code[i] !== '\n') i++;
      continue;
    }
    if (ch === '/' && next === '*') {
      i += 2;
      while (i < n && !(code[i] === '*' && code[i + 1] === '/')) {
        if (code[i] === '\n') out += '\n';
        i++;
      }
      i += 2;
      continue;
    }
    if (ch === '\'' || ch === '"') {
      const q = ch;
      out += ' ';
      i++;
      while (i < n) {
        if (code[i] === '\\') { i += 2; continue; }
        if (code[i] === q) { i++; break; }
        if (code[i] === '\n') out += '\n';
        i++;
      }
      continue;
    }
    if (ch === '`') {
      out += ' ';
      i++;
      while (i < n) {
        if (code[i] === '\\') { i += 2; continue; }
        if (code[i] === '$' && code[i + 1] === '{') {
          out += ' ';
          i += 2;
          let depth = 1;
          while (i < n && depth > 0) {
            const c = code[i];
            if (c === '{') { depth++; out += c; i++; }
            else if (c === '}') { depth--; out += depth > 0 ? c : ' '; i++; }
            else if (c === '\'' || c === '"') {
              const q2 = c; out += ' '; i++;
              while (i < n) {
                if (code[i] === '\\') { i += 2; continue; }
                if (code[i] === q2) { i++; break; }
                if (code[i] === '\n') out += '\n';
                i++;
              }
            } else { out += c; i++; }
          }
          continue;
        }
        if (code[i] === '`') { i++; break; }
        if (code[i] === '\n') out += '\n';
        i++;
      }
      continue;
    }
    out += ch;
    i++;
  }
  return out;
}

const html = fs.readFileSync(path.resolve(__dirname, '../app/src/main/assets/dashboard.html'), 'utf8');
const scriptRe = /<script\b[^>]*>([\s\S]*?)<\/script>/gi;
let match, blockIndex = 0;
let sawFinishedPolyfill = false;
let sawFlatMapPolyfill = false;
let sawReplaceChildrenPolyfill = false;

while ((match = scriptRe.exec(html)) !== null) {
  blockIndex++;
  const code = match[1];
  new Function(code);
  if (code.includes("Animation.prototype, 'finished'")) sawFinishedPolyfill = true;
  if (code.includes("Array.prototype, 'flatMap'")) sawFlatMapPolyfill = true;
  if (code.includes('Element.prototype.replaceChildren =')) sawReplaceChildrenPolyfill = true;
  const cleaned = stripStringsAndComments(code);
  const lines = cleaned.split(/\r?\n/);
  const origLines = code.split(/\r?\n/);
  for (let i = 0; i < lines.length; i++) {
    const l = lines[i];
    const orig = (origLines[i] || '').trim();
    assert(!/\?\./.test(l),
      'ES2020 optional chaining (?.) breaks Android 7.0 Chrome 69 WebView in script #' + blockIndex + ' line ' + (i + 1) + ': ' + orig);
    assert(!/\?\?/.test(l),
      'ES2020 nullish coalescing (??) breaks Android 7.0 Chrome 69 WebView in script #' + blockIndex + ' line ' + (i + 1) + ': ' + orig);
    assert(!/(\?\?=|\|\|=|&&=)/.test(l),
      'ES2021 logical assignment breaks Android 7.0 Chrome 69 WebView in script #' + blockIndex + ' line ' + (i + 1) + ': ' + orig);
    assert(!/\.at\s*\(\s*-?\d+\s*\)/.test(l),
      'ES2022 Array.prototype.at() breaks Android 7.0 Chrome 69 WebView in script #' + blockIndex + ' line ' + (i + 1) + ': ' + orig);
    assert(!/\.replaceAll\s*\(/.test(l),
      'ES2021 String.prototype.replaceAll() breaks Android 7.0 Chrome 69 WebView in script #' + blockIndex + ' line ' + (i + 1) + ': ' + orig);
    assert(!/Object\.fromEntries\s*\(/.test(l),
      'ES2019 Object.fromEntries() breaks Android 7.0 Chrome 69 WebView in script #' + blockIndex + ' line ' + (i + 1) + ': ' + orig);
    assert(!/Promise\.allSettled\s*\(/.test(l),
      'ES2020 Promise.allSettled() breaks Android 7.0 Chrome 69 WebView in script #' + blockIndex + ' line ' + (i + 1) + ': ' + orig);
  }
}

assert(blockIndex >= 2, 'Expected dashboard.html script blocks');
assert(sawFinishedPolyfill, 'Expected Animation.prototype.finished polyfill for Chrome < 84');
assert(sawFlatMapPolyfill, 'Expected Array.prototype.flatMap polyfill for Chrome < 69');
assert(sawReplaceChildrenPolyfill, 'Expected Element.prototype.replaceChildren polyfill for Chrome < 86');
console.log('dashboard API 24 / Chrome 69 WebView compatibility guard passed (' + blockIndex + ' script blocks)');
