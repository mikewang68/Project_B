// Local contract replay only. No user credentials or configured database.
import assert from 'node:assert/strict';
import { createServer, request } from 'node:http';
import { once } from 'node:events';
import { randomUUID } from 'node:crypto';
import { mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { resolve, join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { templates, createTask, tasks } from '../src/process/routes.ts';
import { progress } from '../src/process/workflow.ts';
import { operations, samples } from '../src/process/actions.ts';
const { start } = await import(pathToFileURL(resolve(process.argv[2], 'server.mjs')).href);
const dir = mkdtempSync(join(tmpdir(), 's1-ehms-'));
const key = randomUUID(),
  token = randomUUID(),
  cookie = 'SESSION=' + randomUUID(),
  csrf = randomUUID();
const areaCode = 'UNASSIGNED',
  assetCode = 'CRANE-01',
  project = 'SIM_EHM',
  host = 'joint.invalid';
const stamp = (offset = 0) => new Date(Date.now() + offset).toISOString();
let mode = 'UNKNOWN',
  report,
  notice,
  receivedAt,
  submissions = 0;
const stub = createServer(async (req, res) => {
  const u = new URL(req.url, 'http://localhost');
  const reply = (v, status = 200) => {
    res.writeHead(status, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify(v));
  };
  assert.equal(req.headers.cookie, cookie);
  assert.equal(req.headers['x-project-id'], project);
  assert.equal(req.headers.authorization, undefined);
  const path = u.pathname.replace('/api/ehm/v1/psms/', '');
  if (path === 'performance') {
    assert.equal(req.headers['x-ehm-csrf'], csrf);
    let data = '';
    for await (const part of req) data += part;
    const p = JSON.parse(data);
    submissions++;
    if (!report) {
      report = p;
      receivedAt = stamp();
      return reply({}, 503);
    }
    assert.deepEqual(p, report);
    return reply({ receiptId: 'R-1', taskId: p.taskId, eventId: p.eventId, status: 'RECEIVED', receivedAt });
  }
  assert.equal(u.searchParams.get('areaCode'), areaCode);
  if (path === 'recheck') {
    assert.equal(u.searchParams.get('faultId'), notice.faultId);
    return reply([
      {
        faultNotice: notice,
        workOrderNo: 'WO-2',
        orderStatus: 'CLOSED',
        completedScope: ['EX-1'],
        retests: [
          { pointCode: mode === 'other' ? 'P-3' : 'PT-02', retestId: 'TEST-1', passed: true, testedAt: stamp() },
        ],
        authorizationRef: 'AUTH-1',
        reviewedAt: stamp(),
        validUntil: stamp(mode === 'old' ? -1000 : 60000),
        advisoryOnly: true,
        quality: 'VALID',
        conclusion: 'AVAILABLE',
      },
    ]);
  }
  assert.equal(path, 'availability');
  assert.equal(u.searchParams.get('assetCode'), assetCode);
  if (typeof mode === 'number') return reply({}, mode);
  if (mode === 'offline') return req.socket.destroy();
  const times = { collectedAt: stamp(-1000), validUntil: stamp(mode === 'old' ? -200 : 60000) };
  const facts = { online: true, fault: false, maintenance: false, occupied: false };
  if (mode in facts) facts[mode] = !facts[mode];
  const signals = Object.fromEntries(
    Object.entries(facts).map(([name, value]) => [
      name,
      { value, quality: 'VALID', source: 'TEST-SOURCE', ...times },
    ]),
  );
  if (mode === 'conflict') signals.online.quality = 'CONFLICT';
  if (mode === 'internal') signals.online.quality = 'GOOD';
  return reply({
    ...facts,
    ...times,
    signals,
    areaCode: mode === 'wrong' ? 'OTHER' : areaCode,
    assetCode,
    source: 'EHMS',
    advisoryOnly: true,
    restrictiveOrders: [],
    quality: mode === 'UNKNOWN' ? 'UNKNOWN' : 'VALID',
  });
});
stub.listen(0, '127.0.0.1');
await once(stub, 'listening');
for (const name of Object.keys(process.env))
  if (/^(GY_|SCS_PSMS|PSMS_REVOCATION)/.test(name)) delete process.env[name];
Object.assign(process.env, {
  GY_EHMS_CONFIG: join(dir, 'test.json'),
  GY_PUBLIC_ORIGIN: 'https://' + host,
  GY_GATEWAY_KEY: key,
  GY_EHMS_COOKIE: cookie,
  GY_EHMS_CSRF: csrf,
  GY_EHMS_RECEIVE: token,
  PROCESS_DEMO_DB: join(dir, 'test.sqlite'),
});
writeFileSync(
  process.env.GY_EHMS_CONFIG,
  JSON.stringify({
    project,
    areaCode,
    url: 'http://127.0.0.1:' + stub.address().port,
    bindings: [{ template: 'TL-1203', deviceId: 'EQ01', assetCode, points: ['PT-02'] }],
  }),
);
let app,
  j = { revision: 0 },
  t;
function http(path, body, status = 200, headers = {}) {
  return new Promise((ok, fail) => {
    const req = request(
      {
        host: '127.0.0.1',
        port: app.address().port,
        path,
        method: body ? 'POST' : 'GET',
        headers: { host, 'x-process-gateway': key, 'content-type': 'application/json', ...headers },
      },
      (res) => {
        let raw = '';
        res.on('data', (p) => (raw += p));
        res.on('end', () => {
          try {
            assert(![csrf, token, cookie, key].some((v) => raw.includes(v)));
            const r = JSON.parse(raw);
            assert.equal(res.statusCode, status, r.error || path);
            ok(r);
          } catch (e) {
            fail(e);
          }
        });
      },
    );
    req.on('error', fail);
    req.end(body && JSON.stringify(body));
  });
}
async function sync(body, status) {
  j = await http('/process-data', body && { ...body, revision: j.revision }, status, {
    origin: 'https://' + host,
  });
}
const state = () => progress(t, j.entries);
async function op(name, status) {
  const s = state();
  const o = operations(t, j.entries, s).find((o) =>
    name ? o.action === name : !['迟到事件', '追加更正', '巡检登记', '暂停核查', '故障通知'].includes(o.action),
  );
  assert(o, name + ' ' + s.current?.title + ' ' + s.held);
  const data = samples(t, s, o, j.entries);
  await sync(
    { entry: { task: t.id, index: s.index, node: s.received, system: o.system, action: o.action, data } },
    status,
  );
}
const push = (n, status = 200, secret = token) =>
  http('/api/integrations/ehms/' + (n.kind === 'review' ? 'reviews' : 'fault-notices'), n, status, {
    'x-project-id': project,
    'idempotency-key': 'EHMS:' + n.eventId,
    authorization: 'Bearer ' + secret,
  });
try {
  app = await start(0);
  const info = { ...templates[2].info, 来源系统: 'S1-TEST', 原单号: 'EH-TEST', 计划量: '12', 单位: '捆' };
  await sync({ source: { template: 'TL-1203', id: 'EH-TEST', detail: '隔离测试', quantity: 12, info } });
  t = createTask(j.sources[0]);
  tasks.push(t);
  await op('受理任务');
  while (state().index === 0) await op();
  const eh = (action, status, eventId) => sync({ ehms: { action, task: t.id, device: 'EQ01', eventId } }, status);
  await op(undefined, 400);
  assert.match(j.error, /设备健康/);
  mode = 'ok';
  await eh('availability');
  await op();
  while (state().current?.title !== '库外门机交出') await op();
  for (mode of [
    'UNKNOWN',
    'maintenance',
    'fault',
    'occupied',
    'online',
    'conflict',
    'internal',
    'old',
    'wrong',
    401,
    403,
    404,
    'offline',
  ]) {
    await op('派发子任务', 400);
    assert(!state().sent);
  }
  console.log('PASS EHMS fresh dispatch checks, restrictions, scope, 401/403/404 and offline');
  mode = 'ok';
  for (let i = 0; i < 4; i++) await op();
  const p = j.entries.at(-1).ehms.report;
  assert.equal(p.quantity, 12);
  assert.equal(p.assetCode, assetCode);
  await eh('performance', 400, p.eventId);
  await eh('performance', 200, p.eventId);
  await eh('performance', 200, p.eventId);
  assert.equal(submissions, 2);
  assert.equal(j.entries.at(-1).ehms.receiptId, 'R-1');
  const common = {
    source: 'EHMS',
    assetCode,
    areaCode,
    matching: 'MATCHED',
    receiptId: 'R-1',
    node: p.node,
    taskId: t.id,
    performanceEventId: p.eventId,
    advisoryOnly: true,
    evidenceRefs: ['E-1'],
  };
  const review = {
    ...common,
    eventId: 'REV-1',
    kind: 'review',
    conclusion: 'PENDING_REVIEW',
    occurredAt: stamp(),
  };
  await push(review, 401, 'bad');
  await push({ ...review, areaCode: 'OTHER' }, 403);
  await push(review);
  notice = { ...common, eventId: 'F-A1', faultId: 'A1', level: 'L2', kind: 'faultNotice', occurredAt: p.endedAt };
  await push({
    ...notice,
    matching: 'UNMATCHED',
    eventId: 'F-A2',
    faultId: 'A2',
    taskId: null,
    performanceEventId: null,
    receiptId: null,
    node: null,
  });
  await sync();
  assert(!state().held);
  assert.deepEqual(await push(notice), { eventId: 'F-A1', status: 'RECEIVED' });
  await push(notice);
  await new Promise((done) => app.close(done));
  app = await start(0);
  await push(notice);
  await push({ ...notice, level: 'L3' }, 409);
  await sync();
  assert(state().held);
  assert.equal(state().history.filter((e) => e.ehms?.notice?.kind === 'faultNotice').length, 1);
  assert.equal(j.entries.filter((e) => !e.task && e.ehms).length, 2);
  mode = 'old';
  await eh('recheck', 400);
  mode = 'other';
  await eh('recheck', 400);
  mode = 'ok';
  await eh('recheck');
  assert(state().held);
  console.log(
    'PASS stage receipt same-id retry, review, unmatched, fault dedup after restart, conflict, retest and no auto-resume',
  );
  if (process.argv.includes('--browser')) {
    const { chromium } = await import('@playwright/test');
    const browser = await chromium.launch({ channel: 'chrome' });
    try {
      const page = await browser.newPage();
      page.setDefaultTimeout(7000);
      await page.route('**/*', async (route) => {
        const r = route.request(),
          u = new URL(r.url());
        if (u.hostname !== host) return route.abort();
        const response = await route.fetch({
          url: 'http://127.0.0.1:' + app.address().port + u.pathname + u.search,
          headers: { ...r.headers(), host, 'x-process-gateway': key, origin: 'https://' + host },
        });
        await route.fulfill({ response });
      });
      await page.goto('https://' + host + '/process/exceptions?task=' + t.id);
      await page.getByText('接收号 R-1', { exact: true }).waitFor();
      await page.getByText(/未匹配及冲突收件/).waitFor();
      await page.getByRole('button', { name: '复查设备故障' }).click();
      await page
        .getByText(/设备复查有效/)
        .first()
        .waitFor();
      console.log('PASS EHMS browser receipt, inbox and retest');
    } finally {
      await browser.close();
    }
  }
  await sync();
  await op('查询原单');
  await op('处置确认');
  await op('复核恢复', 400);
  assert.match(j.error, /许可/);
  assert(state().held);
  console.log('PASS old permit cannot resume faulted task');
  await new Promise((done) => app.close(done));
  writeFileSync(
    process.env.GY_EHMS_CONFIG,
    JSON.stringify({
      project,
      areaCode: 'OTHER',
      url: 'http://127.0.0.1:' + stub.address().port,
      bindings: [{ template: 'TL-1203', deviceId: 'EQ01', assetCode, points: ['PT-02'] }],
    }),
  );
  await assert.rejects(start(0), /设备健康台账范围/);
  console.log('PASS EHMS ledger rejects region changes after restart');
} finally {
  if (app?.listening) await new Promise((done) => app.close(done));
  stub.close();
  rmSync(dir, { recursive: true, force: true, maxRetries: 3 });
}
