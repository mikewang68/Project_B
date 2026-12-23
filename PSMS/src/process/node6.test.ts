import { describe, it, expect, vi, afterEach } from 'vitest';
import fixture from '../../scripts/fixtures/wms-20261222.json';
import cfg from '../../scripts/wms-node6.example.json';
import { performExchange, prepareExchange } from '../../scripts/process-exchange';
import { verifyInstance } from '../../scripts/process-wms';
import { progress } from './workflow';
import { templates } from './routes';
import { canReserve, exchangeFields, trialHoldIssue, type Exchange, type RequestEx, type Line, type Acceptance } from './exchange';

const [held, bound, status, performance] = fixture.examples;
const source = held.response;
const line = source.line! as Line;
const task = { ...templates[2], id: line.workOrderId, quantity: line.quantity };
const state = progress(task, []);
const pending: Exchange = {
  warehouse: cfg.exchangeWarehouse,
  line,
  pending: {
    op: 'reserve',
    body: { reservationId: source.reservationId!, locationCode: source.locationCode!, line },
  },
};
const response = (value: unknown) => Response.json(value, { headers: { 'X-WMS-Instance': cfg.expectedInstance } });
afterEach(() => vi.unstubAllGlobals());

describe('WMS 20261223 钢材专项跨位隔离', () => {
  const storage = { ...source.current!, areaCode: 'SP-01', locationCode: '01-03', remainingKg: 40000 };
  const x = { warehouse: 'LAB-01', line, candidates: [storage] };
  const active = { ...state, accepted: true, active: true, exchange: x };
  const reserve = { task: task.id, action: 'reserve' as const, params: { locationCode: storage.locationCode } };
  it('按候选跨和存放位核对，不从工位推跨，容量及冻结仍需逐次校验', () => {
    expect(canReserve(storage, line)).toBe(true);
    for (const change of [
      { areaCode: 'SP-07' }, { locationCode: '01-11' }, { areaCode: 'SP-07', locationCode: '07-11' },
      { areaCode: 'SP-07', locationCode: '07-03' }, { remainingKg: 24119 }, { frozenQty: 1 }, { eligible: false },
    ]) expect(canReserve({ ...storage, ...change }, line)).toBe(false);
    expect(canReserve({ ...storage, areaCode: 'SP-07', locationCode: '07-03' }, { ...line, warehouseCode: 'OTHER' })).toBe(true);
    expect(prepareExchange(task, active, reserve, cfg).pending?.op).toBe('reserve');
  });
  it('同号异跨的候选不能按货位号取第一行', async () => {
    const candidates = [storage, { ...storage, areaCode: 'SP-07' }];
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response(candidates)));
    const [entry] = await performExchange(task, state, { ...x, candidates: undefined },
      { task: task.id, action: 'candidates' }, cfg);
    expect(entry.exchange?.error).toContain('重复货位');
    expect(entry.exchange?.candidates).toBeUndefined();
    expect(() => prepareExchange(task, { ...active, exchange: { ...x, candidates } }, reserve, cfg)).toThrow(/重复/);
  });
  it('预留跨位被替换时留下原请求，重查恢复后才允许使用', async () => {
    const sent = prepareExchange(task, active, reserve, cfg);
    const ok = { ...source, ...sent.pending!.body, current: storage };
    const mock = vi.fn().mockResolvedValueOnce(response({ ...ok, current: { ...storage, areaCode: 'SP-07' } }))
      .mockResolvedValueOnce(response({ ...ok, current: null })).mockResolvedValueOnce(response(ok));
    vi.stubGlobal('fetch', mock);
    const [bad] = await performExchange(task, active, sent, reserve, cfg);
    expect(bad.exchange?.error).toContain('跨位');
    expect(bad.exchange?.hold).toBeUndefined();
    expect(bad.exchange?.pending).toEqual(sent.pending);
    expect(bad.exchange?.positionConflict).toBe(true);
    const retry = { task: task.id, action: 'retry' as const };
    const check = prepareExchange(task, { ...active, exchange: bad.exchange }, retry, cfg);
    const [missing] = await performExchange(task, active, check, retry, cfg);
    expect(missing.exchange?.positionConflict).toBe(true);
    expect(missing.exchange?.hold).toBeUndefined();
    const recheck = prepareExchange(task, { ...active, exchange: missing.exchange }, retry, cfg);
    const [recovered] = await performExchange(task, active, recheck, retry, cfg);
    expect(recovered.exchange?.hold?.locationCode).toBe('01-03');
    expect(recovered.exchange?.positionConflict).toBeUndefined();
    expect(mock.mock.calls.map((r) => r[1].method)).toEqual(['POST', 'GET', 'GET']);
    const pinned = { ...recovered.exchange!, hold: { ...recovered.exchange!.hold!, current: null } };
    expect(trialHoldIssue(pinned)).toBe('');
    expect(trialHoldIssue({ ...pinned, candidates: [] })).toContain('跨位依据');
  });
});

