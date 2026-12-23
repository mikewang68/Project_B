// Execute inside the candidate image with network=none. No project credentials.
import { randomUUID } from 'node:crypto';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { once } from 'node:events';
import { request } from 'node:http';
import { createServer } from 'node:net';
import assert from 'node:assert/strict';

assert.equal(process.versions.node.split('.')[0], '24');
const { start } = await import(pathToFileURL(resolve('server.mjs')).href);
const dir = mkdtempSync(join(tmpdir(), 'psms-smoke-'));
const probe = createServer();
probe.listen(0, '127.0.0.1');
await once(probe, 'listening');
const callbackPort = probe.address().port;
await new Promise((done) => probe.close(done));
const key = randomUUID();
const config = join(dir, 'wms.json');
writeFileSync(
  config,
  JSON.stringify({
    url: 'http://127.0.0.1:1',
    ui: 'http://127.0.0.1:1',
    expectedInstance: 'local-replay',
    company: 'LOCAL',
    owner: 'LOCAL',
    exchangeWarehouse: 'LOCAL',
    callbackPort,
    send: randomUUID(),
    receive: randomUUID(),
    goods: {},
  }),
);
for (const k of Object.keys(process.env)) if (k.startsWith('GY_')) delete process.env[k];
Object.assign(process.env, {
  GY_WMS_CONFIG: config,
  GY_PUBLIC_ORIGIN: 'https://smoke.invalid',
  GY_GATEWAY_KEY: key,
  PROCESS_DEMO_DB: join(dir, 'isolated.sqlite'),
});
const web = await start(0);
let port = web.address().port;
function check(path, headers = {}, method = 'GET', target = port, payload) {
  return new Promise((done, fail) => {
    const req = request({ host: '127.0.0.1', port: target, path, method, headers }, (res) => {
      let data = '';
      res.on('data', (chunk) => (data += chunk));
      res.on('end', () => done({ status: res.statusCode, data }));
    });
    req.on('error', fail);
    req.setTimeout(3000, () => req.destroy(new Error('smoke timeout')));
    req.end(payload && JSON.stringify(payload));
  });
}
try {
  const auth = { host: 'smoke.invalid', 'x-process-gateway': key };
  assert.equal((await check('/process-data')).status, 403);
  const home = await check('/process/tasks', auth);
  assert.equal(home.status, 200);
  assert.match(home.data, /工艺管理系统/);
  const asset = home.data.match(/src="(\/assets\/[^"]+\.js)"/)[1];
  assert.equal((await check(asset, auth)).status, 200);
  const journal = await check('/process-data', auth);
  assert.equal(journal.status, 200);
  assert.equal(JSON.parse(journal.data).revision, 0);
  const callback = '/api/integrations/wms/inbound-events';
  assert.equal((await check(callback, auth)).status, 404);
  assert.equal((await check(callback, {}, 'POST', callbackPort)).status, 401);
  console.log('PASS gateway, web, SQLite and isolated WMS callback');
} finally {
  await new Promise((done) => web.close(done));
}
delete process.env.GY_WMS_CONFIG;
const db = join(dir, 'standalone.sqlite');
Object.assign(process.env, { GY_S1_ONLY: '1', GY_S1_POD_IP: '127.0.0.1', PROCESS_DEMO_DB: db });
delete process.env.GY_GATEWAY_KEY;
await assert.rejects(start(0), /GY_GATEWAY_KEY/);
process.env.GY_GATEWAY_KEY = key;
const auth = { host: 'smoke.invalid', 'x-process-gateway': key };
let expectedRevision = 0;
for (let attempt = 0; attempt < 2; attempt++) {
  const s1 = await start(0);
  port = s1.address().port;
  try {
    for (const path of ['/livez', '/readyz', '/actuator/health']) {
      const result = await check(path);
      assert.equal(result.status, 200);
      assert.deepEqual(JSON.parse(result.data), { status: 'UP' });
      assert.equal((await check(path, {}, 'POST')).status, 405);
    }
    assert.equal((await check('/process/tasks')).status, 403);
    assert.equal((await check('/process-data')).status, 403);
    assert.equal((await check('/process-data', { ...auth, host: 'other.invalid' })).status, 403);
    assert.equal(
      (await check('/process-data', { ...auth, origin: 'https://other.invalid' }, 'POST')).status,
      403,
    );
    assert.equal((await check('/process/tasks', auth)).status, 200);
    const result = await check('/process-data', auth);
    assert.equal(result.status, 200);
    assert.equal(JSON.parse(result.data).revision, expectedRevision);
    assert.equal(JSON.parse(result.data).standalone, true);
    if (!attempt) {
      const info = {来源系统:'S1-TEST',原单号:'R6-CHECK',版本:'1',明细号:'01',变更类型:'下达',
        开始时间:'2026-12-17T08:00',结束时间:'2026-12-17T18:00',车组:'G03',车厢:'C03',股道:'货3道',
        钢种:'钢筋',规格:'Φ20',批次:'CHECK',件料:'CHECK-01',计划量:'12',单位:'捆'};
      const created=await check('/process-data',{...auth,origin:'https://smoke.invalid','content-type':'application/json'},
        'POST',port,{revision:0,source:{template:'TL-1203',id:'R6-CHECK',detail:'临时台账验证',quantity:12,info}});
      assert.equal(created.status,200,created.data.slice(0,180));
      expectedRevision=JSON.parse(created.data).revision;
      assert(expectedRevision>0);
    } else {
      assert.equal(JSON.parse(result.data).sources[0].info.原单号,'R6-CHECK');
    }
    assert.equal((await check('/api/v1/process/plans', auth)).status, 403);
  } finally {
    await new Promise((done) => s1.close(done));
  }
}
delete process.env.GY_S1_POD_IP;
delete process.env.GY_S1_ONLY;
process.env.GY_WMS_CONFIG = config;
await assert.rejects(start(0), /台账不可混用/);
console.log('PASS standalone restart, probes, authenticated pages, gateway checks and isolated journal');
