import { afterEach, beforeEach, describe, it, vi, expect } from 'vitest';
import { Readable } from 'node:stream';
import type { IncomingMessage, ServerResponse } from 'node:http';
import samples from '../../scripts/fixtures/ehms-20261223.json';
import {
  availability,
  acceptEH,
  ehPaths,
  handleEH,
  recheck,
  stageReport,
  type EHConfig,
} from '../../scripts/process-ehms';
import { progress, type Entry } from './workflow';
import { templates } from './routes';
const good = samples['01-availability-valid'],
  restricted = samples['02-availability-restricted'];
const perf = samples['03-performance-request'],
  receipt = samples['04-performance-receipt'];
const review = samples['05-review-message'],
  fault = samples['06-fault-notice'];
const [positive] = samples['07-recheck-valid'],
  stale = samples['08-recheck-stale'];
const task = { ...templates[2], id: perf.taskId, quantity: 12 };
const asset = { template: task.template, deviceId: 'EQ01', assetCode: perf.assetCode, points: ['PT-02'] };
const cfg: EHConfig = {
  project: 'SIM_EHM',
  url: 'http://127.0.0.1:18295',
  areaCode: perf.areaCode,
  bindings: [asset],
  cookie: 'isolated',
  csrf: 'test',
  receive: 'test',
};
const mock = (v: unknown) =>
  vi.stubGlobal(
    'fetch',
    vi.fn(async () => Response.json(v)),
  );
const fixed = Date.parse('2026-12-23T10:42:27Z');
const { siloCode, ...report } = perf;
function createStore() {
  const base = { task: task.id, index: 1, time: perf.endedAt, note: '' };
  const entries: Entry[] = [
    { ...base, action: '受理任务' },
    { ...base, action: '协同回执', ehms: { report } },
  ];
  return { entries, read: () => ({ entries, revision: entries.length }), append: (e: Entry) => entries.push(e) };
}
async function push(store: ReturnType<typeof createStore>, data: typeof review | typeof fault) {
  const req = Object.assign(Readable.from([JSON.stringify(data)]), {
    method: 'POST',
    url: ehPaths[data.kind === 'review' ? 0 : 1],
    headers: {
      'content-type': 'application/json',
      'x-project-id': cfg.project,
      'idempotency-key': 'EHMS:' + data.eventId,
      authorization: 'Bearer ' + cfg.receive,
    },
  });
  let status = 0;
  const res = {
    writeHead(code: number) {
      status = code;
      return this;
    },
    end() {},
  };
  await acceptEH(cfg, store, [task], req as unknown as IncomingMessage, res as unknown as ServerResponse);
  return status;
}
describe('EHMS 12月23日八份同组脱敏报文', () => {
  beforeEach(() => {
    vi.spyOn(Date, 'now').mockReturnValue(fixed);
  });
  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });
  it('分项和汇总均为 VALID 方可核对，禁止使用内部 GOOD、未绑定测试源或伪造汇总', async () => {
    mock(good);
    expect((await availability(cfg, task, 'EQ01')).end).toBe(Date.parse(good.signals.occupied.validUntil));
    await expect(availability({ ...cfg, url: 'https://example.invalid' }, task, 'EQ01')).rejects.toThrow();
    for (const v of [
      { ...good, signals: { ...good.signals, online: { ...good.signals.online, quality: 'GOOD' } } },
      { ...good, validUntil: '2026-12-23T10:42:30Z' },
      { ...good, collectedAt: '2026-12-23T10:42:11Z' },
      { ...good, occupied: true },
    ]) {
      mock(v);
      await expect(availability(cfg, task, 'EQ01')).rejects.toThrow();
    }
    mock(restricted);
    await expect(availability(cfg, task, 'EQ01')).rejects.toThrow(/WO-02/);
    mock(good);
    vi.spyOn(Date, 'now').mockReturnValue(Date.parse(good.validUntil));
    await expect(availability(cfg, task, 'EQ01')).rejects.toThrow();
  });
  it('设备运行和数量回执原时间生成 PERF-02，保留捆数及原凭据', () => {
    const s = progress(task, []);
    const base = { task: task.id, index: 1, note: '' };
    const e: Entry = {
      ...base,
      action: '协同回执',
      time: perf.endedAt,
      data: { 原指令: 'CMD', 数量: '12', 单位: '捆', 来源事件号: perf.eventId, 原始凭据: perf.evidenceRef },
    };
    stageReport(
      cfg,
      task,
      {
        ...s,
        facts: { 设备编号: 'EQ01' },
        current: { page: 'devices', dispatch: true, system: '设备', title: '库外门机交出', fields: [] },
        history: [{ ...base, action: '设备运行', time: perf.startedAt, data: { 原指令: 'CMD' } }],
      },
      e,
    );
    expect(e.ehms?.report).toEqual(report);
  });
  it('按 03 至 06 原号关联，核查早于收件但晚于实绩，故障重投仅挂起一次', async () => {
    const store = createStore();
    mock(receipt);
    await handleEH(cfg, store, task, { action: 'performance', task: task.id, eventId: perf.eventId });
    expect(store.entries.at(-1)?.ehms?.receiptId).toBe(receipt.receiptId);
    expect(await push(store, review)).toBe(200);
    expect(store.entries.at(-1)?.ehms?.notice?.conclusion).toBe('PENDING_REVIEW');
    expect(progress(task, store.entries).held).toBe(false);
    for (let i = 0; i < 3; i++) expect(await push(store, fault)).toBe(200);
    expect(store.entries.filter((e) => e.fault)).toHaveLength(1);
    expect(await push(store, { ...fault, level: 'L3' })).toBe(409);
    const n = store.entries.find((e) => e.fault)!.ehms!.notice!;
    mock([positive]);
    const ok = await recheck(cfg, task, n);
    expect(ok.selected.map((v) => v.retestId)).toEqual(['RET-AL-02-2']);
    expect(ok.retests).toHaveLength(2);
    mock(stale);
    await expect(recheck(cfg, task, n)).rejects.toThrow();
    mock([positive]);
    vi.spyOn(Date, 'now').mockReturnValue(Date.parse(positive.validUntil));
    await expect(recheck(cfg, task, n)).rejects.toThrow();
    expect(progress(task, store.entries).held).toBe(true);
  });
  it('按点取最后登记值。旧失败可追溯，最新失败、乱序、同刻冲突或漏测均拦截', async () => {
    const store = createStore();
    mock(receipt);
    await handleEH(cfg, store, task, { action: 'performance', task: task.id, eventId: perf.eventId });
    await push(store, fault);
    const n = store.entries.at(-1)!.ehms!.notice!;
    const [a, b] = positive.retests;
    mock([{ ...positive, retests: [{ ...a, passed: false }, b] }]);
    expect((await recheck(cfg, task, n)).selected).toEqual([b]);
    for (const retests of [
      [b, a],
      [a, { ...b, passed: false }],
      [{ ...a, passed: false, testedAt: b.testedAt }, b],
      [{ ...b, pointCode: 'WRONG' }],
    ]) {
      mock([{ ...positive, retests }]);
      await expect(recheck(cfg, task, n)).rejects.toThrow();
    }
  });
});
