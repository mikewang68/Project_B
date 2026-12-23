import { readFileSync } from 'node:fs';
import { randomUUID, timingSafeEqual } from 'node:crypto';
import type { IncomingMessage, ServerResponse } from 'node:http';
import { z } from 'zod';
import { safety } from '../src/process/catalog';
import { steelTrial } from '../src/process/exchange';
import { progress, type Entry, type Task, type State } from '../src/process/workflow';
import {
  latestSafety,
  handover,
  reviewed,
  needsCheck,
  safetyFields,
  safetyNode,
  type SafetyState,
  type SafetyCommand,
  type Binding,
} from '../src/process/scs';
import type { Request } from '../src/process/engine';

const id = z
  .string()
  .min(1)
  .max(128)
  .regex(/^[^\s/?#\\]+$/)
  .refine((x) => x !== '.' && x !== '..');
const label = z.string().trim().min(1).max(300);
const stamp = z.string().datetime({ offset: true });
const positive = z.number().int().positive();
const scopes = { projectId: id, regionId: id, siteId: id };
const area: Record<string, [string, string[], string[]]> = {
  A1: ['AREA-RAIL-STEEL', ['P01', 'BAY-07', 'REBAR_HANDOVER'], ['CRANE-01', 'EQ-CRANE-02', 'CR-02']],
  A2: ['AREA-WH-STEEL', ['P02', 'BAY-07'], ['EQ-BRIDGE-07', 'BC-07']],
  B1: ['AREA-BULK-TIPPER', ['P03', 'TIP-01', 'TIP-02', 'TIP-03', 'TIP-04'], ['TIP-02', 'VEH-07']],
  B2: ['AREA-SILO-LOADING', ['P04', 'SILO-01'], ['VEH-08']],
  Y1: ['AREA-YARD-OPEN', ['P05', 'MAINT-01'], []],
};
function canonical(code: string) {
  return Object.hasOwn(area, code) ? area[code][0] : code;
}
function ensure(value: unknown, message: string): asserts value {
  if (!value) throw Error(message);
}
const settings = z
  .object({
    url: z.string().url(),
    ...scopes,
    bindings: z.array(
      z
        .object({
          template: id,
          station: label,
          deviceId: id,
          areaCode: id,
          workPosition: id,
          handover: label.optional(),
          destination: label.optional(),
        })
        .strict(),
    ),
    timeoutMs: z.number().int().min(200).max(15000).default(3500),
  })
  .strict();
// Only the isolated test harness can opt in to the loopback SCS simulator.
export function validScsOrigin(value: string) {
  if (!URL.canParse(value)) return false;
  const url = new URL(value);
  const host = url.hostname.replace(/\.$/, '');
  return (
    url.origin === value &&
    url.protocol === 'https:' &&
    !/(^|\.)(localhost|invalid)$/.test(host) &&
    !/^(127\.|0\.0\.0\.0$|\[::(?:1|ffff:7f[0-9a-f]{2}:[0-9a-f]+)?\]$)/.test(host) &&
    !(host === 'bpoc-node6' && url.port === '18444')
  );
}
export function readSafetyConfig(other: (string | undefined)[], replay = false) {
  const file = process.env.GY_SCS_CONFIG;
  const read = process.env.GY_SCS_READ_TOKEN,
    send = process.env.SCS_PSMS_INBOUND_SERVICE_TOKEN,
    receive = process.env.PSMS_REVOCATION_CALLBACK_TOKEN;
  const tokens = file ? [read, send, receive] : read ? [read] : [];
  ensure(
    tokens.every((t) => t && /^[!-~]{32,256}$/.test(t) && !other.includes(t)) &&
      new Set(tokens).size === tokens.length,
    '请为安全联锁分别配置独立的只读、调用和撤销凭据',
  );
  if (!file) return;
  let c: z.infer<typeof settings>;
  try {
    c = settings.parse(JSON.parse(readFileSync(file, 'utf8')));
    const u = new URL(c.url);
    const local = u.origin === c.url && u.protocol === 'http:' && u.hostname === '127.0.0.1' && !!u.port;
    if (!(replay ? local : validScsOrigin(c.url)) || process.env.NODE_TLS_REJECT_UNAUTHORIZED === '0') throw Error();
    for (const b of c.bindings) {
      const item = Object.values(area).find(([name]) => name === canonical(b.areaCode));
      if (!item || !item[1].includes(b.workPosition) || !item[2].includes(b.deviceId)) throw Error();
      if (b.template === 'TL-1203' && item === area.A2 && (!b.handover || !b.destination)) throw Error();
      if (b.template === 'FY-1204' && item !== area.A2) throw Error();
    }
  } catch {
    throw Error('请核对安全联锁配置、HTTPS 地址及工位设备映射');
  }
  const { projectId, regionId, siteId } = c;
  return { ...c, scope: { projectId, regionId, siteId }, send: send!, receive: receive! };
}
type Config = NonNullable<ReturnType<typeof readSafetyConfig>>;
export const safetyCommand = z
  .object({
    task: id,
    action: z.enum(['enable', 'disable', 'request', 'lookup', 'review', 'reviews', 'inspection', 'retry']),
    params: z.record(label, label).optional(),
  })
  .strict();
type Ledger = { entries: Entry[]; revision: number };
export type SafetyStore = { read: () => Ledger; append: (e: Entry) => void };
function record(t: Task, s: State, note: string, x?: SafetyState): Entry {
  return {
    task: t.id,
    index: s.index,
    node: s.received,
    system: safety,
    time: new Date().toISOString(),
    action: '安全联锁核对',
    note,
    scs: x,
  };
}
function checkSteelMapping(s: State) {
  ensure(!steelTrial(s.exchange?.line), '仓储钢材样例尚无会签的设备映射，不能使用 07 跨联锁或模拟设备申请许可');
}
export function bindingFor(c: Config, t: Task, s: State, device = s.facts.设备编号) {
  checkSteelMapping(s);
  return matchBinding(c, t, s, device);
}
function matchBinding(c: Config, t: Task, s: State, device: string) {
  const indoor = latestSafety(s)?.indoor;
  const matches = c.bindings.filter(
    (b) =>
      b.template === t.template &&
      b.station === s.facts.目标工位 &&
      b.deviceId === device &&
      (t.template !== 'TL-1203' ||
        (indoor
          ? canonical(b.areaCode) === area.A2[0] && b.handover === s.facts.转接区 && b.destination === s.facts.货位
          : canonical(b.areaCode) === area.A1[0])),
  );
  ensure(matches.length === 1, '安全联锁工位与设备映射待核对，不能申请或使用许可');
  return matches[0];
}
const sameBinding = (a: Binding | undefined, b: Binding) =>
  !!a &&
  a.station === b.station &&
  a.workPosition === b.workPosition &&
  a.deviceId === b.deviceId &&
  a.handover === b.handover &&
  a.destination === b.destination &&
  canonical(a.areaCode) === canonical(b.areaCode) &&
  a.template === b.template;
class MissingPermit extends Error {}
async function call(c: Config, path: string, body?: Record<string, unknown>) {
  let r: Response;
  try {
    r = await fetch(c.url + '/api/v1/psms/' + path + (body ? '' : '?' + new URLSearchParams(c.scope)), {
      method: body ? 'POST' : 'GET',
      headers: { Authorization: 'Bearer ' + c.send, 'Content-Type': 'application/json' },
      redirect: 'error',
      body: body ? JSON.stringify(body) : undefined,
      signal: AbortSignal.timeout(c.timeoutMs),
    });
  } catch {
    throw Error('安全联锁断连或超时，结果未确认');
  }
  if (!body && /^permits\/[^/]+$/.test(path) && r.status === 404)
    throw new MissingPermit('安全侧查无原许可，停单核对撤销清单后重新启用围栏并申请新许可');
  ensure(r.ok, '安全联锁返回 HTTP ' + r.status + '，请核对权限、范围与原请求');
  const result = await r.json().catch(() => null);
  ensure(
    result &&
      typeof result === 'object' &&
      !JSON.stringify(result).includes(c.send) &&
      !JSON.stringify(result).includes(c.receive),
    '安全联锁响应无效',
  );
  return result as Record<string, unknown>;
}
const permitSchema = z.object({
  ...scopes,
  requestId: id,
  taskId: id,
  taskVersion: positive,
  stage: label,
  action: label,
  permitId: id,
  permitRevision: positive,
  clearanceScope: z.object({ areaCode: id, workPosition: id, deviceId: id, fenceIds: z.array(label).min(1) }),
  permitStatus: label,
  clearanceConclusion: label,
  psmsPermitLabel: label.optional(),
  psmsClearanceLabel: label.optional(),
  validUntil: stamp,
  issuedAt: stamp,
  assessedAt: stamp,
  verifierRole: label,
  evidenceRefs: z.array(label).min(1),
  riskLevel: label,
  riskLabel: label.optional(),
});
function checkScope(c: Config, r: Record<string, unknown>) {
  for (const [k, v] of Object.entries(c.scope))
    ensure(r[k] === undefined || r[k] === v, '安全联锁项目、区域或场站不符');
}
const permitPath = (permitId: string) => 'permits/' + encodeURIComponent(id.parse(permitId));
function checkPermit(
  c: Config,
  t: Task,
  x: SafetyState,
  result: Record<string, unknown>,
  body?: Record<string, unknown>,
) {
  const b = x.binding!,
    old = x.permit,
    source = body || old!;
  checkScope(c, result);
  const p = permitSchema.parse(result),
    scope = p.clearanceScope;
  ensure(
    p.taskId === t.id &&
      p.stage === source.stage &&
      p.action === source.action &&
      p.requestId === source.requestId &&
      p.taskVersion === source.taskVersion &&
      canonical(scope.areaCode) === canonical(b.areaCode) &&
      scope.workPosition === b.workPosition &&
      scope.deviceId === b.deviceId,
    '安全许可与当前工单、工序、区域、工位或设备不符',
  );
  if (!body)
    ensure(old && p.permitId === old.permitId && p.permitRevision >= old.permitRevision, '原许可编号或版本不符');
  ensure(
    p.permitStatus === 'VALID' &&
      p.clearanceConclusion === 'CLEAR' &&
      !result.revocation &&
      (!p.psmsPermitLabel || p.psmsPermitLabel === '有效') &&
      (!p.psmsClearanceLabel || p.psmsClearanceLabel === '通过') &&
      Date.parse(p.validUntil) > Date.now() &&
      Date.parse(p.issuedAt) <= Date.now() &&
      Date.parse(p.assessedAt) <= Date.now(),
    '未取得有效清场许可或许可已过期',
  );
  const {
    permitId,
    permitRevision,
    requestId,
    taskVersion,
    stage,
    action,
    validUntil,
    assessedAt,
    verifierRole,
    evidenceRefs,
  } = p;
  return {
    permitId,
    permitRevision,
    requestId,
    taskVersion,
    stage,
    action,
    validUntil,
    assessedAt,
    verifierRole,
    evidenceRefs,
    risk: p.riskLabel || p.riskLevel,
    fences: scope.fenceIds,
  };
}
const actionName = (t: Task, x: SafetyState) =>
  x.indoor ? '入库吊装' : t.template.startsWith('TL-') ? '卸车' : '装车';
function prepare(c: Config, t: Task, s: State, cmd: SafetyCommand, x: SafetyState): SafetyState['pending'] {
  const a = cmd.action,
    d = cmd.params || {};
  if (a === 'retry') {
    ensure(x.pending, '没有待重试的安全请求');
    if (x.pending.action === 'enable' || x.pending.action === 'request') checkSteelMapping(s);
    return x.pending;
  }
  ensure(!x.pending, '上次请求结果不明，请按原号重试');
  if (x.missing) ensure(a === 'enable' || a === 'inspection', '旧许可已失效，请先人工核对停单及撤销清单');
  if (a === 'inspection' || a === 'lookup' || a === 'reviews') return;
  const common = { ...c.scope, taskId: t.id };
  if (a === 'review') {
    ensure(x.revokedAt && x.revokedId && !reviewed(x), '请先核实撤销记录');
    const verified = stamp.parse(d.fieldVerifiedAt);
    ensure(
      Date.parse(verified) > Date.parse(x.revokedAt) && Date.parse(verified) <= Date.now(),
      '现场复测必须晚于撤销且不晚于当前时间',
    );
    return {
      action: a,
      body: {
        ...common,
        reviewRequestId: 'CHK-' + randomUUID(),
        rectificationEvidenceRefs: d.rectification ? [d.rectification] : [],
        fieldVerificationEvidenceRefs: [label.parse(d.verification)],
        fieldVerifiedBy: label.parse(d.fieldVerifiedBy),
        fieldVerificationRole: label.parse(d.fieldVerificationRole),
        fieldVerifiedAt: verified,
        authorizationBasis: label.parse(d.authorizationBasis),
      },
    };
  }
  // 保留原围栏的停用通道，禁止利用未会签的首单映射新开围栏或申请许可。
  const b = (a === 'disable' ? matchBinding : bindingFor)(
    c,
    t,
    s,
    a === 'enable' && x.indoor && !x.binding ? id.parse(d.deviceId) : s.facts.设备编号,
  );
  ensure(!x.binding || sameBinding(x.binding, b), '安全映射已变化，须人工核对');
  x.binding = b;
  const base = { ...common, areaCode: b.areaCode, workPosition: b.workPosition, taskVersion: s.history.length };
  if (a === 'enable' || a === 'disable') {
    if (a === 'enable')
      ensure(
        !x.enabled &&
          ((!s.held && safetyNode(s)) || (x.missing && !x.revokedAt && d.confirm === '已核对重启停单及撤销清单')),
        '请在清场或许可节点启用工位围栏，重启后须先核对撤销清单',
      );
    else
      ensure(
        x.enabled && !s.held && !s.sent && (!s.remaining || (handover(s) && !x.indoor)) && !s.current?.dispatch,
        '仅允许在作业量完成、无挂起和在途指令时停用',
      );
    return {
      action: a,
      body: {
        ...base,
        eventId: 'SIG-' + randomUUID(),
        source: 'PSMS',
        operation: a === 'enable' ? 'ENABLE' : 'DISABLE',
        effectiveAt: new Date().toISOString(),
      },
    };
  }
  ensure(x.enabled && (safetyNode(s) || s.held || !!s.facts.许可号), '请先启用对应工位的围栏业务信号');
  ensure(!x.revokedAt || reviewed(x), '原许可已撤销，必须先取得有效期内的现场复查闭环');
  ensure(!handover(s) || x.indoor || s.held, '请先停用室外围栏并独立核验室内桥机');
  ensure(
    !x.permit || !!x.revokedAt || x.status !== 'VALID' || Date.parse(x.permit.validUntil) <= Date.now(),
    '原许可尚有效，请先回查',
  );
  return {
    action: 'request',
    body: {
      ...base,
      requestId: 'REQ-' + randomUUID(),
      deviceId: b.deviceId,
      stage: x.permit?.stage || t.steps[s.index].title,
      action: actionName(t, x),
      requestedAt: new Date().toISOString(),
      ...(x.revokedId ? { originalPermitId: x.revokedId } : {}),
    },
  };
}

function hold(t: Task, s: State, x: SafetyState, reason: string, at: string, permitId = x.permit!.permitId) {
  x.revokedId = permitId;
  delete x.reviewId;
  delete x.reviewRequestId;
  delete x.reviewUntil;
  x.status = 'REVOKED';
  x.revokedAt = at;
  x.reviewed = false;
  x.reason = reason;
  delete x.pending;
  delete x.error;
  const e = record(t, s, reason, x);
  e.action = '许可撤销';
  e.fault = '许可撤销';
  e.incident = 'YC-SCS-' + randomUUID();
  e.data = { 原许可: permitId, 发生时间: at, 原因: reason };
  return e;
}
function missingEntry(t: Task, s: State, x: SafetyState, error: Error) {
  x.status = 'NOT_FOUND';
  x.error = error.message;
  x.missing = true;
  x.enabled = false;
  const e = record(t, s, error.message, x);
  e.action = '原许可失效';
  if (!s.held) {
    e.fault = '许可查无记录';
    e.incident = 'YC-SCS-' + randomUUID();
  }
  return e;
}
function fromRevocation(t: Task, s: State, x: SafetyState, r: Record<string, unknown>) {
  const v = event.parse(r.revocation);
  ensure(
    v.taskId === t.id &&
      v.permitId === r.permitId &&
      v.permitRevision === r.permitRevision &&
      canonical(v.areaCode) === canonical(x.binding!.areaCode) &&
      v.workPosition === x.binding!.workPosition &&
      v.action === actionName(t, x),
    '撤销明细与原任务不符',
  );
  const e = hold(t, s, x, v.reason, v.occurredAt, v.permitId);
  x.revokedEvent = v.eventId;
  e.revocation = { permitId: v.permitId, eventId: v.eventId, payload: JSON.stringify(v) };
  Object.assign(e.data!, { 来源事件号: v.eventId, 证据: v.evidenceRef, 许可版本: String(v.permitRevision) });
  return e;
}
const closedReview = z.object({
  reviewValidUntil: stamp,
  fieldVerifiedAt: stamp,
  fieldVerifiedBy: label,
  fieldVerificationRole: label,
  authorizationBasis: label,
  fieldVerificationEvidenceRefs: z.array(label).min(1),
  blockingReasons: z.array(label).length(0),
  observedOccupancy: z.object({
    areaCode: id,
    occupancyConclusion: z.literal('CLEAR'),
    sensorOnline: z.literal(true),
    observedAt: stamp,
    personnelWorking: z.literal(false),
    vehiclePresent: z.literal(false),
    fenceInsidePersonCount: z.literal(0),
    fenceBufferPersonCount: z.literal(0),
  }),
  continuousConditions: z.array(z.object({ key: label, result: z.literal('PASS') })).min(1),
});
export function reviewApproved(r: Record<string, unknown>, x: SafetyState, now = Date.now()) {
  if (r.reviewStatus !== 'CLOSED_READY_FOR_REAPPLY' || r.reapplyAllowed !== true) return false;
  const a = closedReview.safeParse(r);
  if (!a.success) return false;
  const d = a.data;
  return (
    ['PSMS_ZONE_FENCE_SIGNAL', 'OBSERVED_OCCUPANCY'].every((k) =>
      d.continuousConditions.some((item) => item.key === k),
    ) &&
    canonical(d.observedOccupancy.areaCode) === canonical(x.binding!.areaCode) &&
    Date.parse(d.fieldVerifiedAt) > Date.parse(x.revokedAt!) &&
    Date.parse(d.fieldVerifiedAt) <= now &&
    Date.parse(d.observedOccupancy.observedAt) >= Date.parse(x.revokedAt!) &&
    Date.parse(d.observedOccupancy.observedAt) <= now &&
    Date.parse(d.reviewValidUntil) > now
  );
}
const inspectionSchema = z.object({
  authorityOwner: z.literal('SCS_SAFETY_INSPECTION'),
  sourceEventId: id,
  areaCode: id,
  inspectionPoint: label,
  responsibleRole: label,
  inspectionConclusion: z.enum(['HAZARD_FOUND', 'RECTIFYING', 'CLOSED']),
  conclusion: label.optional(),
  hazardSummary: label.nullish(),
  affectedLocations: z.array(label).optional(),
  occurredAt: stamp,
  evidenceRefs: z.array(label),
});
export async function performSafety(c: Config, store: SafetyStore, t: Task, cmd: SafetyCommand) {
  const start = store.read(),
    s = progress(t, start.entries);
  ensure(s.accepted && !s.closed && !s.finished, '仅允许办理在制工单');
  const x = { ...latestSafety(s) };
  const pending = prepare(c, t, s, cmd, x);
  const op = pending?.action || cmd.action;
  if (pending && !x.pending) {
    x.pending = pending;
    const e = record(t, s, '安全请求待确认', x);
    e.action = '安全联锁请求';
    store.append(e);
  }
  const version = store.read().revision;
  const body = pending?.body;
  const unchanged = () => ensure(store.read().revision === version, '工艺台账已更新，请复查原请求');
  let e = record(t, s, '安全联锁核对', x);
  try {
    delete x.error;
    if (op === 'inspection') {
      const sid = id.parse(cmd.params?.sourceEventId);
      const b = bindingFor(c, t, s);
      const res = await call(c, 'inspections/' + encodeURIComponent(sid));
      checkScope(c, res);
      const item = inspectionSchema.parse(res);
      ensure(
        item.sourceEventId === sid &&
          canonical(item.areaCode) === canonical(b.areaCode) &&
          (!item.conclusion || item.conclusion === item.inspectionConclusion),
        '巡检编号或区域不符',
      );
      unchanged();
      const prev = start.entries.find(
        (row) =>
          row.data?.来源事件号 === sid && (row.data?.归属 === item.authorityOwner || row.action === '巡检登记'),
      );
      if (prev) {
        ensure(prev.task === t.id && prev.data?.归属 === item.authorityOwner, '该来源事件已登记，请核对原记录');
        return;
      }
      e = record(t, s, '安全巡检 · ' + item.inspectionConclusion);
      e.action = '巡检来源核对';
      e.data = {
        归属: item.authorityOwner,
        来源事件号: sid,
        作业区域: item.areaCode,
        巡检点: item.inspectionPoint,
        责任岗位: item.responsibleRole,
        巡检结论: item.inspectionConclusion,
        隐患: item.hazardSummary || '',
        影响库位: item.affectedLocations?.join('、') || '',
        发生时间: item.occurredAt,
        证据: item.evidenceRefs.join('、'),
      };
      if (item.inspectionConclusion !== 'CLOSED' && !s.held) {
        e.incident = 'YC-SCS-' + randomUUID();
        e.fault = '巡检隐患';
      }
    } else if (op === 'enable' || op === 'disable') {
      const r = await call(c, 'zone-signals', body);
      checkScope(c, r);
      ensure(
        r.eventId === body!.eventId &&
          r.physicalControlLinked === false &&
          r.applyStatus === 'APPLIED' &&
          ['taskId', 'taskVersion', 'operation', 'workPosition', 'source'].every((k) => r[k] === body![k]) &&
          canonical(String(r.areaCode)) === canonical(x.binding!.areaCode) &&
          r.canonicalAreaCode === canonical(x.binding!.areaCode),
        '围栏回执未确认、已过时或与原信号不符',
      );
      x.enabled = op === 'enable';
      e.note = x.enabled ? '工位围栏业务信号已启用' : '工位围栏业务信号已停用';
      e.action = '围栏业务信号';
      e.data = {
        来源事件号: String(body!.eventId),
        发生时间: String(body!.effectiveAt),
        工位: x.binding!.workPosition,
      };
      if (op === 'disable' && handover(s) && !x.indoor) {
        e.scs = { enabled: false, indoor: true };
        e.note = '室外门机围栏信号已停用，待独立核验室内桥机';
      }
      if (op === 'enable' && x.missing) {
        delete x.missing;
        delete x.permit;
        delete x.status;
        delete x.reason;
        e.note = '已人工核对重启停单及撤销清单，围栏业务信号已重新启用';
      }
    } else if (op === 'review' || op === 'reviews') {
      ensure(x.revokedAt && x.revokedId, '没有待复查的撤销许可');
      const r = await call(c, permitPath(x.revokedId) + '/reviews', body);
      const rid = body?.reviewRequestId || x.reviewRequestId;
      ensure(body ? !Array.isArray(r) : Array.isArray(r), '复查响应结构不符');
      const list = Array.isArray(r) ? r : [r];
      const match = list.filter((v) => v?.reviewRequestId === rid);
      ensure(rid && match.length === 1, '未找到唯一的原复查请求');
      const result = match[0];
      checkScope(c, result);
      ensure(
        result.taskId === t.id &&
          result.originalPermitId === x.revokedId &&
          result.originalPermitStatus === 'REVOKED' &&
          result.originalRevocationImmutable === true &&
          ((!result.originalRevocation && result.reapplyAllowed === false) ||
            (result.originalRevocation?.eventId === x.revokedEvent &&
              result.originalRevocation?.permitId === x.revokedId &&
              result.originalRevocation.taskId === t.id &&
              result.originalRevocation.statusCode === 'REVOKED' &&
              Date.parse(result.originalRevocation.occurredAt) === Date.parse(x.revokedAt))) &&
          typeof result.reviewStatus === 'string',
        '原单复查回执与工单或许可不符',
      );
      x.reviewRequestId = String(rid);
      x.reviewId = id.parse(result.reviewId);
      x.reviewed = reviewApproved(result, x);
      x.reviewUntil = x.reviewed ? result.reviewValidUntil : undefined;
      e.action = '原许可复查';
      e.note = x.reviewed ? '现场复查闭环，必须重申新许可' : '复查未闭环，禁止恢复';
      e.data = {
        复查号: x.reviewId,
        申请号: x.reviewRequestId,
        原许可: x.revokedId,
        复查结果: result.reviewStatus,
        复查有效期: x.reviewUntil || '未生效',
      };
    } else {
      const request = op === 'request';
      ensure(request || x.permit, '尚无原许可');
      const r = await call(c, request ? 'permits/requests' : permitPath(x.permit!.permitId), body);
      checkScope(c, r);
      ensure(
        r.taskId === t.id && (request ? r.requestId === body!.requestId : r.permitId === x.permit!.permitId),
        '安全回执未关联原任务',
      );
      e.action = request ? '申请安全许可' : '回查安全许可';
      if (r.permitStatus === 'REVOKED') {
        const revoked = id.parse(r.permitId);
        if (x.revokedId !== revoked) e = fromRevocation(t, s, x, r);
        else e.note = '原许可仍已撤销';
      } else if (
        ['REJECTED', 'INDETERMINATE', 'EXPIRED'].includes(String(r.permitStatus)) ||
        r.clearanceConclusion === 'UNKNOWN' ||
        r.clearanceConclusion === 'OCCUPIED' ||
        (typeof r.validUntil === 'string' && Date.parse(r.validUntil) <= Date.now())
      ) {
        x.status = 'REJECTED';
        x.reason = '安全许可未通过 · ' + String(r.permitStatus);
        e.note = x.reason;
      } else {
        const p = checkPermit(c, t, x, r, body);
        ensure(
          !start.entries.some(
            (row) => row.scs?.revokedId === p.permitId || row.revocation?.permitId === p.permitId,
          ),
          '原许可已撤销，忽略迟到的有效回执',
        );
        if (request)
          ensure(
            !start.entries.some((row) => row.scs?.permit?.permitId === p.permitId),
            '许可编号已使用，请核对安全侧台账',
          );
        ensure(
          !x.revokedAt || (request && reviewed(x) && p.permitId !== x.permit?.permitId),
          '撤销后必须复查并取得新许可',
        );
        x.permit = p;
        x.status = 'VALID';
        delete x.revokedAt;
        delete x.revokedId;
        delete x.revokedEvent;
        delete x.reviewUntil;
        delete x.reviewRequestId;
        delete x.reviewed;
        delete x.reviewId;
        delete x.reason;
        e.note = '已核对限时许可 · ' + p.permitId;
        e.data = {
          许可号: p.permitId,
          许可到期: p.validUntil,
          核验岗位: p.verifierRole,
          风险: p.risk,
          发生时间: p.assessedAt,
          证据: p.evidenceRefs.join('、'),
        };
      }
    }
    unchanged();
    delete x.pending;
    store.append(e);
  } catch (err) {
    unchanged();
    if (err instanceof MissingPermit && !x.revokedAt) {
      store.append(missingEntry(t, s, x, err));
      throw err;
    }
    const msg =
      err instanceof Error && !(err instanceof z.ZodError)
        ? err.message
        : '安全回执字段不完整或格式不符，请核对契约';
    if (op !== 'inspection') {
      x.error = msg;
      // 只有明确拒绝且未执行的请求可重新制单，断连、冲突和不明响应保留原报文。
      if (/^安全联锁返回 HTTP (400|403|422) /.test(msg)) delete x.pending;
      if (op === 'enable') {
        x.enabled = false;
        if (!x.pending && !x.missing) delete x.binding;
      }
      store.append(record(t, s, msg, x));
    }
    throw Error(msg);
  }
}
export async function verifySafety(c: Config, t: Task, s: State, req: Request, store: SafetyStore) {
  const x = latestSafety(s);
  if (req.action === '反馈并归档')
    ensure(!x?.enabled && !x?.pending && !x?.error, '请先核对并停用工位围栏业务信号');
  if (!needsCheck(s, req.action)) return;
  ensure(
    x?.enabled && x.permit && !x.pending && !x.error && x.status === 'VALID' && !x.revokedAt,
    '请先取得并核对清场许可，撤销、过期或待核对时禁止继续',
  );
  ensure(sameBinding(x.binding, bindingFor(c, t, s)), '工位设备范围已变化，禁止继续');
  const p = x.permit;
  if (t.template === 'TL-1203' && s.index >= 2 && req.action !== '复核恢复')
    ensure(
      x.indoor && canonical(x.binding!.areaCode) === area.A2[0] && p.action === '入库吊装',
      '桥机接手前必须单独取得室内许可',
    );
  ensure(Date.parse(p.validUntil) > Date.now(), '许可已过期，请重新申请');
  if (s.current?.dispatch && req.action !== '复核恢复')
    ensure(s.facts.许可号 === p.permitId, '须先核验当前许可号');
  if (s.sent?.data?.许可号 && s.sent.data.许可号 !== p.permitId)
    ensure(
      req.action === '复核恢复' && req.data.恢复方式 !== '续作',
      '旧指令的许可已失效，请核对原指令结果或重派剩余量',
    );
  for (const [k, v] of Object.entries(safetyFields(s, req.action)))
    ensure(req.data[k] === v, '请使用安全联锁回执 · ' + k);
  const r = await call(c, permitPath(p.permitId)).catch((err) => {
    const latest = progress(t, store.read().entries);
    if (err instanceof MissingPermit && latest.history.length === s.history.length)
      store.append(missingEntry(t, s, { ...x }, err));
    throw err;
  });
  checkScope(c, r);
  if (r.permitStatus === 'REVOKED' && r.taskId === t.id && r.permitId === p.permitId) {
    const latest = progress(t, store.read().entries),
      current = latestSafety(latest);
    if (current?.permit?.permitId === p.permitId && !current.revokedAt)
      store.append(fromRevocation(t, latest, { ...current }, r));
    throw Error('安全许可已撤销');
  }
  const live = checkPermit(c, t, x, r);
  ensure(live.permitRevision === p.permitRevision && live.validUntil === p.validUntil, '许可版本已变化，请先回查');
}

export const revokePath = '/api/integrations/scs/permit-revocations';
const event = z
  .object({
    eventId: id,
    taskId: id,
    permitId: id,
    permitRevision: positive,
    areaCode: id,
    workPosition: id,
    action: label,
    status: z.literal('撤销'),
    statusCode: z.literal('REVOKED'),
    occurredAt: stamp,
    reason: label,
    evidenceRef: label,
    triggeredBy: label.optional(),
  })
  .strict();
export async function acceptRevocation(
  c: Config | undefined,
  store: SafetyStore,
  tasks: Task[],
  req: IncomingMessage,
  res: ServerResponse,
) {
  res.setHeader('Cache-Control', 'no-store');
  res.setHeader('Content-Type', 'application/json;charset=utf-8');
  if (req.method !== 'POST') return res.writeHead(405).end();
  const sent = Buffer.from(req.headers.authorization || ''),
    want = Buffer.from('Bearer ' + c?.receive);
  if (
    !c ||
    req.socket.remoteAddress !== '127.0.0.1' ||
    sent.length !== want.length ||
    !timingSafeEqual(sent, want)
  )
    return res.writeHead(403).end();
  try {
    let raw = '';
    req.setEncoding('utf8');
    for await (const chunk of req) {
      raw += chunk;
      if (raw.length > 16384) return res.writeHead(413).end();
    }
    const v = event.parse(JSON.parse(raw));
    if (req.headers['idempotency-key'] !== v.eventId) return res.writeHead(400).end();
    const { entries } = store.read(),
      payload = JSON.stringify(v);
    const ack = () =>
      res.end(
        JSON.stringify({ ok: true, eventId: v.eventId, permitId: v.permitId, subsequentActionBlocked: true }),
      );
    const previous = entries.find((e) => e.revocation?.eventId === v.eventId);
    if (previous) {
      const prior = event.parse(JSON.parse(previous.revocation!.payload));
      // 推送正文可能省略回查对象中的操作人。其余业务字段必须一致。
      if (prior.triggeredBy && v.triggeredBy && prior.triggeredBy !== v.triggeredBy)
        return res.writeHead(409).end();
      return JSON.stringify({ ...prior, triggeredBy: undefined }) ===
        JSON.stringify({ ...v, triggeredBy: undefined })
        ? ack()
        : res.writeHead(409).end();
    }
    const task = tasks.find((t) => t.id === v.taskId);
    if (!task) return res.writeHead(404).end();
    const s = progress(task, entries),
      x = { ...latestSafety(s) };
    const issued = s.history.find((e) => e.scs?.permit?.permitId === v.permitId)?.scs;
    // 撤销可先于签发响应到达。按已落账的在途申请校验范围，先挂起，再拒绝迟到的有效应答。
    const pending = !issued && x.pending?.action === 'request' ? x.pending.body : undefined;
    const p = issued?.permit || pending,
      b = issued?.binding || x.binding;
    if (!p || !b) return res.writeHead(404).end();
    if (
      p.action !== v.action ||
      canonical(b.areaCode) !== canonical(v.areaCode) ||
      b.workPosition !== v.workPosition
    )
      return res.writeHead(409).end();
    let e: Entry;
    if ((pending || x.permit?.permitId === v.permitId) && x.revokedId !== v.permitId && !s.finished && !s.closed) {
      e = hold(task, s, x, v.reason, v.occurredAt, v.permitId);
      x.revokedEvent = v.eventId;
    } else {
      e = record(task, s, '原许可撤销凭据补录');
      e.action = '撤销回传确认';
    }
    e.revocation = { eventId: v.eventId, permitId: v.permitId, payload };
    e.data = {
      来源事件号: v.eventId,
      原许可: v.permitId,
      许可版本: String(v.permitRevision),
      发生时间: v.occurredAt,
      原因: v.reason,
      证据: v.evidenceRef,
    };
    store.append(e);
    return ack();
  } catch (err) {
    return res.writeHead(err instanceof z.ZodError || err instanceof SyntaxError ? 400 : 503).end();
  }
}
