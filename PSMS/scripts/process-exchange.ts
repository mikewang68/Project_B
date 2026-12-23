import { randomUUID } from 'node:crypto';
import { z } from 'zod';
import { warehouse } from '../src/process/catalog';
import { progress, type Task, type Entry, type State } from '../src/process/workflow';
import {
  mappedGood,
  canReserve,
  positionIssue,
  steelTrial,
  trialHoldIssue,
  liveHold,
  issueBlocked,
  steelOut,
  type Exchange,
  type Line,
  type RequestEx,
  type Pending,
  type Performance,
} from '../src/process/exchange';
import { lookupInbound, verifyInstance, type Config } from './process-wms';
const id = z.string().trim().min(1).max(128);
const key = z
  .string()
  .regex(/^[A-Za-z0-9_.:-]{1,64}$/)
  .refine((s) => s !== '.' && s !== '..');
const count = z.number().int().nonnegative().max(999999999);
const stamp = z.string().datetime({ offset: true });
const candidate = z.object({
  areaCode: id,
  locationCode: id,
  availableQty: z.number().nonnegative(),
  allocatedQty: z.number().nonnegative(),
  frozenQty: z.number().nonnegative(),
  eligible: z.boolean(),
  reason: id,
  remainingKg: z.number().nullish(),
  warning: z.string().nullish(),
});
const line = z.object({
  companyCode: id,
  ownerCode: id,
  warehouseCode: id,
  workOrderId: key,
  planId: key,
  lineId: key,
  purpose: z.enum(['IN', 'OUT']),
  goodCode: id,
  batchCode: id,
  specification: id,
  quantity: count.positive(),
  unit: id,
  stationCode: id.max(64),
  weightKg: z
    .number()
    .positive()
    .refine((n) => Number(n.toFixed(3)) === n)
    .optional(),
});
const hold = z.object({
  reservationId: key,
  state: z.enum(['HELD', 'BOUND', 'EXPIRED', 'RELEASED']),
  line,
  locationCode: id,
  expiresAt: stamp,
  reservedQty: count,
  current: candidate.nullish(),
  reason: z.string().nullish(),
  holdOperation: id.nullish(),
});
const acceptance = z.object({
  instructionId: key,
  lineId: id,
  status: z.enum(['ACCEPTED', 'SHORTAGE', 'REJECTED']),
  reason: z.string(),
  reservationId: id.nullish(),
  wmsOrderCode: id.nullish(),
});
const posting = z.object({
  transactionId: z.number().int().positive().safe(),
  operationCode: id,
  lineId: id,
  locationCode: id,
  quantity: count.positive(),
  occurredAt: stamp,
  sourceCode: id.nullish(),
  ticketNo: id.nullish(),
});
const postingList = z.array(posting);
const output = z.object({
  acceptance,
  actualQty: count,
  pickedQty: count,
  remainingQty: count,
  line,
  entries: postingList,
  state: id,
  review: z.string().nullish(),
});
const input = z.object({
  task: z.object({ taskId: id, workOrderId: id, planId: id, status: id, wmsOrderCode: id.nullish() }),
  lines: z
    .array(
      z.object({
        lineId: id,
        goodCode: id,
        batchCode: id,
        unit: id,
        plannedQty: count,
        actualQty: count,
        remainingQty: count,
      }),
    )
    .length(1),
  entries: postingList,
  review: z.string().nullish(),
  measurementSource: id.nullish(),
  nextCandidate: id.nullish(),
  silo: z
    .object({
      locationCode: id,
      warning: id.nullish(),
      levelM: z.number().nullish(),
      measuredKg: z.number().nullish(),
      updatedAt: stamp.nullish(),
    })
    .nullish(),
});
const issues = z.array(
  z.object({
    workOrderId: id,
    planId: id,
    lineId: id,
    locationCode: id,
    frozenQty: z.number().nonnegative(),
    countId: z.number().int().nullish(),
    differenceQty: z.number().nullish(),
    countState: id.nullish(),
  }),
);
export const exchangeCommand = z
  .object({
    task: id,
    action: z.enum([
      'candidates',
      'reserve',
      'reservation',
      'release',
      'recheck',
      'outbound',
      'status',
      'performance',
      'exceptions',
      'retry',
    ]),
    params: z.record(z.string().max(32), z.string().trim().max(150)).optional(),
    kind: z.enum(['ORDER', 'TASK', 'INSTRUCTION', 'RESERVATION']).optional(),
  })
  .strict();
