import { liveHold, mappedGood, trialHoldIssue } from '../src/process/exchange';
import { createServer } from 'node:http';
import { randomUUID, timingSafeEqual } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { z } from 'zod';
import { warehouse } from '../src/process/catalog';
import { progress, type Entry, type Task } from '../src/process/workflow';
import { warehouseStatus, type WarehouseLink } from '../src/process/warehouse';

const id = z.string().trim().min(1).max(96);
const count = z.number().int().min(0).max(999999999);
const origin = z.string().refine((value) => {
  try {
    const u = new URL(value);
    return (
      u.origin === value && (u.protocol === 'https:' || (u.hostname === '127.0.0.1' && u.protocol === 'http:'))
    );
  } catch {
    return false;
  }
});
const settings = z
  .object({
    url: origin,
    ui: origin.optional(),
    exchangeWarehouse: id.max(64).optional(),
    expectedInstance: id.optional(),
    callbackPort: z.number().int().min(1024).max(65535).optional(),
    send: z.string().regex(/^[!-~]{32,256}$/),
    receive: z.string().regex(/^[!-~]{32,256}$/),
    company: id,
    owner: id,
    goods: z.record(z.string(), id),
  })
  .refine((c) => c.send !== c.receive, '仓储收发凭据必须不同');
export type Config = z.infer<typeof settings>;
export function verifyInstance(response: Response, cfg: Config) {
  // 404 可能触发原号补发，因此也必须先核实实例。
  if (
    cfg.expectedInstance &&
    (response.ok || response.status === 404) &&
    response.headers.get('X-WMS-Instance') !== cfg.expectedInstance
  )
    throw Error('仓储实例标识缺失或不符，请核对网关、测试实例及原单后再办理');
}
export function readWarehouseConfig() {
  const file = process.env.GY_WMS_CONFIG;
  if (!file) return;
  try {
    return settings.parse(JSON.parse(readFileSync(file, 'utf8')));
  } catch {
    throw Error('本机 WMS 配置无效，请检查服务地址、收发凭据、公司和货主');
  }
}
export const inboundEvent = z
  .object({
    schemaVersion: z.literal('1.0'),
    eventId: id,
    taskId: id,
    version: z.literal(1),
    sequence: count.positive(),
    eventType: z.enum(['WAREHOUSE_CONFIRMED', 'PARTIALLY_RECEIVED', 'FULLY_RECEIVED', 'EXCEPTION']),
    occurredAt: z.string().datetime({ offset: true }),
    companyCode: id,
    ownerCode: id,
    warehouseCode: id,
    wmsOrderCode: id,
    receiptOperationCode: id.nullish(),
    lines: z
      .array(
        z
          .object({
            lineId: id,
            goodCode: id,
            unit: id,
            receivedDelta: count,
            receivedQty: count,
            remainingQty: count,
          })
          .strict(),
      )
      .max(1),
  })
  .strict();
