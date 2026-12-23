// Isolated S1 package + loopback SCS contract server, no external service.
import { createServer, request } from 'node:http';
import { once } from 'node:events';
import { randomUUID } from 'node:crypto';
import { mkdtempSync, writeFileSync, unlinkSync, rmdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { tmpdir } from 'node:os';
import { pathToFileURL } from 'node:url';
import assert from 'node:assert/strict';
import { templates, createTask } from '../src/process/routes.ts';
import { progress } from '../src/process/workflow.ts';
import { operations, samples } from '../src/process/actions.ts';
import { safetyFields, latestSafety } from '../src/process/scs.ts';
import examples from './fixtures/scs-20261222.json' with { type: 'json' };
const { start } = await import(pathToFileURL(resolve(process.argv[2], 'server.mjs')).href);
const root = mkdtempSync(join(tmpdir(), 's1-scs-')),
  cfg = join(root, 'test.json'),
  db = join(root, 'test.sqlite');
const [read, send, receive, key, dts] = Array.from({ length: 5 }, () => randomUUID());
const scope = { projectId: 'PROJECT_B', regionId: 'SHEN_TIE', siteId: 'SITE-ZSB-01' };
const auth = (t) => ({ authorization: 'Bearer ' + t });
let permit,
  review,
  mode = '',
  serial = 0,
  signal,
  go,
  seen;
const requests = [];
const firstRound = process.argv.includes('--a1-only');
const scs = createServer(async (req, res) => {
  const path = new URL(req.url, 'http://127.0.0.1'),
    route = path.pathname.slice('/api/v1/psms/'.length);
  let body = '';
  for await (const chunk of req) body += chunk;
  const v = body ? JSON.parse(body) : Object.fromEntries(path.searchParams);
  const reply = (data, status = 200) =>
    res.writeHead(status, { 'Content-Type': 'application/json' }).end(JSON.stringify(data));
  requests.push([req.method, route]);
  if (
    !path.pathname.startsWith('/api/v1/psms/') ||
    req.headers.authorization !== 'Bearer ' + send ||
    Object.keys(scope).some((k) => scope[k] !== v[k])
  )
    return reply({}, 403);
  if (mode === 'offline') {
    req.socket.destroy();
    return;
  }
  if (route === 'zone-signals') {
    assert.equal(v.source, 'PSMS');
    if (mode === 'drop') {
      signal = v;
      req.socket.destroy();
      return;
    }
    if (signal) {
      assert.deepEqual(v, signal);
      signal = undefined;
    }
    return reply({
      ...v,
      canonicalAreaCode: v.areaCode === 'A1' ? 'AREA-RAIL-STEEL' : 'AREA-WH-STEEL',
      applyStatus: mode === 'stale' ? 'IGNORED_STALE_VERSION' : 'APPLIED',
      physicalControlLinked: false,
    });
  }
  if (route === 'permits/requests') {
    if (mode === 'unknown') return reply({ ...v, permitStatus: 'INDETERMINATE', clearanceConclusion: 'UNKNOWN' });
    if (mode === 'expired') return reply({ ...v, permitStatus: 'EXPIRED' });
    if (v.originalPermitId) assert.equal(v.originalPermitId, permit.permitId);
    const now = new Date().toISOString();
    permit = {
      ...v,
      clearanceScope: {
        areaCode: v.areaCode === 'A1' ? 'AREA-RAIL-STEEL' : 'AREA-WH-STEEL',
        workPosition: v.workPosition,
        deviceId: v.deviceId,
        fenceIds: [v.areaCode === 'A1' ? 'FENCE-REBAR-CRANE-ZONE' : 'FENCE-REBAR-BAY-07', 'FENCE-REBAR-HANDOVER'],
      },
      riskLevel: 'LOW',
      clearanceConclusion: 'CLEAR',
      verifierRole: '隔离测试岗',
      permitStatus: 'VALID',
      permitId: 'TEST-' + ++serial,
      permitRevision: 1,
      issuedAt: now,
      validUntil: new Date(Date.now() + 120000).toISOString(),
      assessedAt: now,
      evidenceRefs: ['TEST-EV'],
    };
    if (mode === 'early') {
      seen();
      await new Promise((ok) => {
        go = ok;
      });
    }
    return reply(permit);
  }
  if (route === 'permits/' + permit?.permitId) {
    if (mode === 'lost') return reply({ code: 'NOT_FOUND' }, 404);
    if (mode === 'nested')
      return reply({
        ...permit,
        permitStatus: 'REVOKED',
        permitRevision: 2,
        revocation: { ...veto, triggeredBy: '值班员' },
      });
    if (mode === 'delay') {
      seen();
      await new Promise((ok) => {
        go = ok;
      });
    }
    if (mode === 'wrong')
      return reply({ ...permit, clearanceScope: { ...permit.clearanceScope, workPosition: 'P04' } });
    if (mode === 'old') return reply({ ...permit, validUntil: '2000-01-01T00:00:00Z' });
    if (mode === 'scope') return reply({ ...permit, regionId: 'other' });
    return reply(permit);
  }
  if (route === 'permits/' + permit?.permitId + '/reviews') {
    if (!body) return reply([review]);
    const pass = mode !== 'occupied';
    review = {
      ...(pass ? examples.closed : examples.occupied),
      originalPermitId: permit.permitId,
      originalRevocation: veto,
      fieldVerifiedAt: v.fieldVerifiedAt,
      reviewValidUntil: new Date(Date.now() + (mode === 'timeout' ? -5000 : 300000)).toISOString(),
      observedOccupancy: { ...examples.closed.observedOccupancy, observedAt: new Date().toISOString() },
      taskId: v.taskId,
      reviewRequestId: v.reviewRequestId,
      reviewStatus: pass ? 'CLOSED_READY_FOR_REAPPLY' : 'REJECTED_OCCUPANCY_PRESENT',
      reapplyAllowed: pass,
    };
    return reply(review);
  }
  if (route.startsWith('inspections/'))
    return reply({
      ...scope,
      sourceEventId: decodeURIComponent(route.slice(12)),
      authorityOwner: mode === 'rail' ? 'RAIL' : 'SCS_SAFETY_INSPECTION',
      areaCode: 'AREA-RAIL-STEEL',
      inspectionPoint: 'TEST',
      responsibleRole: '测试岗',
      inspectionConclusion: 'CLOSED',
      hazardSummary: '测试',
      affectedLocations: [],
      occurredAt: new Date().toISOString(),
      evidenceRefs: ['TEST'],
    });
  return reply({}, 404);
});
const listen = async (server) => {
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  return 'http://127.0.0.1:' + server.address().port;
};
const close = (server) => new Promise((done) => server.close(done));
const url = await listen(scs);
const outdoor = { template: 'TL-1203', station: 'P01', deviceId: 'CRANE-01', areaCode: 'A1', workPosition: 'P01' };
const indoor = {
  template: 'TL-1203',
  station: 'P01',
  deviceId: 'BC-07',
  areaCode: 'A2',
  workPosition: 'BAY-07',
  handover: 'TEST-H',
  destination: 'TEST-D',
};
const bindings = firstRound ? [outdoor] : [outdoor, indoor];
writeFileSync(cfg, JSON.stringify({ url, ...scope, bindings }));
for (const k of ['GY_WMS_CONFIG', 'GY_DTS_ONLY', 'GY_DTS_READ_TOKEN']) delete process.env[k];
Object.assign(process.env, {
  GY_SCS_ONLY: '1',
  GY_SCS_CONFIG: cfg,
  GY_SCS_READ_TOKEN: read,
  SCS_PSMS_INBOUND_SERVICE_TOKEN: send,
  PSMS_REVOCATION_CALLBACK_TOKEN: receive,
  GY_PUBLIC_ORIGIN: 'https://joint.invalid',
  GY_GATEWAY_KEY: key,
  PROCESS_DEMO_DB: db,
});
const startReplay = () => start(0, { scsReplay: true });
async function checkIsolation() {
  process.env.GY_DTS_READ_TOKEN = dts;
  await assert.rejects(startReplay(), /孪生配置/);
  delete process.env.GY_DTS_READ_TOKEN;
  process.env.GY_SCS_READ_TOKEN = send;
  await assert.rejects(startReplay(), /独立的只读/);
  process.env.GY_SCS_READ_TOKEN = read;
  await assert.rejects(start(0), /工艺 HTTPS 源/);
  process.env.GY_PUBLIC_ORIGIN = 'https://process.example.test';
  for (const bad of [url, 'https://127.0.0.1', 'https://localhost', 'https://[::1]',
    'https://replace-with-approved-scs.invalid', 'https://bpoc-node6:18444', 'http://scs.example.test']) {
    writeFileSync(cfg, JSON.stringify({ url: bad, ...scope, bindings }));
    await assert.rejects(start(0), /安全联锁配置/);
  }
  writeFileSync(cfg, JSON.stringify({ url: 'https://scs.example.test', ...scope, bindings }));
  const isolated = await start(0);
  await close(isolated);
  assert.equal(requests.length, 0);
  writeFileSync(cfg, JSON.stringify({ url, ...scope, bindings }));
  process.env.GY_PUBLIC_ORIGIN = 'https://joint.invalid';
  console.log('PASS independent HTTPS origins, credential separation and explicit loopback replay');
}
await checkIsolation();
let app = await startReplay(),
  snapshot,
  t,
  browser;
const proxy = createServer((req, res) => {
  const headers = { ...req.headers, host: 'joint.invalid', 'x-process-gateway': key };
  if (headers.origin) headers.origin = process.env.GY_PUBLIC_ORIGIN;
  const upstream = request(
    { hostname: '127.0.0.1', port: app.address().port, method: req.method, path: req.url, headers },
    (r) => {
      res.writeHead(r.statusCode, r.headers);
      r.pipe(res);
    },
  );
  req.pipe(upstream);
});
const base = await listen(proxy);
async function call(path, headers = {}, body, expected = 200) {
  const r = await fetch(base + path, {
    headers: { ...headers, 'Content-Type': 'application/json' },
    method: body ? 'POST' : 'GET',
    body: body ? JSON.stringify(body) : undefined,
  });
  const result = await r.text();
  assert(![read, send, receive, key, dts].some((k) => result.includes(k)));
  const data = result ? JSON.parse(result) : {};
  assert.equal(
    r.status,
    expected,
    (body?.entry?.action || body?.safety?.action || path) + ' ' + (data.error || ''),
  );
  return data;
}
async function sync(change, status) {
  snapshot = await call(
    '/process-data',
    { origin: base },
    change ? { revision: snapshot.revision, ...change } : undefined,
    status,
  );
}
const state = () => progress(t, snapshot.entries);
const x = () => latestSafety(state());
function entry(name = '', patch = {}) {
  const s = state(),
    op = operations(t, snapshot.entries, s).find((o) =>
      name ? o.action === name : !['追加更正', '迟到事件', '巡检登记', '暂停核查', '故障通知'].includes(o.action),
    );
  assert(op, 'missing ' + name + ' ' + s.current?.title + ' ' + s.alarm?.note + ' ' + s.expiry);
  return {
    task: t.id,
    index: s.index,
    node: s.received,
    action: op.action,
    system: op.system,
    data: { ...samples(t, s, op, snapshot.entries), ...safetyFields(s, op.action), ...patch },
  };
}
const op = (name, patch, status) => sync({ entry: entry(name, patch) }, status);
const safety = (action, params, status) => sync({ safety: { action, task: t.id, params } }, status);
const orders = '/api/v1/process/active-orders',
  timeline = '/api/v1/process/timeline',
  callback = '/api/integrations/scs/permit-revocations';
const active = async () => (await call(orders, auth(read))).data;
let veto;
async function replay() {
  await call(orders, auth(dts), null, 403);
  await call('/api/v1/process/plans', auth(dts), null, 403);
  await call(orders, auth(receive), null, 403);
  await call(orders, auth(send), null, 403);
  await call(orders, auth(read), {}, 405);
  await call(timeline, auth(read), null, 400);
  await call(timeline + '?taskId=a&taskId=b', auth(read), null, 400);
  await call('/process-data', auth(read), null, 403);
  assert.deepEqual(await active(), []);
  await sync();
  const tpl = templates[2];
  await sync({
    source: {
      id: 'SCS',
      template: tpl.id,
      quantity: 12,
      detail: '隔离联调',
      info: { ...tpl.info, 原单号: 'TEST-SCS-01', 单位: '捆', 计划量: '12' },
    },
  });
  t = createTask(snapshot.sources.at(-1));
  await op('受理任务');
  await op('仓储确认', { 目标工位: 'P01', 转接区: 'TEST-H', 货位: 'TEST-D' });
  await op('', { 设备编号: 'CRANE-01' });
  assert.equal(state().current.title, '区域清场');
  const before = (await active())[0];
  assert.equal(before.workPosition, 'P01');
  assert.equal(before.device, 'CRANE-01');
  await op('', {}, 400);
  mode = 'drop';
  await safety('enable', {}, 400);
  assert(x().pending);
  await close(app);
  app = await startReplay();
  await sync();
  mode = '';
  await safety('retry');
  assert(x().enabled);
  mode = 'unknown';
  await safety('request');
  assert.equal(x().status, 'REJECTED');
  await op('', {}, 400);
  mode = 'expired';
  await safety('request');
  assert.equal(x().status, 'REJECTED');
  mode = '';
  await safety('request');
  assert.equal(x().status, 'VALID');
  await op();
  assert.equal(state().current.title, '卸车许可');
  await op('', { 许可号: 'OTHER' }, 400);
  await op();
  assert.equal(state().current.title, '库外门机交出');
  const dispatch = entry('派发子任务');
  for (const m of ['wrong', 'old', 'scope', 'offline']) {
    mode = m;
    await sync({ entry: dispatch }, 400);
    assert(!state().sent);
  }
  mode = 'rail';
  await safety('inspection', { sourceEventId: 'MOBILE_HAZARD:TEST' }, 400);
  mode = '';
  await safety('inspection', { sourceEventId: 'MOBILE_HAZARD:TEST' });
  const inspectionRevision = snapshot.revision;
  await safety('inspection', { sourceEventId: 'MOBILE_HAZARD:TEST' });
  assert.equal(snapshot.revision, inspectionRevision);
  console.log(
    'PASS read isolation, signal replay after restart, denied/expired/unknown, wrong scope, disconnect, inspection owner + dedup',
  );
  const v = {
    eventId: 'REV-11',
    taskId: t.id,
    permitId: permit.permitId,
    permitRevision: 2,
    areaCode: 'A1',
    workPosition: 'P01',
    action: '卸车',
    status: '撤销',
    statusCode: 'REVOKED',
    occurredAt: new Date(Date.now() - 1000).toISOString(),
    reason: '隔离测试撤销',
    evidenceRef: 'EV-11',
  };
  const headers = { ...auth(receive), 'Idempotency-Key': v.eventId };
  veto = v;
  await call(callback, auth(read), v, 403);
  await call(callback, auth(receive), v, 400);
  await call(callback, headers, { ...v, workPosition: 'P04' }, 409);
  mode = 'delay';
  const waiting = new Promise((ok) => {
    seen = ok;
  });
  const blocked = sync({ entry: dispatch }, 409);
  await waiting;
  const ack = await call(callback, headers, v);
  assert.deepEqual(ack, { ok: true, eventId: v.eventId, permitId: v.permitId, subsequentActionBlocked: true });
  go();
  await blocked;
  mode = '';
  await sync();
  assert(!state().sent);
  assert(state().held);
  const revokedRevision = snapshot.revision;
  await close(app);
  app = await startReplay();
  await sync();
  assert.deepEqual(await call(callback, headers, v), ack);
  await call(callback, headers, { ...v, reason: 'changed' }, 409);
  await sync();
  assert.equal(snapshot.revision, revokedRevision);
  assert.equal((await active())[0].blocked, true);
  // Simulate a missing SCS ledger entry after S1 has persisted the revocation.
  mode = 'lost';
  await safety('lookup', {}, 400);
  assert.equal(x().revokedEvent, v.eventId);
  assert.equal(x().revokedId, v.permitId);
  const afterLoss = requests.length;
  await safety('enable', { confirm: '已核对重启停单及撤销清单' }, 400);
  await safety('request', {}, 400);
  assert.equal(requests.length, afterLoss);
  assert(state().held && (await active())[0].blocked);
  console.log('PASS revoked permit stays blocked after S1 restart and simulated SCS 404');
  mode = '';
  await safety('lookup', {}, 400);
  assert(x().revokedAt);
  await safety('request', {}, 400);
  await safety('review', { rectification: 'PHOTO' }, 400);
  const reviewData = {
    rectification: 'PHOTO',
    verification: 'TEST-FIELD',
    fieldVerifiedBy: 'TEST',
    fieldVerificationRole: '测试岗',
    fieldVerifiedAt: new Date().toISOString(),
    authorizationBasis: 'TEST-EV',
  };
  mode = 'occupied';
  await safety('review', reviewData);
  assert(!x().reviewed);
  await safety('request', {}, 400);
  mode = 'timeout';
  await safety('review', reviewData);
  assert(!x().reviewed);
  await safety('request', {}, 400);
  mode = '';
  await safety('review', reviewData);
  await safety('reviews');
  assert(x().reviewed);
  await safety('request');
  assert.notEqual(x().permit.permitId, v.permitId);
  assert(state().held);
  await op('查询原单');
  await op('处置确认');
  await op('复核恢复');
  assert(!state().held);
  assert.equal(state().facts.许可号, permit.permitId);
  await call(callback, headers, v);
  await sync();
  assert(!state().held);
  console.log(
    'PASS revocation wins in-flight dispatch, replay, conflicting body, late VALID, photo-only, occupied, manual recovery with new permit',
  );
  if (process.argv.includes('--browser')) {
    const { chromium } = await import('@playwright/test');
    browser = await chromium.launch({ channel: 'chrome' });
    const page = await browser.newPage();
    page.setDefaultTimeout(7000);
    const errors = [];
    page.on('pageerror', (e) => errors.push(e.message));
    await page.goto(base + '/process/devices?task=' + t.id);
    await page.getByText('安全联锁核验', { exact: true }).waitFor();
    await page.getByRole('button', { name: '回查原许可' }).click();
    await page.waitForFunction(() => document.querySelector('input[id="许可号"]')?.readOnly);
    assert.equal(await page.locator('input[id="许可号"]').inputValue(), permit.permitId);
    assert.deepEqual(errors, []);
    await browser.close();
    browser = undefined;
    await sync();
    console.log('PASS browser safety panel and locked permit evidence');
  }
  for (let i = 0; i < 80 && !state().finished; i++) {
    const s = state();
    if (s.current?.title === '库内桥机接手') {
      const first = permit.permitId;
      await op('', {}, 400);
      assert((await active())[0].blocked);
      await safety('disable');
      assert(!state().facts.许可号);
      if (firstRound) {
        assert(x().indoor && !x().enabled && !x().permit);
        const stop = requests.length;
        for (const deviceId of ['CRANE-01', 'QC-01', 'BC-01', 'BC-07'])
          await safety('enable', { deviceId }, 400);
        await safety('request', {}, 400);
        await op('', { 许可号: first }, 400);
        assert.equal(requests.length, stop);
        assert.equal(state().current.title, '库内桥机接手');
        assert(!state().finished && !state().sent);
        const remaining = await active();
        assert.equal(remaining.length, 1);
        assert.equal(remaining[0].blocked, true);
        const trail = await call(timeline + '?taskId=' + t.id, auth(read));
        assert.equal(trail.data.filter((row) => row.action === '许可撤销').length, 1);
        assert.equal(trail.data.at(-1).action, '围栏业务信号');
        console.log('PASS A1 only, blocked before indoor handover, no A2 request or archive',
          t.id, trail.revision, trail.data.length);
        return;
      }
      await safety('enable', { deviceId: 'CRANE-01' }, 400);
      if (process.argv.includes('--browser')) {
        const { chromium } = await import('@playwright/test');
        browser = await chromium.launch({ channel: 'chrome' });
        const page = await browser.newPage();
        page.setDefaultTimeout(7000);
        await page.goto(base + '/process/devices?task=' + t.id);
        await page.getByLabel('室内桥机编号').fill('BC-07');
        await page.getByRole('button', { name: '启用室内桥机围栏业务信号' }).click();
        await page.getByText('A2 / BAY-07', { exact: true }).first().waitFor();
        await browser.close();
        browser = undefined;
        await sync();
      } else await safety('enable', { deviceId: 'BC-07' });
      await op('', {}, 400);
      await safety('request');
      assert.notEqual(first, permit.permitId);
      assert.equal(permit.action, '入库吊装');
      assert.equal(permit.areaCode, 'A2');
      assert(!permit.originalPermitId);
      await op();
      assert.equal(state().facts.许可号, permit.permitId);
      assert.equal(state().facts.设备编号, 'BC-07');
      await op('派发子任务', { 许可号: first }, 400);
      console.log('PASS A1 handover requires distinct A2 device, fence and permit');
      continue;
    }
    if (!s.current && x().enabled) {
      await op('反馈并归档', {}, 400);
      await safety('disable');
      continue;
    }
    await op();
  }
  assert(state().finished);
  assert.deepEqual(await active(), []);
  const trail = await call(timeline + '?taskId=' + t.id, auth(read));
  assert.equal(trail.revision, snapshot.revision);
  assert.equal(trail.data.filter((row) => row.action === '许可撤销').length, 1);
  assert(trail.data.every((row, i) => row.version === i + 1 && row.receivedAt.endsWith('Z')));
  assert(trail.data.at(-1).action === '反馈并归档');
  console.log('PASS archived timeline', t.id, trail.revision, trail.data.length, 'SCS requests', requests.length);
  async function next(station) {
    await sync({
      source: {
        id: 'SCS',
        template: tpl.id,
        quantity: 12,
        detail: '隔离联调',
        info: { ...tpl.info, 原单号: 'TEST-SCS-' + station + '-' + snapshot.revision, 单位: '捆', 计划量: '12' },
      },
    });
    t = createTask(snapshot.sources.at(-1));
    await op('受理任务');
    await op('仓储确认', { 目标工位: station });
    await op('', { 设备编号: 'CRANE-01' });
  }
  await next('ST-01');
  const n = requests.length;
  await safety('enable', {}, 400);
  assert.equal(requests.length, n);
  assert.equal((await active())[0].workPosition, null);
  await next('P01');
  await safety('enable');
  await safety('request');
  const old = permit.permitId;
  mode = 'lost';
  await safety('lookup', {}, 400);
  assert(state().held && x().missing);
  await safety('enable', {}, 400);
  mode = '';
  await safety('enable', { confirm: '已核对重启停单及撤销清单' });
  await safety('request');
  assert.notEqual(permit.permitId, old);
  veto = { ...v, taskId: t.id, permitId: permit.permitId, eventId: 'REV-NESTED' };
  mode = 'nested';
  await safety('lookup');
  assert.equal(x().revokedAt, veto.occurredAt);
  const prior = snapshot.revision;
  await call(callback, { ...headers, 'Idempotency-Key': veto.eventId }, veto);
  await sync();
  assert.equal(prior, snapshot.revision);
  console.log('PASS 404 operator recheck + reissue, nested revocation followed by duplicate callback');
  mode = '';
  await next('P01');
  await safety('enable');
  mode = 'early';
  const started = new Promise((ok) => {
    seen = ok;
  });
  const delayed = safety('request', {}, 400);
  await started;
  const early = { ...v, taskId: t.id, eventId: 'REV-EARLY', permitId: permit.permitId };
  await call(callback, { ...headers, 'Idempotency-Key': early.eventId }, early);
  go();
  await delayed;
  assert(state().held);
  assert.equal(x().revokedId, early.permitId);
  assert(!x().permit);
  console.log('PASS unmapped warehouse station, revocation received before permit response');
}
try {
  await replay();
} finally {
  await browser?.close();
  go?.();
  await close(proxy);
  await close(app);
  await close(scs);
  for (const file of [db, cfg])
    try {
      unlinkSync(file);
    } catch {}
  try {
    rmdirSync(root);
  } catch {}
}
