// 全量结构校验：BOM / U+FFFD / 围栏配对 / 表格列数 / 章号连续 / TOC 锚点 / 小节号连续 / 编号唯一性
const fs = require('fs');
const FILE = process.argv[2] || 'D:\\code\\init-code\\docs\\LEARNING.md';
const buf = fs.readFileSync(FILE);
const text = buf.toString('utf8');
const lines = text.split('\n');
const problems = [];

// 1) BOM / U+FFFD
if (buf[0] === 0xEF && buf[1] === 0xBB && buf[2] === 0xBF) problems.push('BOM 存在');
const fffd = (text.match(/\uFFFD/g) || []).length;
if (fffd) problems.push(`U+FFFD x${fffd}`);

// 2) 代码围栏配对
const fences = lines.filter(l => /^```/.test(l)).length;
if (fences % 2) problems.push(`围栏数 ${fences} 为奇数`);

// 3) 表格列数一致（同一表格内连续行）
let inFence = false, tbl = [], tblStart = 0;
function flushTable() {
  if (tbl.length >= 2) {
    const counts = tbl.map(r => r.cells);
    const first = counts[0];
    for (let i = 1; i < counts.length; i++) {
      if (counts[i] !== first) { problems.push(`L${tbl[i].ln} 表格列数 ${counts[i]} != 表头 ${first}`); }
    }
  }
  tbl = [];
}
for (let i = 0; i < lines.length; i++) {
  const l = lines[i];
  if (/^```/.test(l)) { inFence = !inFence; continue; }
  if (inFence) continue;
  if (/^\|/.test(l)) {
    const body = l.replace(/\\\|/g, '\u0001');
    const cells = body.split('|').length - 2;
    tbl.push({ ln: i + 1, cells });
  } else flushTable();
}
flushTable();

// 4) 章号连续
const chapters = [];
for (let i = 0; i < lines.length; i++) {
  const m = lines[i].match(/^## 第 (\d+) 章/);
  if (m) chapters.push({ n: Number(m[1]), ln: i + 1, title: lines[i] });
}
for (let i = 1; i < chapters.length; i++) {
  if (chapters[i].n !== chapters[i - 1].n + 1) {
    problems.push(`章号不连续：L${chapters[i - 1].ln} 第 ${chapters[i - 1].n} 章 → L${chapters[i].ln} 第 ${chapters[i].n} 章`);
  }
}

// 5) TOC 锚点 ↔ 实际标题（GitHub slug：小写；删 ASCII 标点但保留 - 和 _；删全角标点；每个空格逐个换 -）
function slug(t) {
  return t.toLowerCase()
    .replace(/[`~!@#$%^&*()+=[\]{}\\|;:'",.<>/?]/g, '')
    .replace(/[\u3000-\u303F\uFF01-\uFF0F\uFF1A-\uFF20\uFF3B-\uFF40\uFF5B-\uFF65\u2010-\u2015\u2018-\u201F\u2026\u2030-\u205E]/g, '')
    .replace(/ /g, '-');
}
const heads = new Set();
for (const l of lines) {
  const m = l.match(/^(#{1,6}) (.+)$/);
  if (m) heads.add(slug(m[2].trim()));
}
let tocLinks = 0;
for (let i = 0; i < lines.length; i++) {
  const re = /\]\(#([^)]+)\)/g;
  let m;
  while ((m = re.exec(lines[i])) !== null) {
    tocLinks++;
    const a = m[1];
    if (!heads.has(a)) problems.push(`L${i + 1} TOC 锚点未命中：#${a}`);
  }
}

// 6) 小节号连续（每章内 ### N.M）
const secs = [];
for (let i = 0; i < lines.length; i++) {
  const m = lines[i].match(/^### (\d+)\.(\d+)/);
  if (m) secs.push({ ch: Number(m[1]), sub: Number(m[2]), ln: i + 1 });
}
let lastCh = -1, lastSub = 0;
for (const s of secs) {
  if (s.ch !== lastCh) { lastCh = s.ch; lastSub = 0; }
  if (s.sub !== lastSub + 1) problems.push(`L${s.ln} 小节号跳号：${s.ch}.${s.sub}（上一条 ${s.ch}.${lastSub}）`);
  lastSub = s.sub;
}

// 7) 自测题编号唯一
const qNums = [];
let inQuiz = false;
for (let i = 0; i < lines.length; i++) {
  if (/^### 19\.2 自测题/.test(lines[i])) { inQuiz = true; continue; }
  if (/^### 19\.3/.test(lines[i])) { inQuiz = false; break; }
  if (inQuiz) { const m = lines[i].match(/^(\d+)\. /); if (m) qNums.push(Number(m[1])); }
}
const qDup = qNums.filter((n, i) => qNums.indexOf(n) !== i);
if (qDup.length) problems.push(`自测题重复编号：${[...new Set(qDup)].join(',')}`);
const qMissing = [];
for (let i = 1; i <= Math.max(...qNums); i++) if (!qNums.includes(i)) qMissing.push(i);
if (qMissing.length) problems.push(`自测题缺号：${qMissing.join(',')}`);

console.log(`file    : ${FILE}`);
console.log(`bytes   : ${buf.length}`);
console.log(`lines   : ${lines.length}`);
console.log(`first3  : ${buf[0]},${buf[1]},${buf[2]}`);
console.log(`fences  : ${fences} (${fences / 2} 对)`);
console.log(`chapters: ${chapters.length}  (第 ${chapters[0].n} 章 … 第 ${chapters[chapters.length - 1].n} 章)`);
console.log(`sections: ${secs.length}`);
console.log(`tocLinks: ${tocLinks}   headings: ${heads.size}`);
console.log(`quizQ   : ${qNums.length} 题 (1..${Math.max(...qNums)})`);
console.log(`fffd    : ${fffd}`);
console.log('');
if (problems.length) { console.log(`PROBLEMS (${problems.length}):`); problems.forEach(p => console.log('  - ' + p)); process.exitCode = 1; }
else console.log('ALL CHECKS PASSED');
