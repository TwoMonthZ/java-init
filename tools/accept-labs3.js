// 验收 lab-auth / lab-ai / lab-netty（第三个批次）
const http = require('http');

function req(opts, body) {
  return new Promise((resolve) => {
    const r = http.request(opts, (res) => {
      let s = '';
      res.on('data', (c) => s += c);
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body: s }));
    });
    r.on('error', (e) => resolve({ status: -1, headers: {}, body: e.message }));
    r.setTimeout(20000, () => { r.destroy(); resolve({ status: -2, headers: {}, body: 'timeout' }); });
    if (body) r.write(body);
    r.end();
  });
}
function get(path, host, port) {
  return req({ host: host || '127.0.0.1', port: port || 8088, path, method: 'GET', headers: { Accept: 'application/json' } });
}
function post(path, body, headers) {
  const data = JSON.stringify(body || {});
  return req({ host: '127.0.0.1', port: 8088, path, method: 'POST',
    headers: Object.assign({ 'Content-Type': 'application/json; charset=utf-8', 'Content-Length': Buffer.byteLength(data) }, headers || {}) }, data);
}
let pass = 0, fail = 0;
function ok(name, cond, detail) {
  if (cond) { pass++; console.log('PASS  ' + name); }
  else { fail++; console.log('FAIL  ' + name + (detail ? '  <<< ' + String(detail).slice(0, 220) : '')); }
}
function json(r) { try { return JSON.parse(r.body); } catch (e) { return null; } }

