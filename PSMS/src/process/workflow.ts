import { latestLink, type WarehouseLink } from './warehouse';
import { flows, type Node } from './catalog';
import { type Data, type Task } from './routes';
import type { Assignment } from './dispatch';
export type { Task };
export type Entry = {
  task: string;
  index: number;
  action: string;
  note: string;
  time: string;
  node?: number;
  system?: string;
  data?: Data;
  voucher?: string;
  operator?: string;
  assignment?: Assignment;
  quantity?: number;
  advance?: boolean;
  incident?: string;
  fault?: string;
  origin?: string;
  code?: string;
  restart?: boolean;
  wms?: WarehouseLink;
  exchange?: import('./exchange').Exchange;
  exchangeWarehouse?: string;
  scs?: import('./scs').SafetyState;
  ehms?: import('../../scripts/process-ehms').HealthEvent;
  revocation?: { eventId: string; permitId: string; payload: string };
};
export const storageKey = 'psms.process.demo.v2';
export function readEntries(): Entry[] {
  return JSON.parse(localStorage.getItem(storageKey) ?? localStorage.getItem('psms.process.demo.v1') ?? '[]');
}
export const round = (n: number) => Number(n.toFixed(3));
export const isLoad = (n?: Node) =>
  !!n && ['翻箱卸料入仓', '库底定量装车', '桥机实际入库', '桥机取货与摆放'].includes(n.title);
