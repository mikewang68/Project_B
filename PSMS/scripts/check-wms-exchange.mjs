// Isolated WMS contract replay. Never contacts the configured warehouse or normal journal.
import assert from 'node:assert/strict';
import { createServer, request as httpRequest } from 'node:http';
import { once } from 'node:events';
import { randomUUID } from 'node:crypto';
import { mkdtempSync, readFileSync, writeFileSync, unlinkSync, rmdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import { templates, tasks, createTask, withWarehouse } from '../src/process/routes.ts';
import { progress } from '../src/process/workflow.ts';
import { operations, samples } from '../src/process/actions.ts';
import { warehouseEvidence } from '../src/process/warehouse.ts';
const f = JSON.parse(readFileSync(new URL('./fixtures/wms-20261221.json', import.meta.url)));
const dir = mkdtempSync(join(tmpdir(), 'process-contract-'));
const dtsFile = join(dir, 'dts-only.sqlite');
process.env.PROCESS_DEMO_DB = join(dir, 'test.sqlite');
process.env.GY_WMS_CONFIG = join(dir, 'cfg.json');
process.env.VITEST = '1';
process.env.VITE_PSMS_REAL_API = 'false';
const send = randomUUID(),
  receive = randomUUID();
const dtsToken = randomUUID();
process.env.GY_DTS_READ_TOKEN = dtsToken;
// Only the synthetic WMS/DTS combination is approved for this local replay.
process.env.GY_DTS_WMS_SCOPE_CONFIRMED = '1';
delete process.env.GY_DTS_ONLY;
for (const name of [
  'GY_SCS_CONFIG',
  'GY_SCS_ONLY',
  'GY_SCS_READ_TOKEN',
  'SCS_PSMS_INBOUND_SERVICE_TOKEN',
  'PSMS_REVOCATION_CALLBACK_TOKEN',
])
  delete process.env[name];
const dtsHeaders = { authorization: 'Bearer ' + dtsToken };
const scsRead = randomUUID();
const scsHeaders = { authorization: 'Bearer ' + scsRead };
const baseRead = '/api/v1/process/';
const root = '/api/v1/integrations/psms/';
let hold,
  task,
  request,
  order,
  failOnce = true,
  partial = true,
  bad = false,
  issue = [],
  writes = 0,
  short = true;
const seen = new Set();
const queryIds = new Set();
const stub = createServer(async (req, res) => {
  try {
    assert.equal(req.headers.authorization, 'Bearer ' + send);
    assert.ok(req.url.startsWith(root));
    const url = new URL(req.url, 'http://127.0.0.1');
    const path = url.pathname.slice(root.length);
    seen.add(req.method + ' ' + path);
    let raw = '';
    for await (const c of req) raw += c;
    const b = raw ? JSON.parse(raw) : null;
    const reply = (obj, status = 200) => {
      res.writeHead(status, { 'content-type': 'application/json', 'X-WMS-Instance': 'local-replay' });
      res.end(JSON.stringify(obj));
    };
    if (path === 'ex/candidates') {
      const requestId = req.headers['x-request-id'];
      assert.match(requestId, /^[0-9a-f-]{36}$/);
      assert(!queryIds.has(requestId));
      queryIds.add(requestId);
      assert.equal(b.companyCode, 'LAB');
      assert.equal(b.ownerCode, 'LAB-A');
      assert.equal(b.warehouseCode, 'LAB-01');
      if (b.purpose === 'IN' && b.goodCode === 'R16') assert.equal(b.weightKg, 24120);
      const c = b.unit === 't' ? f.siloHold.current : f.hold.current;
      return reply([
        { ...c, eligible: false, locationCode: 'LOCKED', reason: '冻结', frozenQty: 1 },
        { ...c, locationCode: 'LIGHT', remainingKg: 20000 },
        { ...c, remainingKg: 40000 },
        ...(b.goodCode === 'R16' ? [
          { ...c, eligible: true, locationCode: '01-11', remainingKg: 40000 },
          { ...c, eligible: true, areaCode: 'SP-07', locationCode: '07-03', remainingKg: 40000 },
          { ...c, eligible: true, areaCode: 'SP-07', locationCode: '07-11', remainingKg: 40000 },
        ] : []),
      ]);
    }
    if (path === 'ex/reservations') {
      assert.ok(b.reservationId);
      if (b.line.goodCode === 'R16') assert.equal(b.locationCode, '01-03');
      assert.notEqual(b.locationCode, 'LOCKED');
      hold = {
        ...(b.line.unit === 't' ? f.siloHold : f.hold),
        ...b,
        state: 'HELD',
        reservedQty: b.line.quantity,
        expiresAt: new Date(Date.now() + 900000).toISOString(),
      };
      return reply(hold);
    }
    if (path.startsWith('ex/reservations/')) {
      assert.equal(path.split('/')[2], hold.reservationId);
      if (req.method === 'POST') assert.deepEqual(b, {});
      if (path.endsWith('/release')) hold.state = 'RELEASED';
      if (hold.state === 'BOUND')
        return reply({ ...hold, reservedQty: 0, current: { ...hold.current, eligible: false } });
      return reply(hold);
    }
    if (path === 'inbound-tasks') {
      task = b;
      assert.equal(task.lines[0].unit, hold.line.unit);
      assert.equal(task.workOrderId, hold.line.workOrderId);
      assert.equal(task.lines[0].batchCode, hold.line.batchCode);
      return reply({ taskId: b.taskId, version: 1, status: 'WAITING_WAREHOUSE' }, 202);
    }
    if (path === 'inbound-tasks/' + task?.taskId) {
      const l = task.lines[0];
      return reply({
        ...task,
        lines: [{ ...l, receivedQty: l.plannedQty, remainingQty: 0 }],
        warehouseCode: 'LAB-01',
        wmsOrderCode: l.unit === 't' ? f.ASH.orderCode : f.R16.orderCode,
        status: 'FULLY_RECEIVED',
        deliveryState: 'DELIVERED',
        lastSequence: l.unit === 't' ? 2 : 3,
      });
    }
    if (path === 'ex/outbound-orders') {
      writes++;
      request = b;
      assert.deepEqual(b.line, hold.line);
      assert.equal(b.reservationId, hold.reservationId);
      if (short) {
        short = false;
        return reply({ ...f.short, instructionId: b.instructionId });
      }
      order = { ...f.dispatch.acceptance, instructionId: b.instructionId, reservationId: b.reservationId };
      hold.state = 'BOUND';
      if (failOnce) {
        failOnce = false;
        return res.destroy();
      }
      return reply(order);
    }
    const line = hold.line;
    const out = { ...f.outEvidence, acceptance: order, line };
    if (partial)
      Object.assign(out, { actualQty: 1, remainingQty: 3, state: 'PARTIAL', entries: out.entries.slice(0, 1) });
    if (path === 'ex/outbound-orders/' + request?.instructionId) return reply(out);
    if (path === 'ex/performance') {
      const powder = line.unit === 't';
      const inbound = powder ? f.ashEvidence : f.inboundEvidence;
      const kind = url.searchParams.get('kind');
      const ref = {
        TASK: task?.taskId,
        INSTRUCTION: request?.instructionId,
        RESERVATION: hold.reservationId,
        ORDER: line.purpose === 'OUT' ? order.wmsOrderCode : inbound.task.wmsOrderCode,
      }[kind];
      assert.equal(url.searchParams.get('ref'), ref);
      if (kind === 'RESERVATION') return reply(hold);
      if (line.purpose === 'OUT') return reply(bad ? { ...out, entries: [out.entries[0], out.entries[0]] } : out);
      return reply({
        ...inbound,
        task: { ...inbound.task, taskId: task.taskId, workOrderId: line.workOrderId, planId: line.planId },
        lines: [{ ...inbound.lines[0], batchCode: line.batchCode }],
      });
    }
    if (path === 'ex/exceptions') return reply(issue);
    throw Error(path);
  } catch (e) {
    console.error(e);
    res.writeHead(500).end();
  }
});
const listen = async (server) => {
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  return server.address().port;
};
const port = await listen(stub);
const probe = createServer(),
  callbackPort = await listen(probe);
await new Promise((resolve) => probe.close(resolve));
const cfg = {
  url: 'http://127.0.0.1:' + port,
  expectedInstance: 'local-replay',
  exchangeWarehouse: 'LAB-01',
  goods: { 钢筋: 'R16', 粉煤灰: 'ASH' },
  company: 'LAB',
  owner: 'LAB-A',
  send,
  receive,
  callbackPort,
};
writeFileSync(process.env.GY_WMS_CONFIG, JSON.stringify(cfg));
let app, browser, origin, t, snapshot;
const bundle = process.argv.indexOf('--bundle');
const standalone =
  bundle < 0 ? null : await import(pathToFileURL(resolve(process.argv[bundle + 1], 'server.mjs')).href);
delete process.env.GY_PUBLIC_ORIGIN;
delete process.env.GY_GATEWAY_KEY;
async function verifyGateway(only = false) {
  if (only) {
    process.env.PROCESS_DEMO_DB = dtsFile;
    process.env.GY_DTS_ONLY = '1';
    delete process.env.GY_WMS_CONFIG;
    delete process.env.GY_DTS_WMS_SCOPE_CONFIRMED;
  }
  const host = 'process.invalid:8443';
  const origin = 'https://' + host;
  const key = randomUUID();
  process.env.GY_PUBLIC_ORIGIN = origin;
  await assert.rejects(standalone.start(0), /GY_GATEWAY_KEY/);
  process.env.GY_GATEWAY_KEY = key;
  if (only) {
    process.env.GY_SCS_READ_TOKEN = scsRead;
    await assert.rejects(standalone.start(0), /独立孪生模式/);
    delete process.env.GY_SCS_READ_TOKEN;
  } else {
    delete process.env.GY_DTS_WMS_SCOPE_CONFIRMED;
    await assert.rejects(standalone.start(0), /GY_DTS_WMS_SCOPE_CONFIRMED/);
    process.env.GY_DTS_WMS_SCOPE_CONFIRMED = '1';
    process.env.PROCESS_DEMO_DB = dtsFile;
    await assert.rejects(standalone.start(0), /孪生专用台账/);
    process.env.PROCESS_DEMO_DB = join(dir, 'test.sqlite');
  }
  const gateway = await standalone.start(0);
  try {
    const probe = (path, headers, method = 'GET') =>
      new Promise((done, fail) => {
        const req = httpRequest(
          { hostname: '127.0.0.1', port: gateway.address().port, path, method, headers: { host, ...headers } },
          (res) => {
            res.resume();
            res.on('end', () => done(res.statusCode));
          },
        );
        req.on('error', fail);
        req.end();
      });
    const trusted = { 'x-process-gateway': key };
    const machine = { ...trusted, ...dtsHeaders };
    assert.equal(await probe(baseRead + 'plans', dtsHeaders), 403);
    assert.equal(await probe(baseRead + 'plans', trusted), 403);
    assert.equal(await probe(baseRead + 'plans', machine), 200);
    assert.equal(await probe(baseRead + 'executions?taskId=none', machine), 200);
    assert.equal(await probe(baseRead + 'executions', machine, 'POST'), 405);
    assert.equal(await probe(baseRead + 'active-orders', machine), 403);
    assert.equal(await probe('/process-data', machine), 403);
    assert.equal(await probe('/process-data', { ...trusted, authorization: 'bearer ' + dtsToken }), 403);
    assert.equal(await probe('/process-data', {}), 403);
    assert.equal(await probe('/process-data', { ...trusted, host: 'other.invalid' }), 403);
    assert.equal(await probe('/process-data', { ...trusted, origin: 'https://other.invalid' }, 'POST'), 403);
    assert.equal(await probe('/process-data', trusted, 'POST'), 403);
    assert.equal(await probe('/process-data', trusted), 200);
    assert.equal(await probe('/process/tasks', trusted), 200);
    assert.equal(await probe('/wms-node6.example.json', trusted), 404);
    assert.equal(await probe('/api/integrations/wms/inbound-events', trusted), 404);
    if (only) await checkIndependentLedger(gateway, host, key);
    console.log('PASS gateway key, host, origin and isolated routes', only ? 'DTS only' : 'DTS + WMS');
  } finally {
    await new Promise((done) => gateway.close(done));
    delete process.env.GY_PUBLIC_ORIGIN;
    delete process.env.GY_GATEWAY_KEY;
    delete process.env.GY_DTS_ONLY;
    process.env.PROCESS_DEMO_DB = join(dir, 'test.sqlite');
    process.env.GY_WMS_CONFIG = join(dir, 'cfg.json');
  }
}
function gatewayClient(gateway, host, key) {
  const origin = 'https://' + host;
  return (path, body) => new Promise((done, fail) => {
    const headers = { host, 'x-process-gateway': key, ...(body
      ? { origin, 'content-type': 'application/json' } : dtsHeaders) };
    const req = httpRequest({ hostname: '127.0.0.1', port: gateway.address().port,
      method: body ? 'POST' : 'GET', path, headers }, (res) => {
      let text = '';
      res.on('data', (part) => text += part);
      res.on('end', () => {
        try {
          assert.equal(res.statusCode, 200, path);
          assert(!text.includes(key) && !text.includes(dtsToken));
          done(JSON.parse(text));
        } catch (err) { fail(err); }
      });
    });
    req.on('error', fail);
    req.end(body && JSON.stringify(body));
  });
}
async function checkIndependentLedger(gateway, host, key) {
  const call = gatewayClient(gateway, host, key);
  const info = { ...templates[2].info, 来源系统: 'S1-TEST', 原单号: 'DTS-ONLY', 计划量: '12', 单位: '捆' };
  const source = { id: 'DTS-ONLY', template: 'TL-1203', info, quantity: 12, detail: '隔离测试' };
  let journal = await call('/process-data', { revision: 0, source });
  assert.equal(journal.wms, undefined);
  const task = createTask(journal.sources[0]);
  const query = '?taskId=' + encodeURIComponent(task.id);
  const plan = await call(baseRead + 'plans' + query);
  assert.equal(plan.data[0].planId, info.原单号);
  assert.deepEqual(await call(baseRead + 'executions' + query), { revision: plan.revision, data: [] });
  async function act(action) {
    tasks.splice(0, tasks.length, ...templates, ...journal.sources.map(createTask));
    const current = createTask(journal.sources.at(-1));
    const state = progress(current, journal.entries);
    const command = operations(current, journal.entries, state).find(o => o.action === action);
    assert(command, action);
    const entry = { task: current.id, action, index: state.index, node: state.received, system: command.system,
      data: samples(current, state, command, journal.entries) };
    journal = await call('/process-data', { revision: journal.revision, entry });
  }
  await act('受理任务');
  const accepted = await call(baseRead + 'executions' + query);
  assert.notEqual(accepted.revision, plan.revision);
  assert.equal(accepted.revision, (await call(baseRead + 'plans' + query)).revision);
  assert.equal(accepted.data[0].completedQty, 0);
  assert.equal(accepted.data[0].receivedQty, null);
  assert.equal(accepted.data[0].progress, 0);
  assert.equal(accepted.data[0].route, plan.data[0].route);
  const revision = journal.revision;
  journal = await call('/process-data', { revision,
    source: { ...source, info: { ...info, 版本: '2', 变更类型: '撤销' } } });
  assert.equal((await call(baseRead + 'executions' + query)).data[0].status, '待核对');
  await act('确认撤销');
  const cancelled = await call(baseRead + 'executions' + query);
  assert.equal(cancelled.data[0].status, '已取消');
  assert.equal(cancelled.data[0].closeReason, '已撤销');
  assert.equal(cancelled.data[0].progress, 0);
  assert.equal(cancelled.revision, journal.revision);
  tasks.splice(0, tasks.length, ...templates);
  console.log('PASS DTS-only source, split revisions, 0 vs null, cancellation without WMS');
}
async function start() {
  if (standalone) {
    const httpServer = await standalone.start(0);
    app = { httpServer, close: () => new Promise((done) => httpServer.close(done)) };
  } else {
    const { createServer: viteServer } = await import('vite');
    app = await viteServer({ mode: 'process', logLevel: 'error', server: { host: '127.0.0.1', port: 0 } });
    await app.listen();
  }
  origin = 'http://127.0.0.1:' + app.httpServer.address().port;
  await sync();
  assert.equal(snapshot.wms.exchangeWarehouse, 'LAB-01');
}
async function sync(payload, status = 200) {
  const res = await fetch(
    origin + '/process-data',
    payload
      ? {
          method: 'POST',
          headers: { origin, 'content-type': 'application/json' },
          body: JSON.stringify({ revision: snapshot.revision, ...payload }),
        }
      : {},
  );
  const data = await res.json();
  assert.equal(res.status, status, data.error || 'expected HTTP ' + status);
  snapshot = data;
}
const state = () => progress(t, snapshot.entries);
async function readDts(kind, filter = '', expected = 200, headers = dtsHeaders, method = 'GET') {
  const res = await fetch(origin + baseRead + kind + filter, { headers, method });
  assert.equal(res.status, expected);
  const body = await res.text();
  assert(![send, receive, dtsToken, '回执原文', '原始凭据'].some((secret) => body.includes(secret)));
  if (expected === 200) {
    assert.equal(res.headers.get('cache-control'), 'no-store');
    return JSON.parse(body);
  }
}
const captures = [];
async function pair(id) {
  const query = '?taskId=' + encodeURIComponent(id);
  const plans = await readDts('plans', query);
  const executions = await readDts('executions', query);
  assert.equal(plans.revision, executions.revision);
  assert.equal(plans.revision, snapshot.revision);
  assert.deepEqual(
    plans.data.map((p) => p.taskId),
    [id],
  );
  assert.equal(typeof plans.data[0].version, 'string');
  assert.match(plans.data[0].startAt, /Z$/);
  assert(executions.data.every((e) => e.taskId === id && Number.isInteger(e.version)));
  if (process.argv.includes('--dts-output')) captures.push({ plans, executions });
  return executions.data[0];
}
let firstTask, firstIncident, secondIncident;
async function op(name, patch = {}, expected = 200) {
  const s = state(),
    op = operations(t, snapshot.entries, s).find((o) =>
      name ? o.action === name : !['迟到事件', '追加更正', '巡检登记', '暂停核查', '故障通知'].includes(o.action),
    );
  assert.ok(op, 'missing ' + name + ' at ' + s.current?.title + ' ' + s.alarm?.note + ' ' + s.exchange?.error);
  const data = { ...samples(t, s, op, snapshot.entries), ...warehouseEvidence(s), ...patch };
  await sync(
    { entry: { task: t.id, action: op.action, system: op.system, index: s.index, node: s.received, data } },
    expected,
  );
}
async function ex(action, params, kind, error = false) {
  await sync({ exchange: { task: t.id, action, params, kind } });
  const x = state().exchange;
  if (!error) assert.ok(!x.error, x.error);
  else assert.ok(x.error);
  return x;
}
async function create(i, q) {
  const base = templates[i];
  const info = {
    ...base.info,
    计划量: String(q),
    原单号: 'P-' + randomUUID(),
    批次: 'B-01',
    单位: base.unit,
    规格: 'HRB400E Φ16',
  };
  await sync({ source: { id: 'test', template: base.id, info, quantity: q, detail: '测试单' } });
  [t] = withWarehouse([createTask(snapshot.sources.at(-1))], snapshot.wms);
  assert.equal(await pair(t.id), undefined);
  await op('受理任务');
}
async function select(powder = false) {
  const params = {
    specification: powder ? 'Ⅱ级' : 'HRB400E Φ16',
    goodCode: powder ? 'ASH' : 'R16',
    stationCode: t.template === 'FY-1204' ? 'FY-1204' : 'ST-01',
    weightKg: '24120',
  };
  if (t.template === 'TL-1203')
    await sync({ exchange: { task: t.id, action: 'candidates', params: { ...params, weightKg: '' } } }, 400);
  const x = await ex('candidates', params);
  assert(queryIds.has(x.candidateRequestId));
  assert.equal(snapshot.entries.at(-1).data.请求编号, x.candidateRequestId);
  if (!powder) {
    for (const locationCode of ['01-11', '07-03', '07-11']) {
      await sync({ exchange: { task: t.id, action: 'reserve', params: { locationCode } } }, 400);
      assert.match(snapshot.error, /转接区|07 跨/);
    }
  }
  await sync({ exchange: { task: t.id, action: 'reserve', params: { locationCode: 'LOCKED' } } }, 400);
  if (t.template === 'TL-1203')
    await sync({ exchange: { task: t.id, action: 'reserve', params: { locationCode: 'LIGHT' } } }, 400);
  await ex('reserve', { locationCode: powder ? 'SILO-03' : '01-03' });
}
async function until(title) {
  for (let i = 0; i < 70; i++) {
    const s = state();
    assert.ok(!s.held, s.alarm?.note || s.expiry);
    if (title ? s.current?.title === title : s.finished) return;
    await op();
  }
  throw Error('未走完 ' + title);
}
async function deliver(e, status = 200, token = receive, taskId = task.taskId) {
  const event = { ...e, taskId };
  const revision = snapshot.revision;
  const res = await fetch('http://127.0.0.1:' + callbackPort + '/api/integrations/wms/inbound-events', {
    method: 'POST',
    headers: { ...(token ? { authorization: 'Bearer ' + token } : {}), 'content-type': 'application/json' },
    body: JSON.stringify(event),
  });
  assert.equal(res.status, status);
  if (status === 200) assert.deepEqual(await res.json(), { eventId: event.eventId, taskId: event.taskId });
  await sync();
  if (status !== 200) assert.equal(snapshot.revision, revision, '拒绝的回调不得写入台账');
}
try {
  if (standalone) {
    await verifyGateway(true);
    await verifyGateway();
  }
  process.env.GY_SCS_READ_TOKEN = scsRead;
  await start();
  for (const kind of ['plans', 'executions']) {
    assert.deepEqual(await readDts(kind), { revision: 0, data: [] });
    await readDts(kind, '', 403, {});
    await readDts(kind, '', 403, { authorization: 'Bearer ' + send });
    await readDts(kind, '', 405, dtsHeaders, 'POST');
    await readDts(kind, '?taskId=', 400);
    await readDts(kind, '?taskId=%20%20', 400);
    await readDts(kind, '?taskId=X&from=dts', 400);
    assert.deepEqual((await readDts(kind, '?taskId=DTS-ONLY')).data, []);
    await readDts(kind, '?taskId=a&taskId=b', 400);
    await readDts(kind, '?regionId=unknown', 400);
  }
  if (standalone) {
    await sync({ exchange: { task: templates[2].id, action: 'candidates' } }, 400);
    assert.match(snapshot.error, /示例工单仅供查阅/);
    assert.equal(snapshot.revision, 0);
  }
  for (const powder of [false, true]) {
    await create(powder ? 0 : 2, powder ? 20 : 12);
    if (!powder) {
      firstTask = t.id;
      const accepted = await pair(t.id);
      assert.equal(accepted.completedQty, 0);
      assert.equal(accepted.receivedQty, null);
      assert.equal(accepted.progress, 0);
      const before = await readDts('plans');
      for (const reason of ['错规', '移位']) {
        await op('暂停核查', { 异常类型: reason });
        const paused = await pair(t.id);
        assert.equal(paused.status, '异常挂起');
        assert.equal(paused.exceptionOwner, 'PSMS');
        assert.equal(paused.exception, reason);
        assert(paused.exceptionId);
        if (!firstIncident) firstIncident = paused.exceptionId;
        else secondIncident = paused.exceptionId;
        await op('处置确认');
        assert.equal((await pair(t.id)).status, '待恢复');
        await op('复核恢复', { 恢复方式: '续作', 原指令状态: '未执行' });
        assert.equal((await pair(t.id)).exceptionId, null);
      }
      assert.notEqual(firstIncident, secondIncident);
      assert.notEqual(before.revision, (await readDts('executions')).revision);
      console.log(
        'PASS DTS plan-only → accepted → two incidents → recovery',
        firstTask,
        firstIncident,
        secondIncident,
      );
    }
    await select(powder);
    const id = powder ? f.ASH.task.taskId : f.R16.task.taskId;
    const events = f.deliveries.map((d) => d.event).filter((e) => e.taskId === id);
    const seq = (n) => events.find((e) => e.sequence === n);
    await op('派发仓储入库');
    for (let i = 0; i < 50 && state().wms?.status !== 'WAITING_WAREHOUSE'; i++) {
      await delay(100);
      await sync();
    }
    assert.equal(state().wms.status, 'WAITING_WAREHOUSE');
    await deliver(seq(1), 401, '');
    await deliver(seq(1), 401, send);
    await deliver(seq(1), 404, receive, 'OTHER-' + randomUUID());
    await deliver({ ...seq(1), warehouseCode: 'OTHER' }, 403);
    await deliver(seq(2), 503);
    await deliver({ ...seq(1), ownerCode: 'other' }, 403);
    hold.state = 'BOUND';
    await deliver(seq(1));
    await deliver(seq(1));
    await ex('recheck');
    assert.equal(state().exchange.hold.reservedQty, 0);
    assert.equal(warehouseEvidence(state()).分配量, String(t.quantity));
    await sync({ exchange: { task: t.id, action: 'release' } }, 400);
    await op('仓储确认', { 确认号: 'FAKE' }, 400);
    if (!powder) {
      assert.equal(warehouseEvidence(state()).转接区, '01-11');
      await op('仓储确认', { 转接区: '07-11' }, 400);
      assert.match(snapshot.error, /转接区/);
    }
    await until(powder ? '入仓记账' : '仓储实收');
    await deliver(seq(2));
    await deliver(seq(2));
    if (!powder) {
      assert.equal(state().wms.received, 5);
      const partialJob = await pair(t.id);
      const safetyBoard = await readDts('active-orders', '', 200, scsHeaders);
      assert.equal(safetyBoard.revision, snapshot.revision);
      assert.equal(safetyBoard.data.find((row) => row.taskId === t.id).receivedQty, 5);
      await readDts('executions', '', 403, scsHeaders);
      await readDts('active-orders', '', 403, dtsHeaders);
      assert.equal(partialJob.receivedQty, 5);
      assert.equal(partialJob.completedQty, 12);
      assert.equal(partialJob.status, '等待仓储');
      assert(partialJob.progress < 100);
      assert(!operations(t, snapshot.entries).some((o) => o.action === '协同回执'));
      await deliver(seq(3));
      await deliver(seq(3));
      const rows = state().history.filter(e => e.wms?.id === task.taskId && e.wms.operation);
      assert.deepEqual(rows.map(e => Number(e.data.本次实收)), [5, 7]);
      assert.equal(new Set(rows.map(e => e.wms.operation)).size, 2);
      assert.equal(state().facts.转接区, '01-11');
      console.log('PASS SP-01 / 01-03, transfer 01-11, blocked SP-07, two unique receipts 5 + 7');
    }
    assert.equal(state().wms.received, t.quantity);
    await ex('status');
    await ex('performance', undefined, 'TASK');
    await op('协同回执', { 记账凭据: 'FAKE' }, 400);
    await until();
    const archived = await pair(t.id);
    assert(!(await readDts('active-orders', '', 200, scsHeaders)).data.some((row) => row.taskId === t.id));
    assert.equal((await readDts('timeline', '?taskId=' + t.id, 200, scsHeaders)).data.at(-1).action, '反馈并归档');
    assert.equal(archived.status, '已归档');
    assert.equal(archived.progress, 100);
    console.log(
      'PASS',
      t.id,
      task.lines[0].unit,
      state().exchange.performance.entries.map((e) => e.operationCode),
      state().finished,
    );
  }
  await create(3, 4);
  await select();
  await ex('reservation');
  await ex('release');
  assert.equal(state().exchange.hold.state, 'RELEASED');
  await select();
  hold.state = 'EXPIRED';
  await ex('recheck');
  assert.equal(state().exchange.hold.state, 'EXPIRED');
  await select();
  const shortage = await ex('outbound', { requirements: '逐捆核对' });
  assert.equal(shortage.order.status, 'SHORTAGE');
  assert.equal(state().current.title, '钢材出库指令');
  await ex('outbound', { requirements: '逐捆核对', confirm: '已核对新指令' }, undefined, true);
  const id = state().exchange.pending.body.instructionId;
  await app.close();
  if (standalone) {
    const keys = ['GY_DTS_ONLY', 'GY_PUBLIC_ORIGIN', 'GY_GATEWAY_KEY', 'GY_WMS_CONFIG', 'GY_SCS_READ_TOKEN',
      'GY_DTS_WMS_SCOPE_CONFIRMED', 'PROCESS_DEMO_DB'];
    const saved = new Map(keys.map(k => [k, process.env[k]]));
    try {
      process.env.GY_DTS_ONLY = '1';
      process.env.GY_PUBLIC_ORIGIN = 'https://process.invalid';
      process.env.GY_GATEWAY_KEY = randomUUID();
      delete process.env.GY_WMS_CONFIG;
      delete process.env.GY_SCS_READ_TOKEN;
      delete process.env.GY_DTS_WMS_SCOPE_CONFIRMED;
      await assert.rejects(standalone.start(0), /全新空台账/);
      process.env.PROCESS_DEMO_DB = dtsFile;
      const reopened = await standalone.start(0);
      try {
        const call = gatewayClient(reopened, 'process.invalid', process.env.GY_GATEWAY_KEY);
        const { data } = await call(baseRead + 'executions');
        assert.deepEqual(data.map(row => row.status), ['已取消', '已取消']);
        assert(data.every(row => row.receivedQty === null && row.progress === 0));
        console.log('PASS DTS-only restart, rejected reuse of in-flight WMS ledger');
      } finally {
        await new Promise(done => reopened.close(done));
      }
    } finally {
      for (const [k, value] of saved) {
        if (value === undefined) delete process.env[k];
        else process.env[k] = value;
      }
    }
  }
  await start();
  assert.equal(state().exchange.pending.body.instructionId, id);
  await ex('retry');
  assert.equal(writes, 2);
  assert.equal(state().exchange.order.instructionId, id);
  await ex('recheck');
  await ex('status');
  await ex('performance', undefined, 'RESERVATION');
  await until('仓储实发');
  await ex('performance', undefined, 'INSTRUCTION');
  assert.equal(state().exchange.performance.actualQty, 1);
  assert(!operations(t, snapshot.entries).some((o) => o.action === '协同回执'));
  partial = false;
  bad = true;
  await ex('performance', undefined, 'ORDER', true);
  assert(!operations(t, snapshot.entries).some((o) => o.action === '协同回执'));
  bad = false;
  await ex('performance', undefined, 'ORDER');
  await op('协同回执', { 数量: '1' }, 400);
  bad = true;
  await op('协同回执', {}, 400);
  assert.equal(state().books.length, 0);
  bad = false;
  await ex('performance', undefined, 'ORDER');
  await until();
  assert.equal(state().books[0].data.记账凭据, 'OS2612-005,OS2612-006');
  console.log('PASS', t.id, 'SHORTAGE, restart/recover, shipped 1+3, posted once', state().finished);
  await create(3, 4);
  await select();
  await ex('outbound', { requirements: '复核冻结' });
  await ex('recheck');
  await until('仓储实发');
  await ex('performance', undefined, 'ORDER');
  issue = [...f.affected, { ...f.affected[0], workOrderId: t.id, planId: t.info.原单号 }];
  await op('协同回执', {}, 400);
  assert.equal(state().books.length, 0);
  assert.equal(state().exchange.issues.length, 1);
  assert(state().held);
  const warehouseIssue = await pair(t.id);
  assert.equal(warehouseIssue.exceptionOwner, 'WMS');
  assert.equal(warehouseIssue.exceptionId, null);
  assert.equal(warehouseIssue.exception[0].owner, 'WMS');
  const warehouseIncident = state().alarm.incident;
  issue = [{ ...f.countDifference[0], workOrderId: t.id, planId: t.info.原单号 }];
  await ex('exceptions');
  assert.equal(state().exchange.issues[0].differenceQty, -1);
  assert(state().held);
  issue = [];
  await ex('exceptions');
  assert(state().held);
  console.log('PASS freeze / stocktake / no automatic resume');
  if (process.argv.includes('--browser')) {
    const { chromium } = await import('@playwright/test');
    browser = await chromium.launch({ channel: 'chrome' });
    const page = await browser.newPage({ viewport: { width: 1550, height: 1080 } });
    page.setDefaultTimeout(10000);
    const errors = [];
    page.on('pageerror', (e) => errors.push(e.message));
    const leaks = [];
    page.on('request', (request) => {
      const content = JSON.stringify([request.url(), request.headers(), request.postData()]);
      if (content.includes(dtsToken) || request.url().includes(baseRead))
        leaks.push('unexpected browser machine request');
    });
    await page.goto(origin + '/process/records?taskId=' + firstTask + '&from=dts');
    await page.getByText('已归档', { exact: true }).first().waitFor();
    assert.equal(new URL(page.url()).searchParams.get('task'), firstTask);
    for (const [receipt, quantity] of [['IR2612-013', '5 捆 5 捆 7 捆'], ['IR2612-014', '7 捆 12 捆 0 捆']]) {
      const row = page.getByRole('row', { name: receipt + ' ' + quantity, exact: true });
      await row.waitFor();
      assert.equal(await row.count(), 1);
    }
    console.log('PASS browser partial receipts, running totals and remaining quantities');
    for (const id of [firstIncident, secondIncident]) {
      await page.goto(origin + '/process/exceptions?exceptionId=' + encodeURIComponent(id) + '&from=dts');
      const card = page
        .locator('.ant-card')
        .filter({ hasText: '孪生关联异常 · ' + id })
        .first();
      await card.getByText('历史记录', { exact: true }).waitFor();
      assert((await card.innerText()).includes(id === firstIncident ? '错规' : '移位'));
      assert(!(await card.innerText()).includes(id === firstIncident ? secondIncident : firstIncident));
      assert.equal(new URL(page.url()).searchParams.get('from'), 'dts');
    }
    for (const id of [warehouseIncident, 'UNKNOWN']) {
      await page.goto(origin + '/process/exceptions?exceptionId=' + encodeURIComponent(id) + '&from=dts');
      await page.getByText('未找到孪生关联的工单或异常记录').waitFor();
    }
    assert.deepEqual(leaks, []);
    console.log('PASS DTS task + two historical links, no wrong destination or browser token');
    await create(3, 4);
    await page.goto(origin + '/process/orders?task=' + t.id);
    await page.getByLabel('工位编码').fill('FY-1204');
    await page.getByRole('button', { name: '查询候选仓位' }).click();
    await page.getByText('候选请求编号', { exact: true }).first().waitFor();
    for (const location of ['01-11', '07-03']) {
      const row = page.getByRole('row').filter({ hasText: location });
      assert(await row.getByRole('button', { name: '确认预留' }).isDisabled());
    }
    await page.getByRole('row', { name: /^SP-01 \/ 01-03 / }).getByRole('button', { name: '确认预留' }).click();
    await page.locator('.ant-popconfirm .ant-btn-primary').click();
    await page.getByText('派发钢材出库', { exact: true }).click();
    await page.locator('.ant-popconfirm .ant-btn-primary').click();
    await page.getByText('复查预留', { exact: true }).click();
    await page.locator('input[id="货位"]').waitFor();
    assert.equal(await page.locator('input[id="货位"]').inputValue(), '01-03');
    assert.ok((await page.locator('input[id="货位"]').getAttribute('readonly')) !== null);
    assert.deepEqual(errors, []);
    console.log('PASS browser candidate → reserve → outbound → bound position');
  }
  const output = process.argv.indexOf('--dts-output');
  if (output >= 0) writeFileSync(process.argv[output + 1], JSON.stringify(captures, null, 2), { flag: 'wx' });
  console.log('PASS HTTP requests (unique method + path)', seen.size);
} finally {
  await browser?.close();
  await app?.close();
  stub.closeAllConnections();
  stub.close();
  for (const file of [process.env.PROCESS_DEMO_DB, process.env.GY_WMS_CONFIG, dtsFile]) {
    try {
      unlinkSync(file);
    } catch {}
  }
  try {
    rmdirSync(dir);
  } catch {}
}
