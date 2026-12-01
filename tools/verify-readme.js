// README 专用校验（章号是中文数字「一、二、」，所以不能用 LEARNING 的阿拉伯数字规则）
const fs = require('fs');
const FILE = process.argv[2] || 'D:\\code\\init-code\\README.md';
const buf = fs.readFileSync(FILE);
const text = buf.toString('utf8');
const lines = text.split('\n');
const problems = [];

if (buf[0] === 0xEF && buf[1] === 0xBB && buf[2] === 0xBF) problems.push('BOM 存在');
const fffd = (text.match(/\uFFFD/g) || []).length;
if (fffd) problems.push(`U+FFFD x${fffd}`);
const fences = lines.filter(l => /^```/.test(l)).length;
if (fences % 2) problems.push(`围栏数 ${fences} 为奇数`);

// 表格列数
let inFence = false, tbl = [];
function flush() {
  if (tbl.length >= 2) {
    const first = tbl[0].cells;
    for (let i = 1; i < tbl.length; i++) if (tbl[i].cells !== first) problems.push(`L${tbl[i].ln} 表格列数 ${tbl[i].cells} != 表头 ${first}`);
  }
  tbl = [];
}
for (let i = 0; i < lines.length; i++) {
  const l = lines[i];
  if (/^```/.test(l)) { inFence = !inFence; continue; }
  if (inFence) continue;
  if (/^\|/.test(l)) tbl.push({ ln: i + 1, cells: l.replace(/\\\|/g, '\u0001').split('|').length - 2 });
  else flush();
}
flush();

// 中文数字章号连续性
const CN = ['一','二','三','四','五','六','七','八','九','十','十一','十二'];
const chs = [];
for (let i = 0; i < lines.length; i++) {
  const m = lines[i].match(/^## ([一二三四五六七八九十]+)、/);
  if (m) chs.push({ cn: m[1], ln: i + 1 });
}
for (let i = 0; i < chs.length; i++) {
  if (chs[i].cn !== CN[i]) problems.push(`L${chs[i].ln} 章号应为「${CN[i]}、」实际「${chs[i].cn}、」`);
}

// 内部锚点（README 里若有 [xx](#yy)）
const heads = new Set();
function slug(t) {
  return t.toLowerCase()
    .replace(/[`~!@#$%^&*()+=[\]{}\\|;:'",.<>/?]/g, '')
    .replace(/[\u3000-\u303F\uFF01-\uFF0F\uFF1A-\uFF20\uFF3B-\uFF40\uFF5B-\uFF65\u2010-\u2015\u2018-\u201F\u2026\u2030-\u205E]/g, '')
    .replace(/ /g, '-');
}
for (const l of lines) { const m = l.match(/^(#{1,6}) (.+)$/); if (m) heads.add(slug(m[2].trim())); }
for (let i = 0; i < lines.length; i++) {
  const re = /\]\(#([^)]+)\)/g; let m;
  while ((m = re.exec(lines[i])) !== null) if (!heads.has(m[1])) problems.push(`L${i + 1} 锚点未命中：#${m[1]}`);
}

// 相对链接存在性
for (let i = 0; i < lines.length; i++) {
  const re = /\]\(([^)#][^)]*)\)/g; let m;
  while ((m = re.exec(lines[i])) !== null) {
    const target = m[1];
    if (/^(https?:|mailto:)/.test(target)) continue;
    const p = require('path').resolve(require('path').dirname(FILE), target);
    if (!fs.existsSync(p)) problems.push(`L${i + 1} 相对链接不存在：${target}`);
  }
}

console.log(`file    : ${FILE}`);
console.log(`bytes   : ${buf.length}`);
console.log(`lines   : ${lines.length}`);
console.log(`first3  : ${buf[0]},${buf[1]},${buf[2]}`);
console.log(`fences  : ${fences} (${fences / 2} 对)`);
console.log(`chapters: ${chs.length}  (${chs.map(c => c.cn).join('、')})`);
console.log(`fffd    : ${fffd}`);
console.log('');
if (problems.length) { console.log(`PROBLEMS (${problems.length}):`); problems.forEach(p => console.log('  - ' + p)); process.exitCode = 1; }
else console.log('ALL CHECKS PASSED');
