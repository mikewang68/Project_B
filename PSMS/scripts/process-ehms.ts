import { readFileSync } from 'node:fs';
import { timingSafeEqual } from 'node:crypto';
import type { IncomingMessage, ServerResponse } from 'node:http';
import { z } from 'zod';
import { health } from '../src/process/catalog';
import { progress, isMachine, type Task, type State, type Entry } from '../src/process/workflow';
import type { Request } from '../src/process/engine';

const id = z.string().regex(/^[A-Za-z0-9][A-Za-z0-9._:-]{0,79}$/);
const text = z.string().trim().min(1).max(512);
const timestamp = z.string().datetime({ offset: true });
const valid = (ok: unknown, msg: string) => {
  if (!ok) throw Error(msg);
};
const config = z
  .object({
    url: z.string().url(),
    project: id,
    areaCode: id,
    sources: z.object({ online: text, fault: text, occupied: text, maintenance: text }).strict().optional(),
    bindings: z
      .array(
        z.object({
          template: id,
          deviceId: text,
          assetCode: id,
          componentCode: id.optional(),
          points: z.array(id).optional(),
          siloCode: id.optional(),
        }),
      )
      .min(1),
  })
  .strict();
export type EHConfig = z.infer<typeof config> & { cookie: string; csrf: string; receive: string };
export function readEH(other: (string | undefined)[]): EHConfig | undefined {
  const file = process.env.GY_EHMS_CONFIG;
  if (!file) return;
  try {
    const c = config.parse(JSON.parse(readFileSync(file, 'utf8')));
    const u = new URL(c.url);
    const local = u.hostname === '127.0.0.1' && u.protocol === 'http:';
    valid(u.origin === c.url && (u.protocol === 'https:' || local), '地址');
    valid(local || (c.areaCode !== 'UNASSIGNED' && c.project !== 'SIM_EHM'), '隔离测试范围不能跨机使用');
    valid(
      local || (c.sources && !Object.values(c.sources).some((s) => /^TEST-SOURCE$/i.test(s))),
      '请逐项配置已确认的设备状态来源',
    );
    valid(
      c.bindings.every((b) => !b.siloCode || b.siloCode === b.assetCode),
      '筒仓必须使用 EHMS 对外资产编码',
    );
    const cookie = z
      .string()
      .regex(/^[ -~]{3,4096}$/)
      .parse(process.env.GY_EHMS_COOKIE);
    const csrf = z
      .string()
      .regex(/^[!-~]{1,512}$/)
      .parse(process.env.GY_EHMS_CSRF);
    const receive = z
      .string()
      .regex(/^[!-~]{32,256}$/)
      .parse(process.env.GY_EHMS_RECEIVE);
    valid(
      !other.includes(receive) &&
        !cookie.includes(receive) &&
        csrf !== receive &&
        process.env.NODE_TLS_REJECT_UNAUTHORIZED !== '0',
      '凭据',
    );
    return { ...c, cookie, csrf, receive };
  } catch {
    throw Error('请核对设备健康地址、项目、区域、设备映射及独立会话和回传凭据');
  }
}
type Store = { read: () => { entries: Entry[]; revision: number }; append: (e: Entry) => void };
const problem = '设备健康状态不完整、受限或失效，禁止派发';
function binding(c: EHConfig, t: Task, device: string) {
  const rows = c.bindings.filter((b) => b.template === t.template && b.deviceId === device);
  valid(rows.length === 1, '设备健康资产未唯一映射，请核对设备编号与工单模板');
  return rows[0];
}
async function call(c: EHConfig, path: string, body?: object) {
  try {
    const r = await fetch(c.url + '/api/ehm/v1/psms/' + path, {
      method: body ? 'POST' : 'GET',
      redirect: 'error',
      signal: AbortSignal.timeout(4000),
      headers: {
        Cookie: c.cookie,
        'X-Project-Id': c.project,
        ...(body ? { 'X-EHM-CSRF': c.csrf, 'Content-Type': 'application/json' } : {}),
      },
      body: body ? JSON.stringify(body) : undefined,
    });
    if (r.status !== 200) throw Error('EHMS HTTP ' + r.status + '，请核对会话、权限和原单');
    return await r.json();
  } catch (e) {
    if (e instanceof Error && e.message.startsWith('EHMS HTTP')) throw e;
    throw Error('设备健康服务不可达、超时或报文异常，禁止使用旧结果');
  }
}
function date(v: unknown) {
  return Date.parse(timestamp.parse(v));
}
export async function availability(c: EHConfig, t: Task, device: string) {
  const b = binding(c, t, device);
  const q = new URLSearchParams({ areaCode: c.areaCode, assetCode: b.assetCode });
  if (b.componentCode) q.set('componentCode', b.componentCode);
  const a = await call(c, 'availability?' + q);
  valid(
    a?.areaCode === c.areaCode &&
      a.assetCode === b.assetCode &&
      (a.componentCode ?? null) === (b.componentCode ?? null) &&
      a.source === 'EHMS' &&
      a.advisoryOnly === true,
    '设备健康返回区域、资产或部件不符',
  );
  valid(
    a.quality === 'VALID' && Array.isArray(a.restrictiveOrders) && !a.restrictiveOrders.length,
    problem +
      ' · ' +
      String(a.quality).slice(0, 30) +
      (a.maintenance === true ? ' · 检修限制' : '') +
      (Array.isArray(a.restrictiveOrders)
        ? ' ' +
          a.restrictiveOrders
            .filter((v: unknown) => id.safeParse(v).success)
            .slice(0, 4)
            .join('、')
        : ''),
  );
  const now = Date.now(),
    start = date(a.collectedAt),
    end = date(a.validUntil);
  valid(start <= now && now < end, problem);
  const signals: Record<string, unknown> = {};
  const keys = ['online', 'fault', 'occupied', 'maintenance'] as const;
  const local = new URL(c.url).hostname === '127.0.0.1';
  for (const key of keys) {
    const v = a.signals?.[key];
    valid(
      a[key] === (key === 'online') &&
        v?.value === a[key] &&
        v.quality === 'VALID' &&
        !!v.source &&
        (c.sources ? c.sources[key] === v.source : local) &&
        (local || v.source !== 'TEST-SOURCE') &&
        !/mock|simulat|^sim$|模拟/i.test(v.source) &&
        date(v.collectedAt) <= now &&
        date(v.validUntil) >= end &&
        date(v.collectedAt) >= start,
      problem + ' · ' + { online: '在线', fault: '故障', occupied: '占用', maintenance: '检修' }[key],
    );
    signals[key] = {
      source: text.parse(v.source),
      value: v.value,
      quality: v.quality,
      reason: v.reason,
      collectedAt: v.collectedAt,
      validUntil: v.validUntil,
      evidenceRef: v.evidenceRef,
    };
  }
  valid(
    Math.min(...keys.map((k) => date(a.signals[k].collectedAt))) === start &&
      Math.min(...keys.map((k) => date(a.signals[k].validUntil))) === end,
    '设备状态的汇总时间与分项不符',
  );
  return {
    end,
    signals,
    fields: {
      设备编号: device,
      在线状态: '在线',
      故障状态: '正常',
      占用状态: '空闲',
      检修限制: '无限制',
      数据质量: '有效',
      采集时间: a.collectedAt,
      状态到期: a.validUntil,
    },
  };
}
const incoming = z
  .object({
    source: z.literal('EHMS'),
    kind: z.enum(['review', 'faultNotice']),
    eventId: id,
    areaCode: id,
    assetCode: id,
    taskId: id.nullish(),
    receiptId: id.nullish(),
    performanceEventId: id.nullish(),
    node: id.nullish(),
    matching: z.enum(['MATCHED', 'UNMATCHED']),
    componentCode: id.nullish(),
    workOrderNo: id.nullish(),
    level: text.nullish(),
    faultId: id.nullish(),
    conclusion: z.enum(['PENDING_REVIEW', 'OBSERVATION_RECORDED', 'EXCEPTION_RECORDED']).nullish(),
    occurredAt: timestamp,
    validUntil: timestamp.nullish(),
    evidenceRefs: z.array(text),
    advisoryOnly: z.literal(true),
  })
  .strict();
