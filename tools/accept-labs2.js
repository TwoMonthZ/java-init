// 第二批验收：lab-distributed / lab-web / lab-spring / lab-ops 经网关
const http = require('http');

function req(method, path, body, timeoutMs) {
  return new Promise((resolve) => {
    const data = body ? JSON.stringify(body) : null;
    const opt = {
      host: '127.0.0.1', port: 8088, path, method,
      headers: { 'Content-Type': 'application/json;charset=UTF-8' },
      timeout: timeoutMs || 60000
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
function check(name, cond, detail) { results.push({ name, ok: !!cond, detail }); }

(async () => {
  // ================= lab-distributed =================
  let r = await req('GET', '/dist/state');
  check('dist /state 200', r.status === 200, `status=${r.status}`);
  const dst = r.json && r.json.data;
  check('dist /state service=lab-distributed', dst && dst.service === 'lab-distributed',
    dst ? `service=${dst.service}` : r.txt.slice(0, 120));

  r = await req('POST', '/dist/lab/idempotent', { bizId: 'acc-1', amount: 100 });
  check('dist 幂等实验 200', r.status === 200 && r.json && r.json.code === 200,
    `status=${r.status} msg=${r.json && r.json.msg} body=${r.txt.slice(0, 200)}`);

  r = await req('POST', '/dist/lab/lease', {});
  check('dist 租约实验 200', r.status === 200 && r.json && r.json.code === 200,
    `status=${r.status} msg=${r.json && r.json.msg} body=${r.txt.slice(0, 200)}`);
  const lease = r.json && r.json.data;
  check('dist 租约带 fencing token', lease && JSON.stringify(lease).indexOf('fencing') >= 0,
    lease ? JSON.stringify(lease).slice(0, 260) : '');

  r = await req('POST', '/dist/lab/retry', {});
  check('dist 重试实验 200', r.status === 200 && r.json && r.json.code === 200,
    `status=${r.status} body=${r.txt.slice(0, 200)}`);
  const retry = r.json && r.json.data;
  check('dist 重试给出三种策略对照', retry && JSON.stringify(retry).indexOf('backoff') >= 0,
    retry ? JSON.stringify(retry).slice(0, 300) : '');

  r = await req('GET', '/dist/lab/discovery/services');
  check('dist 服务发现 200', r.status === 200 && r.json && r.json.code === 200,
    `status=${r.status} body=${r.txt.slice(0, 200)}`);

  r = await req('POST', '/dist/lab/id', { count: 10 });
  check('dist 雪花 ID 200', r.status === 200 && r.json && r.json.code === 200,
    `status=${r.status} body=${r.txt.slice(0, 200)}`);

  // ================= lab-web =================
  r = await req('GET', '/web/state');
  check('web /state 200', r.status === 200, `status=${r.status}`);
  const wst = r.json && r.json.data;
  check('web /state service=lab-web', wst && wst.service === 'lab-web',
    wst ? `service=${wst.service}` : r.txt.slice(0, 120));

  r = await req('POST', '/web/lab/keepalive', { requests: 5 });
  check('web Keep-Alive 实验 200', r.status === 200 && r.json && r.json.code === 200,
    `status=${r.status} body=${r.txt.slice(0, 200)}`);

  r = await req('POST', '/web/lab/timeout', { level: 'all' });
  check('web 超时链路 200', r.status === 200 && r.json && r.json.code === 200,
    `status=${r.status} body=${r.txt.slice(0, 200)}`);

  r = await req('POST', '/web/lab/concurrency', {});
  check('web 线程池实验 200', r.status === 200 && r.json && r.json.code === 200,
    `status=${r.status} body=${r.txt.slice(0, 200)}`);

  // SSE：自己建一个原生 http 请求读首字节
  const sse = await new Promise((resolve) => {
    const opts = { host: '127.0.0.1', port: 8088, path: '/web/lab/sse/acc-sse?count=3&intervalMs=200', method: 'GET', timeout: 30000 };
    const rq = http.request(opts, (res) => {
      let chunks = [];
      let firstByteAt = 0;
      const t0 = Date.now();
      res.on('data', (c) => {
        if (!firstByteAt) firstByteAt = Date.now() - t0;
        chunks.push(c);
        const all = Buffer.concat(chunks).toString('utf8');
        if (all.split('\n\n').filter(x => x.trim()).length >= 3) { rq.destroy(); resolve({ ok: true, ct: res.headers['content-type'], firstByteAt, sample: all.slice(0, 260) }); }
      });
      res.on('end', () => resolve({ ok: true, ct: res.headers['content-type'], firstByteAt, sample: Buffer.concat(chunks).toString('utf8').slice(0, 260) }));
      res.on('error', () => resolve({ ok: false, ct: res.headers['content-type'], firstByteAt, sample: 'res error' }));
    });
    rq.on('error', (e) => resolve({ ok: false, ct: '', firstByteAt: 0, sample: String(e.message) }));
    rq.on('timeout', () => { rq.destroy(); resolve({ ok: false, ct: '', firstByteAt: 0, sample: 'timeout' }); });
    rq.end();
  });
  check('web SSE 返回 text/event-stream', String(sse.ct || '').indexOf('text/event-stream') >= 0, `ct=${sse.ct}`);
  check('web SSE 有 data: 帧', sse.ok && String(sse.sample).indexOf('data:') >= 0, `firstByte=${sse.firstByteAt}ms sample=${String(sse.sample).slice(0, 120)}`);
  check('web SSE 首字节够快（<5s）', sse.ok && sse.firstByteAt >= 0 && sse.firstByteAt < 5000, `firstByte=${sse.firstByteAt}ms`);

  // ================= lab-spring =================
  r = await req('GET', '/spring/state');
  check('spring /state 200', r.status === 200, `status=${r.status}`);
  const sst = r.json && r.json.data;
  check('spring /state service=lab-spring', sst && sst.service === 'lab-spring',
    sst ? `service=${sst.service}` : r.txt.slice(0, 120));

  r = await req('GET', '/spring/lab/lifecycle');
  const life = r.json && r.json.data;
  check('spring 生命周期 200 且含多步', r.status === 200 && life, `status=${r.status}`);
  check('spring 生命周期含 BeanPostProcessor 夹层',
    life && JSON.stringify(life).indexOf('BeanPostProcessor') >= 0,
    life ? JSON.stringify(life).slice(0, 320) : '');

  r = await req('GET', '/spring/lab/di');
  const di = r.json && r.json.data;
  check('spring DI 实验 200', r.status === 200 && di, `status=${r.status}`);
  check('spring DI 演示 NoUniqueBeanDefinitionException',
    di && JSON.stringify(di).indexOf('NoUniqueBeanDefinition') >= 0,
    di ? JSON.stringify(di).slice(0, 320) : '');

  r = await req('GET', '/spring/lab/autoconfig');
  check('spring 自动装配 200', r.status === 200 && r.json && r.json.code === 200, `status=${r.status}`);

  r = await req('GET', '/spring/lab/patterns');
  check('spring 设计模式 200', r.status === 200 && r.json && r.json.code === 200, `status=${r.status}`);

  r = await req('POST', '/spring/lab/aop', {});
  const aop = r.json && r.json.data;
  check('spring AOP 200', r.status === 200 && aop, `status=${r.status}`);
  check('spring AOP 暴露 CGLIB 代理类名',
    aop && JSON.stringify(aop).indexOf('EnhancerBySpringCGLIB') >= 0,
    aop ? JSON.stringify(aop).slice(0, 320) : '');

  r = await req('GET', '/spring/lab/tx');
  const tx = r.json && r.json.data;
  check('spring 事务实验 200', r.status === 200 && tx, `status=${r.status}`);
  check('spring 事务有六种失效场景',
    tx && JSON.stringify(tx).split('rolled').length - 1 >= 6,
    tx ? `rolledCount=${JSON.stringify(tx).split('rolled').length - 1}` : '');

  // ================= lab-ops =================
  r = await req('GET', '/ops/state');
  check('ops /state 200', r.status === 200, `status=${r.status}`);
  const ost = r.json && r.json.data;
  check('ops /state service=lab-ops', ost && ost.service === 'lab-ops',
    ost ? `service=${ost.service}` : r.txt.slice(0, 120));

  r = await req('GET', '/ops/metrics');
  check('ops 指标 200', r.status === 200 && r.json && r.json.code === 200, `status=${r.status}`);

  r = await req('GET', '/ops/metrics/prometheus');
  const prom = r.txt || '';
  check('ops Prometheus 输出 200', r.status === 200, `status=${r.status}`);
  check('ops Prometheus 有 # HELP 与 # TYPE', prom.indexOf('# HELP') >= 0 && prom.indexOf('# TYPE') >= 0,
    prom.slice(0, 200));
  check('ops Prometheus 有 http_requests_total 序列', prom.indexOf('http_requests_total') >= 0, '');

  r = await req('POST', '/ops/trace/demo?depth=3');
  const tr = r.json && r.json.data;
  check('ops 链路追踪 200', r.status === 200 && tr, `status=${r.status}`);
  check('ops 链路有毫秒耗时（不是 0）',
    tr && /\d+ms|\b\d{2,}\b/.test(JSON.stringify(tr)), tr ? JSON.stringify(tr).slice(0, 300) : '');

  r = await req('GET', '/ops/health/live');
  check('ops liveness 200', r.status === 200, `status=${r.status} body=${r.txt.slice(0, 160)}`);
  r = await req('GET', '/ops/health/ready');
  check('ops readiness 200/503 均可', r.status === 200 || r.status === 503, `status=${r.status}`);

  r = await req('GET', '/ops/runtime');
  check('ops 运行时信息 200', r.status === 200 && r.json && r.json.code === 200, `status=${r.status}`);
  r = await req('GET', '/ops/runtime/threads');
  check('ops 线程信息 200', r.status === 200 && r.json && r.json.code === 200, `status=${r.status}`);

  r = await req('GET', '/ops/deploy/scripts/evil.sh');
  check('ops 目录穿越被拒（非 200 或明确拒绝）', r.status !== 200 || (r.json && r.json.code !== 200),
    `status=${r.status} body=${r.txt.slice(0, 160)}`);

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
