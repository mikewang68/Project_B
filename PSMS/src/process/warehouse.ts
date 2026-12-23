import { exchangeWait, exchangeFields } from './exchange';
import type { Entry, State } from './workflow';
import type { Data, Task } from './routes';

export type WarehouseOptions = { ui: string; exchangeWarehouse?: string; goods: Record<string, string> };
export type WarehouseStatus =
  | 'QUEUED'
  | 'FAILED'
  | 'REJECTED'
  | 'WAITING_WAREHOUSE'
  | 'WAREHOUSE_CONFIRMED'
  | 'PARTIALLY_RECEIVED'
  | 'FULLY_RECEIVED'
  | 'EXCEPTION';
export type WarehouseLink = {
  id: string;
  status: WarehouseStatus;
  sequence: number;
  good: string;
  line: string;
  received: number;
  warehouse?: string;
  order?: string;
  operation?: string;
  event?: string;
  occurred?: string;
};
export const warehouseStatus: Record<WarehouseStatus, string> = {
  QUEUED: '待发送',
  FAILED: '发送结果待核对',
  REJECTED: '仓储拒收',
  WAITING_WAREHOUSE: '仓储已接单，待确认目的仓',
  WAREHOUSE_CONFIRMED: '已确认目的仓，待收货',
  PARTIALLY_RECEIVED: '部分收货',
  FULLY_RECEIVED: '已收齐',
  EXCEPTION: '仓储异常',
};
export const isInbound = (task: Task) => task.template === 'TL-1201' || task.template === 'TL-1203';
export function latestLink(history: Entry[]) {
  return history.filter((e) => e.wms).at(-1)?.wms;
}
export function needsWarehouse(task: Task, s: State) {
  return isInbound(task) && (!!s.wms || (!!task.wms && s.index === 0 && !s.historic));
}
export const booking = (s: State) => ['仓储实收', '入仓记账'].includes(s.current?.title || '');
export function warehouseEvidence(s: State): Data {
  if (s.exchange) return exchangeFields(s);
  const w = s.wms;
  if (!w || w.status !== 'FULLY_RECEIVED' || !booking(s)) return {};
  return {
    仓储单号: w.order!,
    记账行: w.line,
    记账凭据: w.operation!,
    数量: String(w.received),
    单位: s.facts.单位,
    原始凭据: w.operation!,
    来源事件号: 'GY-' + w.event!,
    发生时间: w.occurred!,
  };
}
export function warehouseWait(s: State) {
  const ex = exchangeWait(s);
  if (ex) return ex;
  const w = s.wms;
  if (!w) return '';
  if (w.status === 'EXCEPTION') return '仓储异常，核对原单';
  if (s.index === 0 && !w.order && !['FAILED', 'REJECTED'].includes(w.status)) return warehouseStatus[w.status];
  if (booking(s) && w.status !== 'FULLY_RECEIVED')
    return '等待仓储实收回执，已收 ' + w.received + ' ' + s.facts.单位;
  return '';
}