export type Notice = z.infer<typeof incoming>;
export type Report = {
  areaCode: string;
  taskId: string;
  eventId: string;
  node: string;
  assetCode?: string;
  siloCode?: string;
  startedAt: string;
  endedAt: string;
  quantity: number;
  unit: string;
  evidenceRef: string;
};
export type HealthEvent = {
  report?: Report;
  receiptId?: string;
  receivedAt?: string;
  notice?: Notice;
  conflict?: Notice;
  check?: unknown;
  device?: string;
  recheck?: Awaited<ReturnType<typeof recheck>>[];
};
function row(task: string, index: number, note: string, ehms: HealthEvent): Entry {
  return { task, index, note, action: '设备健康核对', time: new Date().toISOString(), system: health, ehms };
}
export const ehPaths = ['/api/integrations/ehms/reviews', '/api/integrations/ehms/fault-notices'];
export async function acceptEH(
  c: EHConfig | undefined,
  store: Store,
  tasks: Task[],
  req: IncomingMessage,
  res: ServerResponse,
) {
  const finish = (code: number, obj: object = {}) => {
    res
      .writeHead(code, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' })
      .end(JSON.stringify(obj));
  };
  if (!c) return finish(404);
  if (req.method !== 'POST') return finish(405);
  const got = Buffer.from(req.headers.authorization || ''),
    expected = Buffer.from('Bearer ' + c.receive);
  if (got.length !== expected.length || !timingSafeEqual(got, expected)) return finish(401);
  if (req.headers['x-project-id'] !== c.project) return finish(403);
  if (!/^application\/json(;|$)/i.test(req.headers['content-type'] || '')) return finish(415);
  try {
    let raw = '';
    req.setEncoding('utf8');
    for await (const chunk of req) {
      raw += chunk;
      if (raw.length > 32768) return finish(413);
    }
    const n = incoming.parse(JSON.parse(raw)),
      fault = n.kind === 'faultNotice';
    if (n.areaCode !== c.areaCode) return finish(403);
    if (
      req.url !== ehPaths[fault ? 1 : 0] ||
      req.headers['idempotency-key'] !== 'EHMS:' + n.eventId ||
      date(n.occurredAt) > Date.now() ||
      (fault ? !n.level || !n.faultId || n.eventId !== 'F-' + n.faultId : !n.conclusion) ||
      (n.matching === 'MATCHED' && !(n.taskId && n.performanceEventId && n.receiptId && n.node))
    )
      return finish(400);
    const { entries } = store.read();
    const ack = { eventId: n.eventId, status: 'RECEIVED' };
    const prior = entries.find((e) => e.ehms?.notice?.eventId === n.eventId);
    const conflict = () => {
      store.append(row('', 0, '设备健康回传冲突 · ' + n.eventId, { conflict: n }));
      return finish(409);
    };
    if (prior) return JSON.stringify(prior.ehms!.notice) === JSON.stringify(n) ? finish(200, ack) : conflict();
    const task = n.matching === 'MATCHED' ? tasks.find((t) => t.id === n.taskId) : undefined;
    const receipt = entries.find(
      (e) =>
        e.ehms?.receiptId === n.receiptId &&
        e.ehms?.report?.eventId === n.performanceEventId &&
        e.ehms?.receiptId,
    );
    const p = receipt?.ehms?.report;
    if (
      n.matching === 'MATCHED' &&
      (!task ||
        !p ||
        p.taskId !== task.id ||
        p.node !== n.node ||
        (p.assetCode ?? p.siloCode) !== n.assetCode ||
        (fault
          ? date(n.occurredAt) < date(p.startedAt) || date(n.occurredAt) > date(p.endedAt)
          : date(n.occurredAt) < date(p.endedAt)))
    )
      return conflict();
    const s = task ? progress(task, entries) : undefined;
    const e = row(
      task?.id || '',
      s?.index ?? 0,
      (task ? '' : '未匹配 · ') + n.assetCode + ' · ' + (fault ? '设备故障 ' + n.faultId : n.conclusion),
      { notice: n },
    );
    if (fault && s?.accepted && !s.closed && !s.finished) {
      e.fault = '设备故障';
      e.incident = 'YC-EH-' + n.eventId;
      e.data = { 故障等级: n.level!, 来源事件号: n.eventId, 故障号: n.faultId! };
    }
    store.append(e);
    return finish(200, ack);
  } catch (e) {
    return finish(e instanceof SyntaxError || e instanceof z.ZodError ? 400 : 503);
  }
}
export async function recheck(c: EHConfig, t: Task, n: Notice) {
  const list = await call(
    c,
    'recheck?' + new URLSearchParams({ areaCode: c.areaCode, faultId: id.parse(n.faultId) }),
  );
  const r = Array.isArray(list) && list.length === 1 ? list[0] : null;
  const msg = '设备故障复查未闭环、范围不符或复测已过期';
  const f = incoming.safeParse(r?.faultNotice);
  valid(
    f.success &&
      JSON.stringify(f.data) === JSON.stringify(n) &&
      n.taskId === t.id &&
      r.advisoryOnly === true &&
      r.quality === 'VALID' &&
      r.conclusion === 'AVAILABLE' &&
      r.orderStatus === 'CLOSED' &&
      !!r.workOrderNo &&
      (!n.workOrderNo || n.workOrderNo === r.workOrderNo) &&
      !!r.authorizationRef &&
      date(r.reviewedAt) <= Date.now() &&
      date(r.validUntil) > Date.now() &&
      z.array(id).min(1).safeParse(r.completedScope).success,
    msg,
  );
  const matched = c.bindings.filter(
    (b) =>
      b.template === t.template &&
      b.assetCode === n.assetCode &&
      (!n.componentCode || b.componentCode === n.componentCode),
  );
  const points = matched.length === 1 ? (matched[0].points ?? []) : [];
  const tests = z
    .array(z.object({ retestId: id, pointCode: id, passed: z.boolean(), testedAt: timestamp }))
    .min(1)
    .parse(r.retests);
  // 当前契约只支持顺序登记。乱序或同刻矛盾必须回源核查，不能猜选有利记录。
  const latest = new Map<string, (typeof tests)[number]>();
  const ids = new Set<string>();
  for (const test of tests) {
    valid(!ids.has(test.retestId), '复测记录编号重复');
    ids.add(test.retestId);
    const last = latest.get(test.pointCode);
    if (last) {
      valid(date(test.testedAt) >= date(last.testedAt), '复测记录乱序，请设备侧核查');
      valid(date(test.testedAt) !== date(last.testedAt) || test.passed === last.passed, '同刻复测结论冲突');
    }
    latest.set(test.pointCode, test);
  }
  valid(
    points.length > 0 &&
      points.every((pt) => latest.get(pt)?.passed === true) &&
      [...latest.values()].every(
        (v) => v.passed && date(v.testedAt) >= date(n.occurredAt) && date(v.testedAt) <= date(r.reviewedAt),
      ),
    msg,
  );
  return {
    faultId: n.faultId,
    workOrderNo: r.workOrderNo,
    authorizationRef: text.parse(r.authorizationRef),
    validUntil: r.validUntil,
    reviewedAt: r.reviewedAt,
    completedScope: r.completedScope,
    retests: tests,
    selected: points.map((pt) => latest.get(pt)!),
  };
}
export const ehCommand = z
  .object({
    task: id,
    action: z.enum(['availability', 'performance', 'recheck']),
    device: text.optional(),
    eventId: id.optional(),
  })
  .strict();
function faults(s: State) {
  const start = s.history.map((e) => e.action).lastIndexOf('复核恢复');
  return s.history.slice(start + 1).filter((e) => e.fault && e.ehms?.notice?.kind === 'faultNotice');
}
async function reviewAll(c: EHConfig, t: Task, s: State) {
  const results = [];
  for (const e of faults(s)) results.push(await recheck(c, t, e.ehms!.notice!));
  return results;
}
export async function beforePermit(c: EHConfig, t: Task, s: State) {
  if (!faults(s).length) return;
  const checks = await reviewAll(c, t, s);
  await availability(c, t, s.facts.设备编号);
  valid(
    checks.every((v) => date(v.validUntil) > Date.now()),
    '设备复查已过期，请重新核对',
  );
}
export async function handleEH(c: EHConfig, store: Store, t: Task, cmd: z.infer<typeof ehCommand>) {
  const start = store.read(),
    s = progress(t, start.entries);
  valid(s.accepted && !s.closed, '工单未受理或已关闭');
  if (cmd.action === 'performance') {
    const found = s.history.find((e) => e.ehms?.report?.eventId === cmd.eventId && e.ehms?.report);
    if (!found?.ehms?.report) throw Error('未找到原实绩');
    const p = found.ehms.report;
    if (s.history.some((e) => e.ehms?.receiptId && e.ehms.report?.eventId === p.eventId)) return;
    const r = await call(c, 'performance', p);
    valid(
      r?.status === 'RECEIVED' &&
        r.taskId === t.id &&
        r.eventId === p.eventId &&
        date(r.receivedAt) >= date(p.endedAt),
      '设备实绩接收号或时序不符',
    );
    store.append(
      row(t.id, found.index, '设备实绩已接收 · ' + id.parse(r.receiptId), {
        report: p,
        receiptId: r.receiptId,
        receivedAt: r.receivedAt,
      }),
    );
    return;
  }
  if (cmd.action === 'recheck') {
    const checks = await reviewAll(c, t, s);
    valid(checks.length && start.revision === store.read().revision, '没有待核故障或台账已变化');
    valid(
      checks.every((v) => date(v.validUntil) > Date.now()),
      '复测依据已过期',
    );
    store.append(row(t.id, s.index, '设备复查有效，仍须重新核验许可并人工恢复', { recheck: checks }));
    return;
  }
  const device = text.parse(cmd.device || s.facts.设备编号);
  const check = await availability(c, t, device);
  valid(start.revision === store.read().revision, '台账已变化，请重新查询');
  store.append(row(t.id, s.index, '状态核对有效 · ' + device + ' · ' + check.fields.状态到期, { check, device }));
}
export async function guardEH(c: EHConfig, t: Task, s: State, req: Request) {
  const recover = req.action === '复核恢复',
    pending = faults(s);
  const equipment = s.current?.title === '设备可用状态' && ['协同回执', '补记原结果'].includes(req.action);
  const machine = isMachine(s.current) && ['派发子任务', '子系统接单', '设备运行'].includes(req.action);
  if (!recover && !equipment && !machine) return;
  const checks = recover ? await reviewAll(c, t, s) : [];
  if (checks.length && s.remaining && s.facts.许可号) {
    const last = pending.at(-1)!;
    const fresh = s.history
      .slice(s.history.indexOf(last) + 1)
      .some(
        (e) =>
          e.action === '申请安全许可' &&
          e.scs?.permit?.permitId === req.data.许可号 &&
          e.scs?.status === 'VALID' &&
          !!e.scs?.permit &&
          date(e.scs.permit.assessedAt) >= date(last.time),
      );
    valid(fresh && req.data.许可号 !== s.facts.许可号, '设备故障后须从安全联锁重新取得许可');
  }
  const device = equipment ? req.data.设备编号 : s.facts.设备编号;
  if (!device && recover && !checks.length) return;
  valid(!!device && (!req.data.设备编号 || req.data.设备编号 === device), '请核对原设备编号');
  const check = await availability(c, t, device);
  if (equipment) Object.assign(req.data, check.fields);
  if (recover && s.remaining)
    Object.assign(req.data, {
      状态到期: check.fields.状态到期,
      数据质量: '有效',
      ...(checks.length ? { 复测证据: checks.map((v) => v.authorizationRef).join('、') } : {}),
    });
  return { device, check, checks, end: Math.min(check.end, ...checks.map((r) => date(r.validUntil))) };
}
export function stageReport(c: EHConfig, t: Task, s: State, e: Entry) {
  if (!isMachine(s.current) || e.fault || !['协同回执', '补记原结果'].includes(e.action) || !e.data) return;
  const b = binding(c, t, s.facts.设备编号);
  const running = s.history.filter((r) => r.action === '设备运行' && r.data?.原指令 === e.data?.原指令).at(-1);
  if (!e.data.数量 && !e.data.实装量) return;
  const quantity = Number(e.data.数量 || e.data.实装量);
  valid(
    running && running.index === e.index && Number.isFinite(quantity) && quantity >= 0,
    '请核实原设备运行记录和实际数量',
  );
  valid(
    id.safeParse(e.data.来源事件号).success,
    '设备实绩来源事件号需以英文或数字开头，仅限英文、数字及 . _ : -，最多80位',
  );
  const p: Report = {
    taskId: id.parse(t.id),
    areaCode: c.areaCode,
    node: 'EQUIPMENT_STATE_RECORD',
    eventId: id.parse(e.data.来源事件号),
    evidenceRef: text.parse(e.data.原始凭据),
    ...(b.siloCode ? { siloCode: b.siloCode } : { assetCode: b.assetCode }),
    startedAt: running!.time,
    endedAt: e.time,
    quantity,
    unit: text.parse(e.data.单位 || t.unit),
  };
  valid(date(p.startedAt) <= date(p.endedAt), '实绩时序不符');
  e.ehms = { report: p, device: b.deviceId };
}
