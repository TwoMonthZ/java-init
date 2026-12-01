// 最终全量验收：13 个服务的对外入口 + 10 个页面 + 首页状态探测
const http = require('http');

function req(path, method, body, headers) {
  return new Promise((resolve) => {
    const r = http.request({ host: '127.0.0.1', port: 8088, path, method: method || 'GET',
      headers: headers || {} }, (res) => {
      let s = ''; res.on('data', (c) => s += c);
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body: s }));
    });
    r.on('error', (e) => resolve({ status: -1, headers: {}, body: e.message }));
    r.setTimeout(25000, () => { r.destroy(); resolve({ status: -2, headers: {}, body: 'timeout' }); });
    if (body) r.write(body);
    r.end();
  });
}
function getNoRedirect(path) {
  return new Promise((resolve) => {
    const r = http.request({ host: '127.0.0.1', port: 8088, path, method: 'GET' }, (res) => {
      res.resume();
      res.on('end', () => resolve({ status: res.statusCode, location: res.headers.location }));
    });
    r.on('error', (e) => resolve({ status: -1, location: e.message }));
    r.end();
  });
}
let pass = 0, fail = 0;
function ok(name, cond, detail) {
  if (cond) { pass++; console.log('PASS  ' + name); }
  else { fail++; console.log('FAIL  ' + name + (detail ? '  <<< ' + String(detail).slice(0, 200) : '')); }
}
function json(r) { try { return JSON.parse(r.body); } catch (e) { return null; } }

(async () => {
  console.log('===== A. 短路径 302 =====');
  const shorts = [['/', '/home.html'], ['/demo', '/index.html'], ['/rbac', '/rbac.html'],
    ['/netty', '/netty.html'], ['/redis', '/redis.html'], ['/mq', '/mq.html'],
    ['/dist', '/dist.html'], ['/web', '/web.html'], ['/spring', '/spring.html'],
    ['/ops', '/ops.html'], ['/home', '/home.html']];
  for (const [from, to] of shorts) {
    const r = await getNoRedirect(from);
    ok(`${from} -> ${to}`, r.status === 302 && r.location === to, `${r.status} ${r.location}`);
  }
  {
    const r = await getNoRedirect('/nope');
    ok('/nope -> 404（白名单）', r.status === 404, r.status);
  }

  console.log('');
  console.log('===== B. 10 个页面都能打开 =====');
  for (const p of ['/home.html', '/index.html', '/rbac.html', '/netty.html', '/redis.html',
    '/mq.html', '/dist.html', '/web.html', '/spring.html', '/ops.html']) {
    const r = await req(p);
    ok(`${p} 200 (${r.body.length}B)`, r.status === 200 && r.body.length > 5000, r.status + ' ' + r.body.length);
  }

  console.log('');
  console.log('===== C. 首页探测到的 12 个模块状态接口 =====');
  const probes = [
    // 首页对网关自己的探测走 /home.html：/ 是 302，http 客户端会原样拿到 302
    ['platform-gateway', '/home.html', (j) => true],
    ['app-yqt', '/demo/api/state', (j) => !!j],
    ['app-masterdata', '/api/masterdata/orgs', (j) => Array.isArray(j) || Array.isArray(j.data)],
    ['lab-auth', '/auth/state', (j) => j.data.service === 'lab-auth'],
    ['lab-ai', '/ai/state', (j) => j.data.provider],
    ['lab-netty', '/netty/state', (j) => j.data.servers.length === 2],
    ['lab-redis', '/redis/state', (j) => j.data.service === 'lab-redis'],
    ['lab-mq', '/mq/state', (j) => j.data.service === 'lab-mq'],
    ['lab-distributed', '/dist/state', (j) => j.data.service === 'lab-distributed'],
    ['lab-web', '/web/state', (j) => j.data.service === 'lab-web'],
    ['lab-spring', '/spring/state', (j) => j.data.service === 'lab-spring'],
    ['lab-ops', '/ops/state', (j) => j.data.service === 'lab-ops'],
  ];
  for (const [name, path, check] of probes) {
    const r = await req(path);
    const j = json(r);
    // platform-gateway 探的是 HTML 页面，没有 JSON 体，所以只校验状态码
    const isHtml = path.endsWith('.html');
    ok(`${name} ${path}`, r.status === 200 && (isHtml ? r.body.length > 5000 : (j && check(j))),
      r.status + ' ' + r.body.slice(0, 90));
  }

  console.log('');
  console.log('===== D. 裸 TCP 三条协议（netty 独有） =====');
  const net = require('net');
  for (const port of [9199, 9198]) {
    const lines = await new Promise((resolve) => {
      const s = net.connect(port, '127.0.0.1');
      const got = [];
      s.setEncoding('utf8');
      s.on('data', (d) => d.split('\r\n').forEach((l) => { if (l) got.push(l); }));
      s.on('connect', () => s.write('PING\r\nWHO\r\n'));
      s.on('error', () => resolve(['ERR']));
      setTimeout(() => { s.destroy(); resolve(got); }, 3500);
    });
    ok(`${port} WELCOME + PONG + WHO`,
      lines[0] && lines[0].startsWith('WELCOME') && lines.includes('PONG') && lines.some((l) => /^WHO:\d+$/.test(l)),
      JSON.stringify(lines.slice(0, 4)));
  }

  console.log('');
  console.log('---------------------------------------------');
  console.log(`total=${pass + fail} pass=${pass} fail=${fail}`);
  process.exitCode = fail ? 1 : 0;
})();