(async () => {
  console.log('===== lab-auth (8181) =====');
  let r = await get('/auth/state');
  let j = json(r);
  ok('auth /state 200', r.status === 200, 'status=' + r.status);
  ok('auth /state service=lab-auth', j && j.data && j.data.service === 'lab-auth', j && j.data && j.data.service);
  ok('auth /state 种子计数 6/6/4/21', j && j.data && j.data.userCount === 6 && j.data.orgCount === 6 && j.data.roleCount === 4 && j.data.permCount === 21,
    j && j.data && `${j.data.userCount}/${j.data.orgCount}/${j.data.roleCount}/${j.data.permCount}`);

  r = await post('/auth/login', { username: 'admin', password: 'Admin@2026' });
  j = json(r);
  const token = j && j.data && j.data.token;
  ok('auth 登录 200 且拿到 token', r.status === 200 && !!token, 'status=' + r.status);
  ok('auth 超管 perms 是通配符', j && j.data && j.data.user && Array.isArray(j.data.user.perms) && j.data.user.perms[0] === '*', JSON.stringify(j && j.data && j.data.user && j.data.user.perms));

  r = await get('/auth/users?pageNum=1&pageSize=5', '127.0.0.1', 8088);
  ok('auth 未带 token 被拒 401', r.status === 401, 'status=' + r.status);

  r = await req({ host: '127.0.0.1', port: 8088, path: '/auth/users?pageNum=1&pageSize=5', method: 'GET',
    headers: { Authorization: 'Bearer ' + token } });
  j = json(r);
  ok('auth 带 token 查用户 200', r.status === 200 && j && j.data && j.data.total === 6, 'status=' + r.status + ' total=' + (j && j.data && j.data.total));

  r = await req({ host: '127.0.0.1', port: 8088, path: '/auth/orgs', method: 'GET', headers: { Authorization: 'Bearer ' + token } });
  j = json(r);
  ok('auth 单位扁平接口 6 条且 children 全 null',
    j && Array.isArray(j.data) && j.data.length === 6 && j.data.every((n) => n.children === null),
    j && Array.isArray(j.data) && j.data.length);

  r = await req({ host: '127.0.0.1', port: 8088, path: '/auth/orgs/tree', method: 'GET', headers: { Authorization: 'Bearer ' + token } });
  j = json(r);
  ok('auth 单位树 1 根 4 子', j && Array.isArray(j.data) && j.data.length === 1 && j.data[0].children.length === 4,
    j && Array.isArray(j.data) && j.data.length);

  // 调过树形后再查扁平，验证缓存污染修复
  r = await req({ host: '127.0.0.1', port: 8088, path: '/auth/orgs', method: 'GET', headers: { Authorization: 'Bearer ' + token } });
  j = json(r);
  const withChildren = j && Array.isArray(j.data) ? j.data.filter((n) => n.children !== null).length : -1;
  ok('auth 调过树形后扁平接口仍无 children（缓存污染回归）', withChildren === 0, 'withChildren=' + withChildren);

  console.log('');
  console.log('===== lab-ai (8182) =====');
  r = await get('/ai/state');
  j = json(r);
  ok('ai /state 200', r.status === 200, 'status=' + r.status);
  ok('ai /state provider=mock', j && j.data && j.data.provider === 'mock', j && j.data && j.data.provider);
  const sessionId = 'acc-' + Date.now();
  r = await post('/ai/chat', { sessionId, question: '主数据里有多少个单位和员工？' });
  j = json(r);
  ok('ai chat 200', r.status === 200 && j && j.data, 'status=' + r.status + ' body=' + r.body.slice(0, 160));
  ok('ai chat 调用了工具', j && j.data && j.data.answer && /工具|findOrg|findEmployee|summary/.test(j.data.answer), j && j.data && j.data.answer);
  r = await get('/ai/session?sessionId=' + sessionId);
  j = json(r);
  ok('ai 会话记忆有消息', j && j.data && j.data.messages > 0, j && j.data && j.data.messages);

  console.log('');
  console.log('===== lab-netty (8183 + 9198/9199) =====');
  r = await get('/netty/state');
  j = json(r);
  ok('netty /state 200', r.status === 200, 'status=' + r.status);
  ok('netty 两条 TCP 都在跑', j && j.data && Array.isArray(j.data.servers) && j.data.servers.length === 2 && j.data.servers.every((s) => s.running === true),
    j && j.data && j.data.servers && j.data.servers.map((s) => s.name + ':' + s.running).join(','));
  r = await get('/netty/commands');
  j = json(r);
  ok('netty 6 条命令', j && Array.isArray(j.data) && j.data.length === 6, j && Array.isArray(j.data) && j.data.length);
  r = await post('/netty/probe', { server: 'offloaded', command: 'TIME' });
  j = json(r);
  ok('netty probe offloaded 拿到 TIME', r.status === 200 && j && j.data && /^TIME:/.test(j.data.response), j && j.data && j.data.response);
  r = await post('/netty/probe', { server: 'nope', command: 'TIME' });
  ok('netty 未知 server 报 400', r.status === 400, 'status=' + r.status);
  // 注意：bytebuf 是 POST 接口，用 GET 会 405
  r = await post('/netty/lab/bytebuf', {});
  j = json(r);
  ok('netty ByteBuf 7 步且最终 refCnt=0',
    j && j.data && Array.isArray(j.data.steps) && j.data.steps.length === 7 && j.data.steps[6].refCnt === 0,
    j && j.data && j.data.steps && j.data.steps.length);
  r = await get('/netty/lab/pipeline');
  j = json(r);
  ok('netty 管线两服务各 5 handler',
    j && j.data && Array.isArray(j.data.servers) && j.data.servers.every((s) => s.handlers.length === 5),
    j && j.data && j.data.servers && j.data.servers.map((s) => s.name + ':' + s.handlers.length).join(','));
  r = await post('/netty/lab/latency', { server: 'blocking', command: 'SLOW 300', concurrency: 8 });
  j = json(r);
  ok('netty 延迟实验 blocking 有 explain', r.status === 200 && j && j.data && typeof j.data.explain === 'string', j && j.data && j.data.explain);

  console.log('');
  console.log('---------------------------------------------');
  console.log(`total=${pass + fail} pass=${pass} fail=${fail}`);
  process.exitCode = fail ? 1 : 0;
})();