describe('WMS 20261222.1 回传样例（禁止连接公共实例）', () => {
  it('整行 24120 kg 预留转绑定，临时量清零后仍按原行分配 12 捆', async () => {
    const mock = vi.fn().mockResolvedValueOnce(response(source)).mockResolvedValueOnce(response(bound.response));
    vi.stubGlobal('fetch', mock);
    const [r] = await performExchange(task, state, pending, { task: task.id, action: 'reserve' }, cfg);
    expect(r.exchange?.error).toBeUndefined();
    expect(r.exchange?.hold?.reservedQty).toBe(12);
    const [b] = await performExchange(task, state, r.exchange!, { task: task.id, action: 'recheck' }, cfg);
    expect(b.exchange?.error).toBeUndefined();
    expect(b.exchange?.hold).toMatchObject({ state: 'BOUND', reservedQty: 0, current: { eligible: false } });
    const s = { ...state, exchange: b.exchange, active: true, accepted: true };
    expect(exchangeFields(s)).toMatchObject({
      分配量: '12',
      确认号: source.reservationId,
      货位: source.locationCode,
    });
    for (const action of ['release', 'reserve'] as const)
      expect(() => prepareExchange(task, s, { task: task.id, action }, cfg)).toThrow();
    expect(mock.mock.calls[1][0]).toBe(cfg.url + fixture.basePath + bound.path);
  });
  it.each([
    [held.response, 0],
    [bound.response, 7],
  ] as const)('拒绝未绑定零预留及异常的部分绑定数量', async (raw, qty) => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response({ ...raw, reservedQty: qty })));
    const [result] = await performExchange(task, state, pending, { task: task.id, action: 'reserve' }, cfg);
    expect(result.exchange?.error).toContain('预留数量');
  });
  it('按指令和预留号取回同一出库单，分两笔实际记账', async () => {
    const out = status.response.line! as Line;
    const o = { ...templates[3], id: out.workOrderId, quantity: out.quantity };
    const order = status.response.acceptance! as Acceptance;
    const x: Exchange = {
      warehouse: cfg.exchangeWarehouse,
      line: out,
      order,
      hold: {
        state: 'BOUND',
        reservationId: order.reservationId!,
        reservedQty: 0,
        expiresAt: source.expiresAt!,
        line: out,
        locationCode: status.response.entries![0].locationCode,
      },
    };
    const mock = vi
      .fn()
      .mockResolvedValueOnce(response(status.response))
      .mockResolvedValueOnce(response(performance.response))
      .mockResolvedValueOnce(response([]));
    vi.stubGlobal('fetch', mock);
    const read = async (cmd: Omit<RequestEx, 'task'>) =>
      (await performExchange(o, progress(o, []), x, { task: o.id, ...cmd }, cfg))[0].exchange!;
    expect((await read({ action: 'status' })).progress).toContain('实发 4');
    const result = await read({ action: 'performance', kind: 'RESERVATION' });
    expect(result.error).toBeUndefined();
    expect(result.performance?.entries.map((e) => e.quantity)).toEqual([1, 3]);
    expect(result.performance?.remainingQty).toBe(0);
    expect(mock.mock.calls.slice(0, 2).map((r) => r[0])).toEqual(
      [status, performance].map((e) => cfg.url + fixture.basePath + e.path),
    );
  });
  it('实例不符或缺失时，不用未知实例的响应确认或重发', () => {
    expect(() => verifyInstance(Response.json({}), cfg)).toThrow(/实例/);
    expect(() =>
      verifyInstance(new Response(null, { status: 404, headers: { 'X-WMS-Instance': 'wrong' } }), cfg),
    ).toThrow(/实例/);
    expect(() => verifyInstance(response({}), cfg)).not.toThrow();
  });
});
