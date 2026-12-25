const fs = require('node:fs');
const assert = require('node:assert/strict');
const root = 'app/src/main/';
const assets = root + 'assets/';
const java = root + 'java/com/gaeul/allin/';
const html = fs.readFileSync(assets + 'dashboard.html', 'utf8');
assert.doesNotMatch(html, /card-quirks|checkQuirks|loadQuirks|供应商兼容规则|rulesVersion|\/api\/quirks/);
assert.match(html, /bridge\.checkAppUpdate\(/);
for (const file of ['default_quirks.json', 'quirks_trust.json']) assert(!fs.existsSync(assets + file));
for (const name of fs.readdirSync(java).filter(n => n.endsWith('.java'))) {
  const source = fs.readFileSync(java + name,'utf8');
  assert.doesNotMatch(source,/current-v2\.bin|allin-rules|\/api\/quirks|ProviderQuirks|SignedQuirksStore|QuirksUpdateController|GatewayQuirksBridge|applyRuleHeaders|applyChatRuleHeaders/, name);
}
console.log('Package-only provider policy and app updater PASS');
