import { it, expect } from 'vitest';
import { templates, withWarehouse } from './routes';
import { decide } from './engine';
import { progress, type Entry } from './workflow';
import { operations } from './actions';
import { warehouseWait } from './warehouse';
import { warehouse } from './catalog';
import { prepareWarehouse, inboundEvent, applyWarehouse, requestFor } from '../../scripts/process-wms';
import { processRead } from '../../scripts/process-reads';

const cfg = {
  company: 'demo',
  owner: 'demo',
  goods: { 钢筋: 'steel' },
  url: 'http://127.0.0.1:18086',
  send: '',
  receive: '',
};
function setup() {
  const [t] = withWarehouse([templates[2]], { ui: cfg.url, goods: cfg.goods });
  const base = { task: t.id, index: 0, node: 0 };
  const entries: Entry[] = decide(t, [], {
    ...base,
    system: '工艺管理系统',
    action: '受理任务',
    data: { 答复原因: '已核实' },
  });
  const dispatch = {
    ...base,
    system: warehouse,
    action: '派发仓储入库',
    data: { 物料编码: 'steel', 预计到达时间: '2026-12-18T08:00' },
  };
  const [q] = decide(t, entries, dispatch);
  prepareWarehouse(t, q, entries, cfg);
  entries.push(q);
  const confirm = inboundEvent.parse({
    schemaVersion: '1.0',
    eventId: 'c1',
    taskId: q.wms!.id,
    version: 1,
    sequence: 1,
    eventType: 'WAREHOUSE_CONFIRMED',
    occurredAt: new Date().toISOString(),
    companyCode: 'demo',
    ownerCode: 'demo',
    warehouseCode: 'W1',
    wmsOrderCode: 'R1',
    lines: [],
  });
  const line = { lineId: '01', goodCode: 'steel', unit: '捆', receivedDelta: 5, receivedQty: 5, remainingQty: 7 };
  const partial = inboundEvent.parse({
    ...confirm,
    eventId: 'p',
    sequence: 2,
    eventType: 'PARTIALLY_RECEIVED',
    receiptOperationCode: 'r1',
    lines: [line],
  });
  const full = inboundEvent.parse({
    ...partial,
    eventId: 'f',
    sequence: 3,
    eventType: 'FULLY_RECEIVED',
    receiptOperationCode: 'r2',
    lines: [{ ...line, receivedDelta: 7, receivedQty: 12, remainingQty: 0 }],
  });
  const accept = (event: typeof confirm) => {
    const e = applyWarehouse(t, entries, event, cfg);
    if (e) entries.push(e);
    return e;
  };
  return { t, entries, dispatch, q, confirm, partial, full, accept };
}
it('派单锁定原单、重试沿用原请求，等待确认期间禁止本地跳过', () => {
  const { t, entries, q, dispatch } = setup();
  expect(requestFor(t, q)).toMatchObject({
    workOrderId: t.id,
    lines: [{ goodCode: 'steel', plannedQty: 12, unit: '捆' }],
  });
  expect(() => decide(t, entries, dispatch)).toThrow();
  expect(operations(t, entries, progress(t, entries)).some((o) => o.action === '仓储确认')).toBe(false);
  entries.push({ ...q, action: '仓储联动回执', wms: { ...q.wms!, status: 'FAILED' } });
  const [r] = decide(t, entries, { ...dispatch, action: '重试仓储派发', data: {} });
  prepareWarehouse(t, r, entries, cfg);
  expect(requestFor(t, r)).toEqual(requestFor(t, q));
});
it('分批回执、乱序与重复投递，全部收齐后才解锁记账', () => {
  const { t, entries, confirm, partial, full, accept } = setup();
  expect(() => accept(partial)).toThrow(/前序/);
  accept(confirm);
  expect(accept(confirm)).toBeUndefined();
  expect(() => accept({ ...confirm, warehouseCode: 'W2' })).toThrow(/冲突/);
  accept(partial);
  const state = progress(t, entries);
  const booking = { ...state, current: { ...state.current!, title: '仓储实收' } };
  expect(warehouseWait(booking)).toContain('已收 5');
  expect(operations(t, entries, booking).some((o) => o.action === '协同回执')).toBe(false);
  accept(full);
  expect(accept(partial)).toBeUndefined();
  expect(warehouseWait({ ...booking, wms: progress(t, entries).wms })).toBe('');
  expect(processRead('executions', [t], entries)).toMatchObject([{ taskId: t.id, receivedQty: 12 }]);
  expect(processRead('timeline', [t], entries, t.id)).toHaveLength(entries.length);
  expect(JSON.stringify(processRead('active-orders', [t], entries))).not.toContain('回执原文');
});
it('拒绝跨货主、错单、错料、错误单位、超量和凭据复用', () => {
  const { confirm, partial, full, accept } = setup();
  expect(() => accept({ ...confirm, ownerCode: 'other' })).toThrow(/货主/);
  accept(confirm);
  expect(() => accept({ ...partial, wmsOrderCode: 'R2' })).toThrow(/单据/);
  for (const field of [{ unit: '吨' }, { goodCode: 'other' }, { receivedQty: 20 }, { lineId: '02' }]) {
    expect(() => accept({ ...partial, lines: [{ ...partial.lines[0], ...field }] })).toThrow(/物料行/);
  }
  accept(partial);
  expect(() => accept({ ...full, receiptOperationCode: 'r1' })).toThrow(/凭据/);
});
it('仓储差异挂起工单，孪生关联异常编号', () => {
  const { t, entries, confirm, accept } = setup();
  accept({ ...confirm, eventType: 'EXCEPTION' });
  expect(progress(t, entries).held).toBe(true);
  expect(processRead('executions', [t], entries)).toMatchObject([
    {
      blocked: true,
      exceptionOwner: 'WMS',
      exceptionId: null,
      exception: { owner: 'WMS', eventId: 'c1' },
    },
  ]);
});