type Event = z.infer<typeof inboundEvent>;
export function prepareWarehouse(t: Task, entry: Entry, history: Entry[], cfg: Config) {
  const previous = progress(t, history);
  if (previous.exchange) {
    const problem = trialHoldIssue(previous.exchange);
    if (problem) throw Error(problem);
  }
  const retry = entry.action === '重试仓储派发';
  if (retry) {
    const queued = previous.history.find((e) => e.wms?.id === previous.wms?.id && e.wms?.status === 'QUEUED');
    if (!queued) throw Error('原派单不存在');
    entry.data = queued.data;
    entry.wms = queued.wms;
  } else {
    const d = entry.data!;
    if (!Number.isInteger(t.quantity) || t.quantity > 999999999 || previous.amount)
      throw Error('仓储接口只接受未开工的整数库存数量，请核对原单与库存单位');
    if (![d.物料编码, t.info.明细号, t.info.原单号, t.info.批次].every((x) => x?.trim() && x.length <= 64))
      throw Error('请核对物料编码、明细号、原单号和批次，长度不超过64');
    const expected = mappedGood({ ...t, wms: { ui: cfg.url, goods: cfg.goods } });
    if (
      previous.exchange &&
      (!liveHold(previous.exchange) ||
        previous.exchange.line?.goodCode !== d.物料编码 ||
        cfg.exchangeWarehouse !== previous.exchange.warehouse)
    )
      throw Error('请先核对预留、物料编码和仓库');
    if (expected && expected !== d.物料编码) throw Error('物料编码与仓储映射不符，请核对 ' + expected);
    const arrival = d.预计到达时间;
    if (!/^\d{4}-\d\d-\d\dT\d\d:\d\d(:\d\d)?$/.test(arrival) || !Number.isFinite(Date.parse(arrival + '+08:00')))
      throw Error('请核对预计到达时间');
    entry.wms = {
      id: 'GY-' + randomUUID(),
      status: 'QUEUED',
      good: d.物料编码,
      line: t.info.明细号,
      received: 0,
      sequence: 0,
    };
    Object.assign(d, {
      仓储任务号: entry.wms.id,
      公司: cfg.company,
      货主: cfg.owner,
      计划量: String(t.quantity),
      单位: previous.exchange?.line?.unit || t.unit,
      批次: t.info.批次,
      原单号: t.info.原单号,
      明细号: t.info.明细号,
      原单版本: t.info.版本,
    });
  }
  entry.note = '仓储派发待发送 · ' + entry.wms!.id;
}
export function requestFor(t: Task, entry: Entry) {
  const d = entry.data!,
    w = entry.wms!;
  return {
    schemaVersion: '1.0',
    eventId: 'SEND-' + w.id,
    taskId: w.id,
    version: 1,
    planId: d.原单号,
    workOrderId: t.id,
    companyCode: d.公司,
    ownerCode: d.货主,
    expectedArrivalAt: d.预计到达时间 + '+08:00',
    lines: [{ lineId: w.line, goodCode: w.good, plannedQty: +d.计划量, unit: d.单位, batchCode: d.批次 }],
  };
}
function receipt(t: Task, entries: Entry[], link: WarehouseLink, note: string): Entry {
  const s = progress(t, entries);
  return {
    task: t.id,
    index: s.index,
    node: s.received,
    action: '仓储联动回执',
    time: new Date().toISOString(),
    note,
    system: warehouse,
    wms: link,
    data: { 仓储任务号: link.id, 状态: warehouseStatus[link.status], 说明: note },
  };
}
export class Rejected extends Error {
  constructor(
    public status: number,
    message: string,
  ) {
    super(message);
  }
}
export function applyWarehouse(t: Task, entries: Entry[], event: Event, cfg: Config): Entry | undefined {
  const s = progress(t, entries),
    w = s.wms;
  const original = s.history.find((e) => e.wms?.id === event.taskId && e.wms.status === 'QUEUED');
  if (!w || event.taskId !== w.id || !original) throw new Rejected(404, '未匹配任务');
  if (
    event.companyCode !== cfg.company ||
    event.ownerCode !== cfg.owner ||
    event.companyCode !== original.data?.公司 ||
    event.ownerCode !== original.data?.货主
  )
    throw new Rejected(403, '货主不符');
  const seen = entries.find((e) => e.wms?.event === event.eventId);
  if (seen && seen.data?.回执原文 === JSON.stringify(event)) return;
  if (event.sequence > w.sequence + 1) throw new Rejected(503, '前序回执未到，稍后重试');
  if (seen || event.sequence !== w.sequence + 1 || ['REJECTED', 'FULLY_RECEIVED', 'EXCEPTION'].includes(w.status))
    throw new Rejected(409, '回执序号或内容冲突');
  const confirming = event.eventType === 'WAREHOUSE_CONFIRMED',
    exception = event.eventType === 'EXCEPTION';
  if (s.exchange && s.exchange.warehouse !== event.warehouseCode) throw new Rejected(403, '目的仓不符');
  if (confirming && (w.sequence || event.lines.length || event.receiptOperationCode))
    throw new Rejected(409, '重复确认目的仓');
  if (!confirming && !exception && !w.order) throw new Rejected(503, '待确认仓库');
  if (w.order && (w.warehouse !== event.warehouseCode || w.order !== event.wmsOrderCode))
    throw new Rejected(409, '单据或仓库不符');
  const line = event.lines[0];
  if (
    !confirming &&
    !exception &&
    (!line ||
      !event.receiptOperationCode ||
      line.lineId !== w.line ||
      line.goodCode !== w.good ||
      line.unit !== original.data?.单位 ||
      !line.receivedDelta ||
      line.receivedDelta + w.received !== line.receivedQty ||
      line.receivedQty + line.remainingQty !== t.quantity ||
      (line.remainingQty === 0) !== (event.eventType === 'FULLY_RECEIVED') ||
      s.history.some((e) => e.wms?.operation === event.receiptOperationCode))
  )
    throw new Rejected(409, '物料行、单位、数量或收货凭据不符');
  const link: WarehouseLink = {
    ...w,
    sequence: event.sequence,
    status: event.eventType,
    order: event.wmsOrderCode,
    warehouse: event.warehouseCode,
    event: event.eventId,
    operation: event.receiptOperationCode || undefined,
    received: exception ? w.received : line?.receivedQty || 0,
    occurred: event.occurredAt,
  };
  const e = receipt(
    t,
    entries,
    link,
    warehouseStatus[link.status] + ' · ' + link.order + ' · ' + link.received + '/' + t.quantity + t.unit,
  );
  e.voucher = link.operation || link.order;
  Object.assign(e.data!, {
    入库单号: link.order,
    仓库: link.warehouse,
    发生时间: event.occurredAt,
    来源事件号: event.eventId,
    收货凭据: link.operation || '',
    本次实收: String(line?.receivedDelta || 0),
    累计实收: String(link.received),
    回执原文: JSON.stringify(event),
  });
  if (exception) {
    e.fault = '仓储差异';
    e.incident = 'YC-' + event.eventId;
  }
  return e;
}

