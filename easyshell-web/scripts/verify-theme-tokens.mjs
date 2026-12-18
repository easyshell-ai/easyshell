// Verify that theme literals come from the workspace palette, brand presets or DESIGN.md.
// Usage (from easyshell-web/): node scripts/verify-theme-tokens.mjs
//   DESIGN_MD_DIRS=/path/to/design-md node scripts/verify-theme-tokens.mjs   # Override the design directory.
import fs from 'node:fs';
import path from 'node:path';

const DESIGN_DIRS = process.env.DESIGN_MD_DIRS ? process.env.DESIGN_MD_DIRS.split(',') : ['/tmp/awesome-design-md/design-md'];

const designHexes = new Set();
for (const dir of DESIGN_DIRS) {
  if (!fs.existsSync(dir)) continue;
  for (const slug of fs.readdirSync(dir)) {
    const f = path.join(dir, slug, 'DESIGN.md');
    if (!fs.existsSync(f)) continue;
    for (const m of fs.readFileSync(f, 'utf8').matchAll(/#[0-9a-fA-F]{6}\b/g)) designHexes.add(m[0].toLowerCase());
  }
}

// EasyShell's paired light/dark ramps adapt the UI UX Pro Max slate dashboard
// palette for dense tables. themeConfig.test.ts verifies contrast on real surfaces.
const workspacePairs = {
  canvas: ['#f5f7f9', '#101720'],
  surface: ['#ffffff', '#17212d'],
  fill: ['#eff3f6', '#1e2b39'],
  strongFill: ['#e3eaf0', '#253344'],
  border: ['#cdd6df', '#405064'],
  divider: ['#dfe6ec', '#2e3c4d'],
  heading: ['#172435', '#ebf1f7'],
  body: ['#3f5064', '#cbd6e2'],
  muted: ['#5c6b7d', '#a3b3c6'],
  link: ['#00645e', '#60d6c2'],
  success: ['#137345', '#64d49b'],
  warning: ['#914b0a', '#ffc477'],
  error: ['#b52232', '#ff9292'],
  info: ['#155bb6', '#86bfff'],
  prohibited: ['#4c2889', '#c0a8dd'],
};
const DERIVED = new Set(Object.values(workspacePairs).flat());

const files = [];
const walk = (p) => {
  for (const e of fs.readdirSync(p, { withFileTypes: true })) {
    const full = path.join(p, e.name);
    if (e.isDirectory()) walk(full);
    else if (/\.(ts|tsx|css)$/.test(e.name) && !/\.test\.(ts|tsx)$/.test(e.name)) files.push(full);
  }
};
for (const g of ['src/theme']) if (fs.existsSync(g)) walk(g);

// Accent presets are user-selectable brand colors, not arbitrary theme literals.
// They are declared once in appearance.ts and validated for contrast at runtime.
if (fs.existsSync('src/theme/appearance.ts')) {
  for (const m of fs.readFileSync('src/theme/appearance.ts', 'utf8').matchAll(/#[0-9a-fA-F]{6}\b/g)) {
    DERIVED.add(m[0].toLowerCase());
  }
}

const ALLOWED = new Set([...designHexes, ...DERIVED]);
const bad = [];
let total = 0;
for (const f of files) {
  for (const m of fs.readFileSync(f, 'utf8').matchAll(/#[0-9a-fA-F]{6}\b/g)) {
    total++;
    if (!ALLOWED.has(m[0].toLowerCase())) bad.push(`${f}: ${m[0]}`);
  }
}

console.log(`DESIGN.md 源值 ${designHexes.size} + 推导值 ${DERIVED.size} = 白名单 ${ALLOWED.size}；扫描 ${files.length} 文件 / ${total} 处 hex`);
if (bad.length) {
  console.error('无来源 hex:\n' + bad.join('\n'));
  process.exit(1);
}
console.log('OK：全部 hex 可溯源');
