// 端到端验收：经网关打 lab-redis / lab-mq 的核心接口，校验返回结构与关键数字
const http = require('http');

function req(method, path, body) {
  return new Promise((resolve) => {
    const data = body ? JSON.stringify(body) : null;
    const opt = {
      host: '127.0.0.1', port: 8088, path, method,
      headers: { 'Content-Type': 'application/json;charset=UTF-8' },
      timeout: 30000
    };
    if (data) opt.headers['Content-Length'] = Buffer.byteLength(data);
    const r = http.request(opt, (res) => {
      let buf = [];
      res.on('data', (c) => buf.push(c));
      res.on('end', () => {
        const txt = Buffer.concat(buf).toString('utf8');
        let json = null;
        try { json = JSON.parse(txt); } catch (e) { /* not json */ }
        resolve({ status: res.statusCode, json, txt });
      });
    });
    r.on('timeout', () => { r.destroy(); resolve({ status: 0, json: null, txt: 'timeout' }); });
    r.on('error', (e) => resolve({ status: 0, json: null, txt: String(e.message) }));
    if (data) r.write(data);
    r.end();
  });
}

const results = [];
function check(name, cond, detail) {
  results.push({ name, ok: !!cond, detail });
}

(async () => {
  // ---- lab-redis ----
  let r = await req('GET', '/redis/state');
  check('redis /state 200', r.status === 200, `status=${r.status}`);
  check('redis /state code=200 + service=lab-redis',
    r.json && r.json.code === 200 && r.json.data && r.json.data.service === 'lab-redis',
    r.json ? `service=${r.json.data && r.json.data.service}` : r.txt.slice(0, 120));
  const redisInfo = r.json && r.json.data;

  r = await req('GET', '/redis/lab/key-design?userId=1001');
  const kd = r.json && r.json.data;
  const plans = kd ? [kd.badDesign, kd.noHashTag, kd.goodDesign] : [];
  check('redis key-design 三方案', plans.length === 3 && plans.every(p => p && p.name && p.sampleKeys),
    kd ? `keys=${Object.keys(kd).join(',')}` : r.txt.slice(0, 120));
  check('redis key-design 正例 key 含 {1001}',
    plans[2] && plans[2].sampleKeys && plans[2].sampleKeys.some(k => k.indexOf('{1001}') >= 0),
    plans[2] ? plans[2].sampleKeys.join(' | ') : '');
  check('redis key-design SCAN 命中数 > 0', kd && kd.scanDemo && kd.scanDemo.matched > 0,
    kd && kd.scanDemo ? `matched=${kd.scanDemo.matched}` : '');

  r = await req('POST', '/redis/lab/lua/compare', { initialStock: 100, concurrency: 8, rounds: 200 });
  const lua = r.json && r.json.data;
  check('redis Lua 对照有非原子与 Lua 两组', lua && lua.nonAtomic && lua.lua,
    lua ? Object.keys(lua).join(',') : r.txt.slice(0, 120));
  check('redis Lua 版不超卖（stockLeft>=0）', lua && lua.lua && lua.lua.stockLeft >= 0,
    lua && lua.lua ? `stockLeft=${lua.lua.stockLeft} sold=${lua.lua.sold}` : '');
  check('redis 非原子版超卖（stockLeft<0 或 oversold=true）',
    lua && lua.nonAtomic && (lua.nonAtomic.stockLeft < 0 || lua.nonAtomic.oversold === true),
    lua && lua.nonAtomic ? `stockLeft=${lua.nonAtomic.stockLeft} oversold=${lua.nonAtomic.oversold}` : '');

  r = await req('POST', '/redis/lab/pipeline', { count: 300, batchSize: 100 });
  const pipe = r.json && r.json.data;
  check('redis pipeline 三种方式耗时齐全',
    pipe && pipe.oneByOneMs >= 0 && pipe.pipelineMs >= 0 && pipe.mgetReadMs >= 0,
    pipe ? `1by1=${pipe.oneByOneMs} pipe=${pipe.pipelineMs} mget=${pipe.mgetReadMs}` : r.txt.slice(0, 120));

  r = await req('POST', '/redis/lab/pipeline/error-isolation');
  const iso = r.json && r.json.data;
  check('redis pipeline error-isolation 返回 200 且有 gotcha', r.status === 200 && iso && !!iso.gotcha,
    r.status === 200 && iso ? `exceptionThrown=${!!iso.exceptionThrown} good1=${iso.good1Written} good2=${iso.good2Written}` : r.txt.slice(0, 160));
  check('redis 错误隔离证明前后 SET 都成功', iso && iso.good1Written === true && iso.good2Written === true,
    iso ? `good1=${iso.good1Written} good2=${iso.good2Written}` : '');

  r = await req('POST', '/redis/lab/delay/submit', { taskId: 'accept-e2e', delayMs: 700 });
  check('redis 延迟任务提交成功', r.status === 200 && r.json && r.json.code === 200, `status=${r.status}`);
  await new Promise(s => setTimeout(s, 1600));
  r = await req('GET', '/redis/lab/delay/state');
  const dq = r.json && r.json.data;
  check('redis 延迟任务到点后被消费',
    dq && Array.isArray(dq.recentFired) && dq.recentFired.some(x => String(x.taskId || x).indexOf('accept-e2e') >= 0),
    dq ? `recentFired=${(dq.recentFired || []).length} queueSize=${dq.queueSize}` : r.txt.slice(0, 120));

  // ---- lab-mq ----
  r = await req('GET', '/mq/state');
  check('mq /state 200', r.status === 200, `status=${r.status}`);
  const mqState = r.json && r.json.data;
  check('mq /state service=lab-mq', mqState && mqState.service === 'lab-mq',
    mqState ? `service=${mqState.service}` : r.txt.slice(0, 120));

  r = await req('POST', '/mq/stream/produce', { count: 3, payload: 'accept' });
  check('mq 生产 3 条消息 200', r.status === 200 && r.json && r.json.code === 200, `status=${r.status}`);
  const produced = r.json && r.json.data;

  r = await req('GET', '/mq/stream/list?count=10');
  check('mq 消息列表非空', r.status === 200 && r.json && r.json.data, `status=${r.status}`);
  const list = r.json && r.json.data;
  const items = Array.isArray(list) ? list : (list && (list.messages || list.rows)) || [];
  check('mq 列表里至少有 1 条', items.length >= 1, `items=${items.length}`);

  r = await req('POST', '/mq/group/init', {});
  check('mq 消费组初始化 200 或已存在', r.status === 200, `status=${r.status} msg=${r.json && r.json.msg}`);

  r = await req('POST', '/mq/group/consume', { count: 2, consumer: 'accept-c1' });
  const consumed = r.json && r.json.data;
  check('mq 消费组读到消息', r.status === 200 && consumed, `status=${r.status}`);

  r = await req('GET', '/mq/group/pending');
  const pend = r.json && r.json.data;
  check('mq PENDING 可查', r.status === 200 && pend !== null && pend !== undefined, `status=${r.status}`);

  r = await req('POST', '/mq/lab/idempotent', { bizId: 'accept-idem', payload: 'x' });
  check('mq 幂等实验 200', r.status === 200 && r.json && r.json.code === 200, `status=${r.status}`);
  const idem = r.json && r.json.data;

  r = await req('POST', '/mq/lab/delay/submit', { taskId: 'mq-accept', delayMs: 600 });
  check('mq 延迟任务提交 200', r.status === 200 && r.json && r.json.code === 200, `status=${r.status}`);
  await new Promise(s => setTimeout(s, 2000));
  r = await req('GET', '/mq/lab/delay/state');
  const mqDelay = r.json && r.json.data;
  check('mq 延迟任务状态可查', r.status === 200 && mqDelay, `status=${r.status}`);

  // ---- 汇总 ----
  const pass = results.filter(x => x.ok).length;
  const fail = results.length - pass;
  console.log('---------------------------------------------');
  results.forEach((x) => {
    console.log(`${x.ok ? 'PASS' : 'FAIL'}  ${x.name}${x.ok ? '' : '   <<< ' + x.detail}`);
  });
  console.log('---------------------------------------------');
  console.log(`total=${results.length} pass=${pass} fail=${fail}`);
  process.exitCode = fail ? 1 : 0;
})();
