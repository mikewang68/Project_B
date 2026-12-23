import type { Task, Data } from './routes';
import type { State } from './workflow';

export type Line = {
  companyCode: string;
  ownerCode: string;
  warehouseCode: string;
  workOrderId: string;
  planId: string;
  lineId: string;
  purpose: 'IN' | 'OUT';
  goodCode: string;
  batchCode: string;
  specification: string;
  unit: string;
  quantity: number;
  stationCode: string;
  weightKg?: number;
};
export type Candidate = {
  areaCode: string;
  locationCode: string;
  availableQty: number;
  allocatedQty: number;
  frozenQty: number;
  eligible: boolean;
  reason: string;
  remainingKg?: number | null;
  warning?: string | null;
};
export type Reserve = { reservationId: string; line: Line; locationCode: string };
export type Hold = Reserve & {
  state: 'HELD' | 'BOUND' | 'RELEASED' | 'EXPIRED';
  reservedQty: number;
  expiresAt: string;
  current?: Candidate | null;
  reason?: string | null;
  holdOperation?: string | null;
};
export type Instruction = {
  instructionId: string;
  line: Line;
  reservationId: string;
  plateNo: string;
  requirements: string;
};
export type Acceptance = {
  instructionId: string;
  lineId: string;
  status: 'ACCEPTED' | 'SHORTAGE' | 'REJECTED';
  reason: string;
  reservationId?: string | null;
  wmsOrderCode?: string | null;
};
export type Posting = {
  transactionId: number;
  operationCode: string;
  lineId: string;
  locationCode: string;
  quantity: number;
  occurredAt: string;
  sourceCode?: string | null;
  ticketNo?: string | null;
};
export type Performance = {
  actualQty: number;
  remainingQty: number;
  pickedQty?: number;
  entries: Posting[];
  review?: string | null;
  state: string;
  measurementSource?: string | null;
  nextCandidate?: string | null;
  silo?: {
    locationCode: string;
    warning?: string | null;
    levelM?: number | null;
    measuredKg?: number | null;
    updatedAt?: string | null;
  } | null;
};
export type Issue = {
  workOrderId: string;
  planId: string;
  lineId: string;
  locationCode: string;
  frozenQty: number;
  countId?: number | null;
  differenceQty?: number | null;
  countState?: string | null;
};
export type Pending =
  | { op: 'reserve'; body: Reserve }
  | { op: 'outbound'; body: Instruction }
  | { op: 'release'; body: Reserve };
export type Exchange = {
  warehouse: string;
  candidateRequestId?: string;
  positionConflict?: boolean;
  line?: Line;
  candidates?: Candidate[];
  hold?: Hold;
  pending?: Pending;
  error?: string;
  order?: Acceptance;
  performance?: Performance;
  issues?: Issue[];
  checked?: string;
  delivery?: string;
  progress?: string;
};
export type QueryKind = 'TASK' | 'INSTRUCTION' | 'RESERVATION' | 'ORDER';
export type RequestEx = {
  task: string;
  action:
    | 'candidates'
    | 'reserve'
    | 'release'
    | 'outbound'
    | 'retry'
    | 'reservation'
    | 'recheck'
    | 'status'
    | 'performance'
    | 'exceptions';
  params?: Data;
  kind?: QueryKind;
};
export const supported = (t: Task) => ['TL-1201', 'TL-1203', 'FY-1204'].includes(t.template);
export const steelOut = (t: Task) => t.template === 'FY-1204';
export const mappedGood = (t: Task) =>
  t.wms?.goods[t.info.钢种 + '|' + t.info.规格] || t.wms?.goods[t.info.钢种 || t.info.料种] || '';
export const issueBlocked = (x: Exchange) =>
  x.issues?.some(
    (i) => i.frozenQty > 0 || i.countState === 'PENDING' || (!!i.differenceQty && i.countState !== 'POSTED'),
  );
export const liveHold = (x: Exchange) => x.hold?.state === 'HELD' && Date.parse(x.hold.expiresAt) > Date.now();
// 绑定后 WMS 将临时预留清零，已分配数量仍以原行数量为准。
export const assignedQty = (hold: Hold) => (hold.state === 'BOUND' ? hold.line.quantity : hold.reservedQty);
// 仅限 WMS 20261223 回执的隔离样例。业务工位、设备别名、编码尾号均不能作为跨位依据。
export const steelTrial = (l?: Line) =>
  l?.companyCode === 'LAB' && l.ownerCode === 'LAB-A' && l.warehouseCode === 'LAB-01' &&
  l.goodCode === 'R16' && l.unit === '捆';