export const isMachine = (n?: Node) => n?.dispatch && n.page === 'devices';
export function progress(t: Task, entries: Entry[], now = Date.now()) {
  const history = entries.filter((e) => e.task === t.id);
  const linked = history.find((e) => e.exchangeWarehouse)?.exchangeWarehouse;
  const exchange =
    history.filter((e) => e.exchange).at(-1)?.exchange ??
    (linked ? ({ warehouse: linked } as import('./exchange').Exchange) : undefined);
  const stages = flows[t.template];
  let accepted = false,
    finished = false,
    closed = '',
    index = 0,
    received = 0,
    amount = 0,
    cleared = false;
  let alarm: Entry | undefined,
    sent: Entry | undefined,
    taken = false,
    running = false;
  let matched: Entry[] = [],
    loaded: Entry[] = [],
    books: Entry[] = [],
    legacyResults = 0;
  let query = false,
    rematch = false,
    pendingChange = '',
    supplement = false;
  const facts: Data = { ...t.info, 单位: t.unit, 关联工单: t.id, 原卸车单: t.info.原单号 };
  for (const e of history) {
    if (e.action === '围栏业务信号' && e.scs?.indoor && !e.scs.enabled) {
      for (const key of [
        '许可号',
        '许可状态',
        '许可到期',
        '许可区域',
        '清场结论',
        '清场范围',
        '设备编号',
        '状态到期',
      ])
        delete facts[key];
    }
    if (e.action === '围栏业务信号' && e.scs?.indoor && e.scs.enabled && e.scs.binding)
      facts.设备编号 = e.scs.binding.deviceId;
    if ((e.wms || e.exchange || e.scs || e.revocation) && !e.fault) continue;
    if (e.action === '受理任务' || e.action === '受理变更') accepted = true;
    if (e.action === '核对变更') pendingChange = e.origin!;
    if (e.action === '保留原单') pendingChange = '';
    if (['已被替代', '拒绝任务', '确认撤销', '已撤销'].includes(e.action)) {
      closed = e.action;
      pendingChange = '';
    }
    if ((e.action === '结果签收' && ++legacyResults === 2) || e.action === '反馈并归档') finished = true;
    if (e.action === '派发子任务') {
      sent = e;
      taken = false;
      running = false;
    }
    if (e.action === '子系统接单') taken = true;
    if (e.action === '设备运行') running = true;
    if (e.action === '暂停核查' || e.fault) {
      alarm = e;
      cleared = false;
      query = false;
    }
    if (e.action === '查询原单') query = true;
    if (e.action === '处置确认') cleared = true;
    if (e.action === '复核恢复') {
      alarm = undefined;
      cleared = false;
      query = false;
      if (e.restart) {
        sent = undefined;
        taken = false;
        running = false;
      }
      if (e.data?.恢复方式 === '补记原结果') supplement = true;
    }
    if (e.action === '重新匹配') {
      matched = [];
      rematch = true;
      sent = undefined;
      taken = false;
      running = false;
      cleared = false;
    }
    if (e.fault) continue;
    if (e.action === '复核恢复' && e.data?.实物位置) facts.实际位置 = e.data.实物位置;
    if (
      e.data &&
      !['暂停核查', '处置确认', '查询原单', '巡检登记', '追加更正', '迟到事件', '核对变更'].includes(e.action)
    )
      Object.assign(facts, e.data);
    if (e.action === '仓储确认') {
      matched.push(e);
      if (e.advance || e.data?.配齐 === '是') rematch = false;
    }
    if (e.code === '仓储实发') books.push(e);
    if (e.quantity && ['分批报工', '协同回执', '补记原结果', '受理变更'].includes(e.action)) {
      amount = round(amount + e.quantity);
      loaded.push(e);
    }
    if (e.advance || e.action === '完成交接') {
      if (e.action === '完成交接' || ++received >= stages[index]?.length) {
        index++;
        received = 0;
      }
    }
    if (e.advance || e.quantity || e.action === '完成交接') {
      sent = undefined;
      taken = false;
      running = false;
      supplement = false;
    }
  }
  const current = stages[index]?.[received] as Node | undefined;
  const remaining = round(t.quantity - amount);
  const allocation = round(matched.reduce((sum, e) => sum + Number(e.data!.分配量), 0));
  const used = (slot: string) =>
    round(
      loaded
        .filter((e) => e.data?.货位 === slot && history.indexOf(e) > history.indexOf(matched[0]))
        .reduce((n, e) => n + (e.quantity || 0), 0),
    );
  const available = matched
    .map((e) => ({ slot: e.data!.货位, left: round(+e.data!.分配量 - used(e.data!.货位)) }))
    .filter((r) => r.left > 0);
  const resource = matched
    .map(
      (e) => e.data!.筒仓 || [e.data!.库位 && e.data!.库位 + '号库位', e.data!.货位].filter(Boolean).join(' / '),
    )
    .join('、');
  const historic = history.some((e) => e.action === '结果签收' || e.action === '完成交接');
  const active = accepted && !finished && !closed && !pendingChange;
  const expired = (key: string) => !!facts[key] && Date.parse(facts[key]) <= now;
  const expiry =
    active && remaining > 0 && !alarm && !rematch
      ? matched.some((e) => Date.parse(e.data!.预留到期) <= now)
        ? '预留过期'
        : expired('许可到期')
          ? '许可过期'
          : expired('状态到期')
            ? '设备状态过期'
            : ''
      : '';
  const held = !!(expiry || alarm);
  if (remaining > 0 && matched.some((r) => Date.parse(r.data!.预留到期) <= now)) cleared = false;
  const bindPlate = t.template === 'FY-1202' && !facts.车牌 && index > 0;
  return {
    exchange,
    historic,
    wms: latestLink(history),
    accepted,
    index,
    received,
    history,
    current,
    amount,
    remaining,
    finished,
    closed,
    held,
    alarm,
    expiry,
    cleared,
    query,
    active,
    facts,
    matched,
    resource,
    allocation,
    available,
    loaded,
    books,
    sent,
    taken,
    running,
    pendingChange,
    rematch,
    supplement,
    bindPlate,
  };
}
export type State = ReturnType<typeof progress>;
export function nextPage(t: Task, entries: Entry[]) {
  const s = progress(t, entries);
  if (s.finished || s.closed) return 'records';
  if (!s.active) return 'tasks';
  if (s.rematch) return 'split';
  if (s.held) return s.cleared ? 'recovery' : 'exceptions';
  if (s.bindPlate) return 'orders';
  return s.current?.page ?? 'results';
}
