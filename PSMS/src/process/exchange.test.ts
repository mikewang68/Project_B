import { describe, expect, it } from 'vitest';
import f from '../../scripts/fixtures/wms-20261221.json';
import { prepareExchange, verifiedPerformance } from '../../scripts/process-exchange';
import { exchangeWait, issueBlocked, type Exchange, type Line } from './exchange';
import { progress } from './workflow';
import { templates } from './routes';
import { decide } from './engine';

const cfg = {
  company: 'LAB',
  owner: 'LAB-A',
  exchangeWarehouse: 'LAB-01',
  url: 'https://example.invalid',
  send: '',
  receive: '',
  goods: { '钢筋|HRB400E Φ16': 'R16' },
};
const line = f.outEvidence.line as Line;
const task = {
  ...templates[3],
  id: line.workOrderId,
  quantity: line.quantity,
  info: { ...templates[3].info, 原单号: line.planId, 规格: line.specification, 批次: line.batchCode },
  wms: { ...cfg, ui: cfg.url },
};
const accepted = decide(task, [], {
  task: task.id,
  action: '受理任务',
  index: 0,
  node: 0,
  system: '工艺管理系统',
  data: { 答复原因: '联调' },
});
const state = progress(task, accepted);
const x: Exchange = {
  warehouse: 'LAB-01',
  line,
  hold: { ...f.hold, line, state: 'BOUND' },
  order: { ...f.dispatch.acceptance, status: 'ACCEPTED' },
};
describe('WMS 20261221.1 工艺侧校验', () => {
  it('原始脱敏实绩以已记账 1+3 捆结算，重复查询不会累加', () => {
    const p = verifiedPerformance(f.outEvidence, state, x);
    expect(p.actualQty).toBe(4);
    expect(verifiedPerformance(f.outEvidence, state, { ...x, performance: p })).toEqual(p);
    expect(p.entries.map((e) => e.transactionId)).toEqual([165, 166]);
  });
  it('货主、批次、指令、实际货位和流水必须与原单一致', () => {
    const a = f.outEvidence;
    for (const bad of [
      { line: { ...a.line, ownerCode: 'other' } },
      { line: { ...a.line, batchCode: 'other' } },
      { acceptance: { ...a.acceptance, instructionId: 'other' } },
      { remainingQty: 2 },
      { entries: a.entries.map((e) => ({ ...e, locationCode: 'wrong' })) },
      { entries: a.entries.map((e) => ({ ...e, transactionId: 1 })) },
    ]) {
      expect(() => verifiedPerformance({ ...a, ...bad }, state, x)).toThrow();
    }
  });
  it('已记账流水不得在后续查询中消失', () => {
    const p = verifiedPerformance(f.outEvidence, state, x);
    expect(() =>
      verifiedPerformance(
        { ...f.outEvidence, entries: f.outEvidence.entries.slice(0, 1), actualQty: 1, remainingQty: 3 },
        state,
        { ...x, performance: p },
      ),
    ).toThrow(/已记账流水/);
  });
  it('有预留的工单不能靠手填回执绕过真实仓储出库', () => {
    expect(state.exchange?.warehouse).toBe('LAB-01');
    for (const action of ['派发子任务', '子系统接单', '协同回执', '仓储确认']) {
      expect(() =>
        decide(task, accepted, { task: task.id, index: 0, node: 0, system: '装卸区仓储系统', action, data: {} }),
      ).toThrow();
    }
  });
  it('按原单限定物料与预留，过期、冻结及盘点待核均不可发货', () => {
    const held: Exchange = {
      ...x,
      order: undefined,
      hold: { ...x.hold!, state: 'HELD', expiresAt: new Date(0).toISOString() },
    };
    expect(exchangeWait({ ...state, exchange: held })).toContain('到期');
    expect(() =>
      prepareExchange(
        task,
        { ...state, exchange: held },
        { task: task.id, action: 'outbound', params: { requirements: '核对' } },
        cfg,
      ),
    ).toThrow(/期限/);
    expect(() =>
      prepareExchange(task, state, { task: task.id, action: 'candidates', params: { goodCode: 'R20' } }, cfg),
    ).toThrow(/物料/);
    expect(issueBlocked({ ...x, issues: f.countDifference })).toBe(true);
    expect(issueBlocked({ ...x, issues: f.affected })).toBe(true);
  });
  it('计量测点与实收分开，以粉料入库流水和原始回调对账', () => {
    const inbound = {
      warehouse: 'LAB-01',
      line: f.siloHold.line as Line,
      hold: { ...f.siloHold, state: 'BOUND' as const, line: f.siloHold.line as Line },
    };
    const wms = {
      id: f.ASH.task.taskId,
      order: f.ASH.orderCode,
      operation: f.ashEvidence.entries[0].operationCode,
      received: 20,
      sequence: 2,
      good: 'ASH',
      line: '01',
      status: 'FULLY_RECEIVED' as const,
    };
    const s = { ...state, wms, history: [{ ...accepted[0], wms, data: { 本次实收: '20' } }] };
    const p = verifiedPerformance(f.ashEvidence, s, inbound);
    expect([p.actualQty, p.silo?.measuredKg, p.measurementSource]).toEqual([20, 0, 'SIMULATED_SENSOR']);
    expect(() => verifiedPerformance(f.ashEvidence, { ...s, history: [] }, inbound)).toThrow(/回调/);
  });
});