export async function lookupInbound(cfg: Config, t: Task, e: Entry) {
  const target = requestFor(t, e),
    l = target.lines[0];
  const r = await fetch(cfg.url + '/api/v1/integrations/psms/inbound-tasks/' + encodeURIComponent(target.taskId), {
    signal: AbortSignal.timeout(5000),
    redirect: 'error',
    headers: { Authorization: 'Bearer ' + cfg.send },
  });
  verifyInstance(r, cfg);
  if (r.status === 404) return;
  if (r.status !== 200) throw Error('仓储查单失败 HTTP ' + r.status);
  const result = z
    .object({
      taskId: id,
      version: z.literal(1),
      workOrderId: id,
      companyCode: id,
      ownerCode: id,
      planId: id,
      status: id,
      warehouseCode: id.nullish(),
      wmsOrderCode: id.nullish(),
      lastSequence: count,
      deliveryState: id,
      deliveryError: z.string().nullish(),
      lines: z
        .array(
          z.object({
            lineId: id,
            goodCode: id,
            unit: id,
            batchCode: id,
            plannedQty: count,
            receivedQty: count,
            remainingQty: count,
          }),
        )
        .length(1),
    })
    .parse(await r.json());
  const line = result.lines[0];
  if (
    result.taskId !== target.taskId ||
    result.workOrderId !== t.id ||
    result.companyCode !== cfg.company ||
    result.ownerCode !== cfg.owner ||
    result.planId !== target.planId ||
    line.lineId !== l.lineId ||
    line.goodCode !== l.goodCode ||
    line.unit !== l.unit ||
    line.batchCode !== l.batchCode ||
    line.plannedQty !== t.quantity ||
    line.receivedQty + line.remainingQty !== t.quantity
  )
    throw Error('入库查单返回的原单或明细不符');
  return result;
}
type Snapshot = { entries: Entry[] };
// 使用同一份追加台账持久化待发请求。意外退出后只重放原任务号和原事件号。
export function startWarehouse(
  cfg: Config,
  tasks: Task[],
  snapshot: () => Snapshot,
  append: (entry: Entry) => void,
) {
  let stopped = false;
  const pending = new Set<string>();
  const recovered = new Set(
    snapshot()
      .entries.filter((e) => e.wms?.status === 'QUEUED')
      .map((e) => e.wms!.id),
  );
  async function send(t: Task, e: Entry) {
    const w = e.wms!;
    pending.add(w.id);
    let status: WarehouseLink['status'] = 'FAILED',
      note = '结果未知，请核查后按原号重试';
    try {
      if (e.data?.公司 !== cfg.company || e.data?.货主 !== cfg.owner) throw Error();
      const x = progress(t, snapshot().entries).exchange;
      if (x && x.warehouse !== cfg.exchangeWarehouse) throw Error();
      const found =
        e.action === '重试仓储派发' || recovered.has(w.id) ? await lookupInbound(cfg, t, e) : undefined;
      if (found) {
        status = 'WAITING_WAREHOUSE';
        note = '已按原号核对仓储任务 · ' + found.status + ' · 回传 ' + found.deliveryState;
      } else {
        if (x && trialHoldIssue(x)) {
          status = 'REJECTED';
          note = trialHoldIssue(x);
        } else if (x && !liveHold(x)) {
          status = 'REJECTED';
          note = '原预留已过期，核对仓储原单后重新预留';
        } else {
          const response = await fetch(cfg.url + '/api/v1/integrations/psms/inbound-tasks', {
            method: 'POST',
            redirect: 'error',
            signal: AbortSignal.timeout(7000),
            headers: { Authorization: 'Bearer ' + cfg.send, 'content-type': 'application/json' },
            body: JSON.stringify(requestFor(t, e)),
          });
          verifyInstance(response, cfg);
          const data = await response.json();
          if (
            response.status === 202 &&
            data.taskId === w.id &&
            data.version === 1 &&
            data.status === 'WAITING_WAREHOUSE'
          ) {
            status = 'WAITING_WAREHOUSE';
            note = '仓储已接收，等待仓库人员确认目的仓';
          } else {
            if ([400, 422].includes(response.status)) status = 'REJECTED';
            note = 'WMS ' + response.status + ' · ' + String(data.message || '请检查仓储服务配置').slice(0, 200);
          }
        }
      }
    } catch {
      /* 网络失败时保留原任务及请求体，禁止换号重发。 */
    }
    try {
      if (stopped) return;
      const { entries } = snapshot(),
        latest = progress(t, entries).wms;
      if (latest?.id === w.id && latest.status === 'QUEUED') append(receipt(t, entries, { ...w, status }, note));
    } finally {
      pending.delete(w.id);
    }
  }
  function pump() {
    if (stopped) return;
    const { entries } = snapshot();
    for (const t of tasks) {
      const s = progress(t, entries);
      if (!s.active || s.held || s.wms?.status !== 'QUEUED' || pending.has(s.wms.id)) continue;
      const queued = s.history.filter((e) => e.wms?.id === s.wms?.id && e.wms?.status === 'QUEUED').at(-1)!;
      void send(t, queued).catch(() => console.error('仓储派发状态保存失败'));
    }
  }
  const listener = createServer(async (req, res) => {
    res.setHeader('Content-Type', 'application/json');
    if (req.url !== '/api/integrations/wms/inbound-events' || req.method !== 'POST') {
      res.writeHead(404).end();
      return;
    }
    const auth = Buffer.from(req.headers.authorization || ''),
      expected = Buffer.from('Bearer ' + cfg.receive);
    if (auth.length !== expected.length || !timingSafeEqual(auth, expected)) {
      res.writeHead(401).end();
      return;
    }
    try {
      let body = '';
      req.setEncoding('utf8');
      for await (const chunk of req) {
        body += chunk;
        if (body.length > 32768) throw new Rejected(413, '请求过大');
      }
      const event = inboundEvent.parse(JSON.parse(body));
      const { entries } = snapshot();
      const row = entries.find((e) => e.wms?.id === event.taskId);
      const t = tasks.find((t) => t.id === row?.task);
      if (!t) throw new Rejected(404, '未找到工艺单');
      const e = applyWarehouse(t, entries, event, cfg);
      if (e) append(e);
      res.end(JSON.stringify({ eventId: event.eventId, taskId: event.taskId }));
    } catch (err) {
      res.statusCode =
        err instanceof Rejected ? err.status : err instanceof SyntaxError || err instanceof z.ZodError ? 400 : 503;
      res.end(JSON.stringify({ message: err instanceof Rejected ? err.message : '回执未保存' }));
    }
  });
  let timer: ReturnType<typeof setInterval> | undefined;
  listener.on('error', () => console.error('无法监听 WMS 回传端口，已暂停新派发'));
  listener.listen(cfg.callbackPort ?? 20910, '127.0.0.1', () => {
    timer = setInterval(pump, 1500);
    pump();
  });
  return {
    ready: () => listener.listening,
    close() {
      stopped = true;
      clearInterval(timer);
      listener.close();
    },
  };
}