export const firstBay = { area: 'SP-01', storage: '01-03', transfer: '01-11' } as const;
export function positionIssue(c: Pick<Candidate, 'areaCode' | 'locationCode'>, line: Line) {
  if (!steelTrial(line)) return '';
  if (c.locationCode === firstBay.transfer || c.locationCode === '07-11') return '转接区仅作交接，禁止预留';
  if (c.areaCode === 'SP-07' || c.locationCode === '07-03') return '07 跨待独立会签，禁止混用首单';
  return c.areaCode === firstBay.area && c.locationCode === firstBay.storage
    ? '' : '本轮仅核对 SP-01 / 01-03，请重新查候选或联系仓储';
}
export function trialHoldIssue(x: Exchange) {
  if (x.positionConflict) return '预留返回跨位与候选不符，请按原号核查';
  const h = x.hold;
  if (!h || !steelTrial(h.line) || !['HELD', 'BOUND'].includes(h.state)) return '';
  const c = h.current ?? x.candidates?.find((row) => row.locationCode === h.locationCode);
  if (!c || c.locationCode !== h.locationCode) return '缺少仓储原跨位依据，请复查预留';
  return positionIssue(c, h.line);
}
export const canReserve = (c: Candidate, line: Line) =>
  !positionIssue(c, line) &&
  c.eligible &&
  !c.frozenQty &&
  (line.weightKg === undefined || (c.remainingKg != null && c.remainingKg >= line.weightKg));
export const isBooking = (s: State) => ['仓储实发', '仓储实收', '入仓记账'].includes(s.current?.title || '');
export function exchangeWait(s: State) {
  const x = s.exchange;
  if (!x) return '';
  if (x.pending) return '仓储请求待核对，请按原号查询后重试';
  if (issueBlocked(x)) return '仓储冻结或盘点差异待复核';
  if (x.error) return '仓储操作未完成，请核对后重新查询';
  const blocked = trialHoldIssue(x);
  if (blocked) return blocked;
  if (s.matched.length && x.hold?.state !== 'BOUND') return '仓储绑定状态已变化，请核对原单';
  if (s.index === 0) {
    if (s.wms?.order || x.order?.status === 'ACCEPTED') {
      if (x.hold?.state !== 'BOUND') return '请复查预留，确认仓储单已绑定货位';
    } else if (!s.wms || s.wms.status === 'REJECTED') {
      if (x.hold?.state === 'HELD' && !liveHold(x)) return '原预留已到期，请先复查预留再重新匹配';
      if (!liveHold(x)) return '请查询候选仓位并确认预留';
      if (s.current?.title === '钢材出库指令') return '已预留，请向仓储派发钢材出库指令';
    }
  }
  if (isBooking(s)) {
    const p = x.performance;
    if (
      !p ||
      p.remainingQty ||
      !p.entries.length ||
      !x.checked ||
      p.actualQty !== s.amount ||
      (x.line?.purpose === 'IN' && (s.wms?.status !== 'FULLY_RECEIVED' || p.state !== 'FULLY_RECEIVED')) ||
      (x.line?.purpose === 'OUT' && p.state !== 'COMPLETED')
    )
      return '请回查仓储实绩和异常，全部记账后再核验';
  }
  return '';
}
export function exchangeFields(s: State): Data {
  const x = s.exchange,
    l = x?.line,
    h = x?.hold;
  if (!x || !l || !h) return {};
  const powder = l.unit === 't';
  if (s.current?.page === 'split' && h.state === 'BOUND') {
    return {
      确认号: h.reservationId,
      分配量: String(assignedQty(h)),
      目标工位: l.stationCode,
      // 转接区由工艺侧按仓储核对表锁定，仅用于隔离模拟，不能据此推定现场库位或围栏。
      ...(l.purpose === 'IN' && steelTrial(l) && !trialHoldIssue(x) ? { 转接区: firstBay.transfer } : {}),
      ...(powder ? { 筒仓: h.locationCode } : { 货位: h.locationCode }),
      ...(l.purpose === 'OUT' ? { 出库单: x.order!.wmsOrderCode! } : {}),
      来源事件号: 'GY-RES-' + h.reservationId,
      原始凭据: h.holdOperation || h.reservationId,
    };
  }
  if (isBooking(s) && !exchangeWait(s)) {
    const p = x.performance!,
      last = p.entries.at(-1)!;
    const order = x.order?.wmsOrderCode || s.wms!.order!;
    return {
      仓储单号: order,
      记账行: p.entries.map((e) => e.transactionId).join(','),
      记账凭据: p.entries.map((e) => e.operationCode).join(','),
      数量: String(p.actualQty),
      单位: s.facts.单位,
      原始凭据: last.operationCode,
      来源事件号: 'GY-POST-' + last.transactionId,
      发生时间: last.occurredAt,
      ...(powder
        ? { 筒仓: h.locationCode }
        : l.purpose === 'IN'
          ? { 实际位置: h.locationCode }
          : { 出库单: order, 货位: h.locationCode }),
    };
  }
  return {};
}