function check(value: unknown, message: string): asserts value {
  if (!value) throw Error(message);
}
function sameLine(a: Line, b: Line) {
  for (const k of Object.keys(a) as (keyof Line)[]) check(a[k] === b[k], '仓储返回的原行不符 · ' + k);
}
function buildLine(t: Task, cfg: Config, params: Record<string, string>) {
  const steel = !!t.info.钢种,
    out = steelOut(t);
  const mapped = mappedGood(t);
  check(params.goodCode && (!mapped || mapped === params.goodCode), '请核对仓储物料编码及规格映射');
  check(
    Number.isInteger(t.quantity) && t.quantity > 0 && t.quantity <= 999999999,
    '仓储仅支持正整数库存数量，不自动取整',
  );
  if (out)
    check(t.unit === '捆' && t.info.车牌?.trim() && t.info.车牌.length <= 24, '钢材出库仅支持捆，请核对原单车牌');
  if (steel && !out)
    check(
      /^\d+(\.\d{1,3})?$/.test(params.weightKg) && Number(params.weightKg) > 0,
      '钢材入库必须填写整行实重 kg，最多三位小数',
    );
  check(params.stationCode && params.specification, '请填写工位及仓储规格');
  return line.parse({
    companyCode: cfg.company,
    ownerCode: cfg.owner,
    warehouseCode: cfg.exchangeWarehouse,
    workOrderId: t.id,
    planId: t.info.原单号,
    lineId: t.info.明细号,
    purpose: out ? 'OUT' : 'IN',
    goodCode: params.goodCode,
    batchCode: t.info.批次,
    specification: params.specification,
    quantity: t.quantity,
    unit: t.unit === '吨' ? 't' : t.unit,
    stationCode: params.stationCode,
    ...(steel && !out ? { weightKg: Number(params.weightKg) } : {}),
  });
}
export function prepareExchange(t: Task, s: State, cmd: RequestEx, cfg: Config): Exchange {
  const prev = s.exchange;
  check(
    prev && cmd.task === t.id && prev.warehouse === cfg.exchangeWarehouse && s.accepted,
    '当前工单未启用此仓库联调',
  );
  const x: Exchange = { ...prev, error: undefined };
  const { action, params = {} } = cmd;
  if (x.line)
    check(
      x.line.companyCode === cfg.company &&
        x.line.ownerCode === cfg.owner &&
        x.line.warehouseCode === cfg.exchangeWarehouse,
      '仓储配置范围已改变，禁止跨范围操作',
    );
  if (action === 'retry') {
    check(x.pending, '没有待核对的仓储请求');
    return x;
  }
  check(!x.pending, '请先按原号核对未决请求');
  const h = x.hold;
  if (['candidates', 'reserve', 'outbound'].includes(action)) {
    check(
      s.active &&
        !s.held &&
        s.index === 0 &&
        !issueBlocked(x) &&
        (!s.wms || s.wms.status === 'REJECTED') &&
        x.order?.status !== 'ACCEPTED',
      '已派单或工单挂起，不能重新占用或派发',
    );
    if (action !== 'outbound') check(!h || ['RELEASED', 'EXPIRED'].includes(h.state), '请先复查或释放原预留');
  }
  if (action === 'candidates')
    return { warehouse: x.warehouse, line: buildLine(t, cfg, params), order: x.order, candidateRequestId: randomUUID() };
  if (action === 'exceptions') return x;
  check(x.line, '请先查候选仓位');
  if (action === 'reserve') {
    const rows = x.candidates?.filter((c) => c.locationCode === params.locationCode);
    check(rows?.length === 1, '仓储候选缺失或货位重复，请重新查询');
    const c = rows[0];
    const issue = positionIssue(c, x.line);
    check(!issue, issue);
    check(canReserve(c, x.line), '请核对候选资格、冻结数量和整行实重所需的剩余承载');
    x.pending = {
      op: 'reserve',
      body: { reservationId: 'RES-' + randomUUID(), locationCode: c.locationCode, line: x.line },
    };
  } else {
    check(h, '当前无仓储预留');
    if (action === 'release') {
      check(
        h.state === 'HELD' && x.order?.status !== 'ACCEPTED' && (!s.wms || s.wms.status === 'REJECTED'),
        '已建单或已绑定，不可直接释放',
      );
      x.pending = {
        op: 'release',
        body: { reservationId: h.reservationId, line: h.line, locationCode: h.locationCode },
      };
    }
    if (action === 'outbound') {
      const issue = trialHoldIssue(x);
      check(!issue, issue);
      check(
        steelOut(t) && s.current?.title === '钢材出库指令' && liveHold(x) && params.requirements,
        '请核对预留期限、出库节点和作业要求',
      );
      check(!x.order || params.confirm === '已核对新指令', '缺料或拒绝后请先核对新指令');
      x.pending = {
        op: 'outbound',
        body: {
          instructionId: 'DO-' + randomUUID(),
          reservationId: h.reservationId,
          line: x.line,
          plateNo: t.info.车牌,
          requirements: params.requirements,
        },
      };
    }
  }
  return x;
}
class HttpFailure extends Error {
  constructor(
    public status: number,
    message: string,
  ) {
    super(message);
  }
}
function client(cfg: Config) {
  return async (path: string, body?: unknown, requestId?: string) => {
    const response = await fetch(cfg.url + '/api/v1/integrations/psms/ex/' + path, {
      method: body === undefined ? 'GET' : 'POST',
      redirect: 'error',
      signal: AbortSignal.timeout(5000),
      headers: { Authorization: 'Bearer ' + cfg.send, 'Content-Type': 'application/json',
        ...(requestId ? { 'X-Request-ID': requestId } : {}) },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    verifyInstance(response, cfg);
    if (response.status !== 200) {
      const data = await response.json().catch(() => null);
      const detail = [data?.code, data?.message, data?.traceId]
        .filter((x) => typeof x === 'string')
        .join(' · ')
        .slice(0, 240);
      throw new HttpFailure(response.status, 'WMS ' + response.status + ' ' + detail);
    }
    return response.json() as Promise<unknown>;
  };
}
class PositionConflict extends Error {}
function verifiedHold(raw: unknown, expected: { line: Line; reservationId: string; locationCode: string }, x?: Exchange) {
  const result = hold.parse(raw);
  sameLine(expected.line, result.line);
  check(result.reservationId === expected.reservationId, '预留号不符');
  if (result.locationCode !== expected.locationCode ||
      (result.current && result.current.locationCode !== expected.locationCode))
    throw new PositionConflict('预留返回货位与候选不符，请按原号核查');
  const area = x?.candidates?.find((c) => c.locationCode === expected.locationCode)?.areaCode
    ?? x?.hold?.current?.areaCode;
  if (area && result.current && result.current.areaCode !== area)
    throw new PositionConflict('预留返回跨位与候选不符，请按原号核查');
  if (x?.positionConflict && !result.current && ['HELD', 'BOUND'].includes(result.state))
    throw new PositionConflict('跨位冲突尚未解除，请复查原预留的区域和货位');
  if (result.state === 'HELD' || (result.state === 'BOUND' && result.reservedQty !== 0))
    check(result.reservedQty === expected.line.quantity, '预留数量与原单不符');
  return result;
}
function verifiedOrder(raw: unknown, x: Exchange, instructionId: string) {
  const value = acceptance.parse(raw);
  check(value.instructionId === instructionId && value.lineId === x.line!.lineId, '指令号或出库行不符');
  if (value.status !== 'ACCEPTED') check(!value.wmsOrderCode, '未受理的指令不应生成仓储单');
  if (value.status === 'ACCEPTED')
    check(value.wmsOrderCode && value.reservationId === x.hold!.reservationId, '未关联预留或出库单');
  if (x.order?.status === 'ACCEPTED')
    check(value.wmsOrderCode === x.order.wmsOrderCode && value.status === 'ACCEPTED', '出库原单不符');
  return value;
}
export function verifiedPerformance(raw: unknown, s: State, x: Exchange): Performance {
  const l = x.line!,
    location = x.hold!.locationCode;
  let p: Performance;
  if (l.purpose === 'IN') {
    const a = input.parse(raw),
      r = a.lines[0];
    check(
      a.task.taskId === s.wms?.id &&
        a.task.workOrderId === l.workOrderId &&
        a.task.planId === l.planId &&
        a.task.wmsOrderCode === s.wms.order,
      '入库任务号或单号不符',
    );
    check(
      r.lineId === l.lineId &&
        r.goodCode === l.goodCode &&
        r.batchCode === l.batchCode &&
        r.unit === l.unit &&
        r.plannedQty === l.quantity,
      '入库实绩明细不符',
    );
    check(!a.silo || a.silo.locationCode === location, '筒仓与预留不符');
    check(
      r.actualQty === s.wms.received &&
        a.entries.every((row) =>
          s.history.some(
            (e) =>
              e.wms?.id === a.task.taskId &&
              e.wms?.operation === row.operationCode &&
              Number(e.data?.本次实收) === row.quantity,
          ),
        ),
      '入库实绩与回调不一致，请核对投递状态并补送',
    );
    const receipts = s.history.filter((e) => e.wms?.id === a.task.taskId && e.wms.operation);
    check(
      receipts.length === a.entries.length &&
        receipts.every((e) => a.entries.some((row) => row.operationCode === e.wms?.operation)),
      '入库流水未逐笔匹配回调凭据',
    );
    p = { ...a, ...r, state: a.task.status };
  } else {
    const a = output.parse(raw);
    check(x.order?.status === 'ACCEPTED', '请先获得出库受理');
    verifiedOrder(a.acceptance, x, x.order.instructionId);
    sameLine(l, a.line);
    p = a;
  }
  // 接口没有承诺流水返回顺序，按唯一流水号生成稳定的记账依据。
  p.entries.sort((a, b) => a.transactionId - b.transactionId);
  const ids = new Set<number>();
  let sum = 0;
  for (const row of p.entries) {
    check(
      row.lineId === l.lineId && row.locationCode === location && !ids.has(row.transactionId),
      '流水重复、行号或实际货位不符',
    );
    ids.add(row.transactionId);
    sum += row.quantity;
  }
  check(sum === p.actualQty && p.actualQty + p.remainingQty === l.quantity, '累计量、余量或流水合计不符');
  for (const entry of x.performance?.entries || [])
    check(
      p.entries.some(
        (r) =>
          r.transactionId === entry.transactionId &&
          r.operationCode === entry.operationCode &&
          r.quantity === entry.quantity,
      ),
      '已记账流水被修改，请双方复核',
    );
  return p;
}
const actions: Record<RequestEx['action'], string> = {
  candidates: '查询候选仓位',
  reserve: '预留仓位',
  reservation: '查询预留',
  release: '释放预留',
  recheck: '复查预留',
  outbound: '仓储出库派发',
  status: '查询仓储原单',
  performance: '查询仓储实绩',
  exceptions: '查询冻结与盘点差异',
  retry: '按原号核对仓储请求',
};
export function exEntry(t: Task, s: State, x: Exchange, cmd: RequestEx, note: string): Entry {
  const p = x.pending?.body;
  return {
    task: t.id,
    index: s.index,
    node: s.received,
    system: warehouse,
    action: actions[cmd.action],
    time: new Date().toISOString(),
    exchange: x,
    note,
    data: {
      说明: note,
      ...(cmd.action === 'candidates' ? { 请求编号: x.candidateRequestId || '' } : {}),
      预留号: p?.reservationId || x.hold?.reservationId || '',
      出库指令: x.pending?.op === 'outbound' ? x.pending.body.instructionId : x.order?.instructionId || '',
      仓储单号: x.order?.wmsOrderCode || s.wms?.order || '',
      查询依据: cmd.kind || '',
      货位: x.hold?.locationCode || '',
      凭据: x.performance?.entries.map((r) => r.operationCode).join('、') || '',
    },
  };
}
async function writeOrRecover(
  call: ReturnType<typeof client>,
  pending: Pending,
  retry: boolean,
  canResend: boolean,
) {
  const path = pending.op === 'outbound' ? 'outbound-orders' : 'reservations';
  const ref = pending.op === 'outbound' ? pending.body.instructionId : pending.body.reservationId;
  if (retry) {
    try {
      const result = await call(path + '/' + ref);
      if (pending.op === 'outbound') {
        const raw = z.object({ acceptance: acceptance.optional(), line: line.optional() }).parse(result);
        if (raw.line) sameLine(pending.body.line, raw.line);
        return raw.acceptance || result;
      }
      if (pending.op !== 'release' || verifiedHold(result, pending.body).state !== 'HELD') return result;
    } catch (e) {
      if (!(e instanceof HttpFailure && e.status === 404 && pending.op !== 'release')) throw e;
    }
  }
  if (retry && pending.op !== 'release') check(canResend, '原号未建单，当前工单挂起或预留失效，禁止重发');
  return pending.op === 'release' ? call(path + '/' + ref + '/release', {}) : call(path, pending.body);
}
export async function performExchange(
  t: Task,
  s: State,
  prepared: Exchange,
  cmd: RequestEx,
  cfg: Config,
): Promise<Entry[]> {
  const call = client(cfg),
    x = { ...prepared },
    l = x.line!;
  const pending = x.pending;
  let note = '';
  const extra: Entry[] = [];
  const refreshIssues = async () => {
    const all = issues.parse(await call('exceptions'));
    x.issues = all.filter(
      (r) => r.workOrderId === t.id && r.planId === t.info.原单号 && r.lineId === t.info.明细号,
    );
  };
  try {
    if (pending) {
      const raw = await writeOrRecover(
        call,
        pending,
        cmd.action === 'retry',
        s.active && !s.held && (pending.op !== 'outbound' || (liveHold(x) && !trialHoldIssue(x))) &&
          (pending.op !== 'reserve' || !steelTrial(pending.body.line) ||
            (!x.positionConflict && !!x.candidates?.some((row) =>
              row.locationCode === pending.body.locationCode && canReserve(row, pending.body.line)))),
      );
      if (pending.op === 'outbound') {
        const { instructionId, requirements } = pending.body;
        const order = (x.order = verifiedOrder(raw, x, instructionId));
        note = order.status + ' · ' + order.reason;
        if (order.status === 'ACCEPTED') {
          const base = {
            task: t.id,
            index: s.index,
            node: s.received,
            time: new Date().toISOString(),
            system: warehouse,
            note,
          };
          extra.push(
            {
              ...base,
              action: '派发子任务',
              data: {
                指令号: instructionId,
                作业内容: requirements,
                明细号: l.lineId,
                原单号: l.planId,
                车牌: t.info.车牌,
              },
              assignment: {
                stage: s.index,
                node: s.received,
                system: warehouse,
                staff: '仓储核对员',
                method: 'WMS 按预留分配并回传受理结果',
                duty: requirements,
              },
            },
            { ...base, action: '子系统接单', data: { 原指令: instructionId } },
            {
              ...base,
              action: '协同回执',
              code: '钢材出库指令',
              advance: true,
              voucher: order.wmsOrderCode!,
              data: {
                原指令: instructionId,
                出库单: order.wmsOrderCode!,
                明细号: l.lineId,
                受理结果: '受理',
                原始凭据: order.wmsOrderCode!,
              },
            },
          );
        }
      } else {
        x.hold = verifiedHold(raw, pending.body, x);
        note = x.hold.reservationId + ' · ' + x.hold.state;
      }
      x.pending = undefined;
    } else if (cmd.action === 'candidates') {
      const rows = z.array(candidate).parse(await call('candidates', l, x.candidateRequestId));
      check(new Set(rows.map((c) => c.locationCode)).size === rows.length, '仓储返回重复货位，无法唯一预留，请核对跨位');
      x.candidates = rows;
      note =
        '候选 ' + x.candidates.length + ' 个，可选 ' + x.candidates.filter((c) => canReserve(c, l)).length + ' 个';
    } else if (cmd.action === 'recheck' || cmd.action === 'reservation') {
      const h = x.hold!,
        url = 'reservations/' + key.parse(h.reservationId);
      x.hold = verifiedHold(await (cmd.action === 'recheck' ? call(url + '/recheck', {}) : call(url)), h, x);
      note = x.hold.reservationId + ' · ' + x.hold.state;
    } else if (cmd.action === 'exceptions') {
      await refreshIssues();
      note = '本单冻结与差异 ' + x.issues!.length + ' 条';
    } else if (cmd.action === 'status') {
      if (l.purpose === 'IN') {
        const e = s.history.find((v) => v.wms?.status === 'QUEUED' && v.wms?.id === s.wms?.id);
        check(e, '请先派发入库');
        const r = await lookupInbound(cfg, t, e);
        check(
          r &&
            (!r.warehouseCode || r.warehouseCode === x.warehouse) &&
            (!s.wms?.order || r.wmsOrderCode === s.wms.order),
          '未匹配原入库任务或仓库',
        );
        x.delivery = note = [
          r.status,
          r.wmsOrderCode,
          '累计 ' + r.lines[0].receivedQty,
          '序号 ' + r.lastSequence,
          r.deliveryState,
          r.deliveryError,
        ]
          .filter(Boolean)
          .join(' · ');
      } else {
        check(x.order, '请先发送钢材出库指令');
        const raw = await call('outbound-orders/' + key.parse(x.order.instructionId));
        const r = z
          .object({
            acceptance: acceptance.optional(),
            pickedQty: count.optional(),
            actualQty: count.optional(),
            remainingQty: count.optional(),
          })
          .parse(raw);
        const order = verifiedOrder(r.acceptance || raw, x, x.order.instructionId);
        x.progress = note = [
          order.status,
          order.reason,
          r.pickedQty != null ? '已拣 ' + r.pickedQty : '',
          r.actualQty != null ? '实发 ' + r.actualQty : '',
          r.remainingQty != null ? '剩余 ' + r.remainingQty : '',
        ]
          .filter(Boolean)
          .join(' · ');
      }
    } else if (cmd.action === 'performance') {
      const kind = cmd.kind || 'ORDER';
      const ref = {
        TASK: s.wms?.id,
        INSTRUCTION: x.order?.instructionId,
        RESERVATION: x.hold?.reservationId,
        ORDER: s.wms?.order || x.order?.wmsOrderCode,
      }[kind];
      check(ref, '无对应仓储原号');
      const raw = await call('performance?' + new URLSearchParams({ kind, ref }));
      if (
        kind === 'RESERVATION' &&
        typeof raw === 'object' &&
        raw &&
        'reservationId' in raw &&
        !('entries' in raw)
      ) {
        x.hold = verifiedHold(raw, x.hold!, x);
        note = '预留核查 · ' + x.hold.state;
      } else {
        const perf = verifiedPerformance(raw, s, x);
        await refreshIssues();
        x.performance = perf;
        x.checked = new Date().toISOString();
        note = '已记账 ' + perf.actualQty + ' ' + l.unit + ' · 剩余 ' + perf.remainingQty;
      }
    }
    if (x.hold && x.hold !== prepared.hold) delete x.positionConflict;
    const event = exEntry(t, s, x, cmd, note);
    if (issueBlocked(x) && !s.held && !s.finished && !s.closed) {
      event.incident = 'YC-WMS-' + randomUUID();
      event.fault = '仓储冻结或盘点差异';
    }
    return [event, ...extra];
  } catch (e) {
    const failure = {
      ...prepared,
      ...(e instanceof PositionConflict ? { positionConflict: true } : {}),
      error:
        e instanceof z.ZodError
          ? '仓储响应格式不符 · ' + e.issues[0].path.join('.')
          : e instanceof Error
            ? e.message
            : '仓储请求失败',
    };
    if (e instanceof HttpFailure && [400, 401, 403, 422].includes(e.status) && cmd.action !== 'retry')
      failure.pending = undefined;
    if (e instanceof HttpFailure && e.status === 409 && cmd.action !== 'retry') failure.pending = undefined;
    if (cmd.action === 'performance' || cmd.action === 'exceptions') {
      failure.checked = undefined;
    }
    return [exEntry(t, s, failure, cmd, failure.error)];
  }
}
