/**
 * DTS ↔ S1 工艺管理系统（PSMS）前端只读客户端（SYS-I-10/14 · GYE053/GYE073）
 *
 * 严格遵循《04-DTS-数字孪生.md》契约：
 * 1. 仅按 taskId 合并计划与执行数据（严禁按 planId、数组下标或 plan.version === execution.version 匹配）；
 * 2. 仅当 plans 与 executions 外层 revision 一致时组合展示，否则保留上次完整快照并重试重读；
 * 3. 忽略乱序旧请求覆盖，组件卸载时立即停止轮询并中止在途请求；
 * 4. 工艺实际完成量 (completedQty)、仓储收货量 (receivedQty) 与工序百分比 (progress) 分别展示；
 * 5. 字段为空严格标注“暂无数据”，不自行推断设备位置或生成进度；不可达/超时/403 提示数据过期与最后成功时间，
 *    严禁自动切回模拟值；
 * 6. 任务跳转 {基址}/process/records?taskId=...&from=dts，工艺异常跳转 {基址}/process/exceptions?exceptionId=...&from=dts，
 *    仓储异常按归属转仓储（绝不拼工艺链接），浏览器网络请求与 URL 绝不含 GY_DTS_READ_TOKEN 等服务凭据。
 */

export interface PsmsPlanRecord {
  taskId: string
  planId?: string | null
  version?: string | null // 原单版本字符串
  lineId?: string | null
  route?: string | null
  cargo?: string | null
  spec?: string | null
  plannedQty?: number | null
  unit?: string | null
  area?: string | null
  startAt?: string | null
  endAt?: string | null
}

export interface PsmsExceptionObject {
  exceptionId?: string | null
  exception_id?: string | null
  eventId?: string | null
  event_id?: string | null
  locationCode?: string | null
  location_code?: string | null
  location?: string | null
  countId?: string | null
  count_id?: string | null
  owner?: string | null
  exceptionOwner?: string | null
  sourceSystem?: string | null
  source_system?: string | null
  system?: string | null
  domain?: string | null
  category?: string | null
  type?: string | null
  status?: string | null
  title?: string | null
  message?: string | null
  summary?: string | null
  reason?: string | null
  description?: string | null
}

export interface PsmsExecutionRecord {
  taskId: string
  version?: number | null // 工序记录数
  route?: string | null
  cargo?: string | null
  spec?: string | null
  stage?: string | null
  step?: number | null
  node?: string | null
  status?: string | null
  closeReason?: string | null
  progress?: number | null
  completedQty?: number | null
  receivedQty?: number | null
  unit?: string | null
  device?: string | null
  workPosition?: string | null
  location?: string | null
  track?: string | null
  storage?: string | null
  waitReason?: string | null
  blocked?: boolean | null
  exceptionOwner?: string | null
  exceptionId?: string | null
  exception?: string | PsmsExceptionObject | Array<string | PsmsExceptionObject> | null
  updatedAt?: string | null
}

export interface PsmsRawListResponse<T> {
  revision: number
  data: T[]
}

export type PsmsExceptionOwner = 'PSMS' | 'WMS' | null

export interface PsmsNormalizedException {
  exceptionId: string | null
  summary: string | null
  owner: PsmsExceptionOwner
  status: string | null
  locationCode?: string | null
  countId?: string | null
  eventId?: string | null
}

export interface PsmsMergedTaskItem {
  taskId: string
  hasPlan: boolean
  hasExecution: boolean
  planId: string | null
  planVersion: string | null
  lineId: string | null
  route: string | null
  cargo: string | null
  spec: string | null
  plannedQty: number | null
  area: string | null
  startAt: string | null
  endAt: string | null
  executionVersion: number | null
  stage: string | null
  step: number | null
  node: string | null
  status: string | null
  isArchived: boolean
  closeReason: string | null
  progress: number | null
  completedQty: number | null
  receivedQty: number | null
  unit: string | null
  device: string | null
  workPosition: string | null
  location: string | null
  track: string | null
  storage: string | null
  waitReason: string | null
  blocked: boolean | null
  exceptionId: string | null
  exception: string | null
  exceptionOwner: PsmsExceptionOwner
  exceptions: PsmsNormalizedException[]
  updatedAt: string | null
}

export interface PsmsProgressCounts {
  total: number
  active: number
  archived: number
  blocked: number
  withException: number
}

/** 会话/网关进程内已观察到的正式工艺异常（供两次挂起恢复后按原 exceptionId 分别复核；非上游全量历史表） */
export interface PsmsObservedException {
  taskId: string
  exceptionId: string
  summary: string | null
  owner: 'PSMS'
  isCurrent: boolean
  status?: string | null
  firstObservedAt?: string | null
  lastObservedAt?: string | null
  lastRevision?: number | null
}

export interface PsmsProgressSnapshotResponse {
  ok: boolean
  enabled?: boolean
  source?: string
  projectId?: string
  regionId?: string
  regionIsolated?: boolean
  revision: number | null
  stale: boolean
  lastSuccessAt: string | null
  refreshIntervalMs?: number
  psmsPageBaseUrl?: string
  upstreamStatus?: number
  attempts?: number
  errorCode?: string
  errorMessage?: string
  items: PsmsMergedTaskItem[]
  activeItems?: PsmsMergedTaskItem[]
  archivedItems?: PsmsMergedTaskItem[]
  counts?: PsmsProgressCounts
  observedExceptions?: PsmsObservedException[]
}

export interface PsmsProgressState {
  loading: boolean
  hasLoadedOnce: boolean
  ok: boolean
  enabled: boolean
  regionId: string
  regionIsolated: boolean
  revision: number | null
  stale: boolean
  lastSuccessAt: string | null
  refreshIntervalMs: number
  psmsPageBaseUrl: string
  errorCode: string
  errorMessage: string
  items: PsmsMergedTaskItem[]
  activeItems: PsmsMergedTaskItem[]
  archivedItems: PsmsMergedTaskItem[]
  counts: PsmsProgressCounts
  observedExceptions: PsmsObservedException[]
}

/**
 * 合并已观察工艺异常（严格只收 owner 非 WMS 且有正式 exceptionId 的工艺异常，按 taskId+exceptionId 去重）。
 * 用于：① paired 直连模式下端侧保留历史挂起异常号；② aggregated 模式下补齐上游返回快照并刷新 isCurrent。
 */
export function mergeObservedPsmsExceptions(
  prev: PsmsObservedException[] | undefined,
  serverList: PsmsObservedException[] | undefined,
  currentItems: PsmsMergedTaskItem[],
): PsmsObservedException[] {
  const map = new Map<string, PsmsObservedException>()
  const put = (raw: Partial<PsmsObservedException> & { taskId?: string | null; exceptionId?: string | null }) => {
    const tid = cleanStr(raw.taskId)
    const eid = cleanStr(raw.exceptionId)
    const own = normalizeExplicitOwner(raw.owner)
    if (!tid || !eid || own === 'WMS') return
    const key = `${tid}::${eid}`
    const old = map.get(key)
    map.set(key, {
      taskId: tid,
      exceptionId: eid,
      summary: cleanStr(raw.summary) ?? old?.summary ?? null,
      owner: 'PSMS',
      isCurrent: Boolean(raw.isCurrent ?? old?.isCurrent ?? false),
      status: cleanStr(raw.status) ?? old?.status ?? null,
      firstObservedAt: cleanStr(raw.firstObservedAt) ?? old?.firstObservedAt ?? new Date().toISOString(),
      lastObservedAt: cleanStr(raw.lastObservedAt) ?? old?.lastObservedAt ?? new Date().toISOString(),
      lastRevision: raw.lastRevision ?? old?.lastRevision ?? null,
    })
  }
  for (const e of prev ?? []) put(e)
  // Record current items' formal PSMS exceptions
  for (const item of currentItems) {
    const candidates = item.exceptions?.length
      ? item.exceptions
      : [{ exceptionId: item.exceptionId, summary: item.exception, owner: item.exceptionOwner }]
    for (const ex of candidates) {
      if (ex && ex.owner !== 'WMS' && ex.exceptionId) {
        put({
          taskId: item.taskId,
          exceptionId: ex.exceptionId,
          summary: ex.summary ?? item.exception,
          owner: 'PSMS',
          isCurrent: item.exceptionId === ex.exceptionId && !item.isArchived,
          status: item.status,
          lastRevision: null,
        })
      }
    }
  }
  for (const e of serverList ?? []) put(e)
  // Exact isCurrent refresh from latest currentItems snapshot
  for (const [key, val] of map.entries()) {
    const item = currentItems.find((it) => it.taskId === val.taskId)
    if (item) {
      map.set(key, { ...val, isCurrent: Boolean(!item.isArchived && item.exceptionId === val.exceptionId) })
    }
  }
  return Array.from(map.values())
}

export const EMPTY_DATA_LABEL = '暂无数据'

// 对齐 2026-12-22 工艺侧确认单：归档栏严格接收「已归档」「已关闭」「已取消」，不依赖“已完成”或“已挂起”字样
const ARCHIVED_STATUSES = new Set([
  '已归档',
  '已关闭',
  '已取消',
  'ARCHIVED',
  'CLOSED',
  'CANCELLED',
  'CANCELED',
])

const FORBIDDEN_URL_CREDENTIAL_KEYS = [
  'token',
  'jwt',
  'access_token',
  'id_token',
  'authorization',
  'password',
  'secret',
  'gy_dts_read_token',
]

function cleanStr(val: unknown): string | null {
  if (val === null || val === undefined) return null
  const s = String(val).trim()
  return s.length > 0 ? s : null
}

function cleanNum(val: unknown): number | null {
  if (val === null || val === undefined || typeof val === 'boolean') return null
  if (typeof val === 'number') return Number.isFinite(val) ? val : null
  const s = String(val).trim()
  if (!s) return null
  const n = Number(s)
  return Number.isFinite(n) ? n : null
}

export function isValidRevision(val: unknown): val is number {
  return typeof val === 'number' && Number.isInteger(val) && Number.isFinite(val)
}

export function isArchivedPsmsStatus(status?: string | null): boolean {
  const s = cleanStr(status)
  if (!s) return false
  return ARCHIVED_STATUSES.has(s) || ARCHIVED_STATUSES.has(s.toUpperCase())
}

function normalizeExplicitOwner(val: unknown): PsmsExceptionOwner {
  const s = cleanStr(val)
  if (!s) return null
  const up = s.toUpperCase()
  if (up === 'WMS' || up === 'S2' || up === 'S2-WMS' || up === 'WAREHOUSE' || up === 'STORAGE' || s.includes('仓储')) {
    return 'WMS'
  }
  if (up === 'PSMS' || up === 'S1' || up === 'S1-PSMS' || s.includes('工艺')) {
    return 'PSMS'
  }
  return null
}

function detectExceptionOwner(
  explicitOwner: unknown,
  topOwner: PsmsExceptionOwner,
  exceptionId: string | null,
  ownerHint: string,
  summaryText: string,
): PsmsExceptionOwner {
  const normExp = normalizeExplicitOwner(explicitOwner)
  if (normExp) return normExp
  const hintUp = ownerHint.trim().toUpperCase()
  const idUp = (exceptionId ?? '').trim().toUpperCase()
  const combined = `${hintUp} ${summaryText}`
  if (
    hintUp.includes('WMS') ||
    hintUp.includes('S2') ||
    hintUp.includes('WAREHOUSE') ||
    hintUp.includes('STORAGE') ||
    combined.includes('仓储异常') ||
    combined.includes('归属仓储') ||
    combined.includes('WMS异常') ||
    combined.includes('S2-WMS')
  ) {
    return 'WMS'
  }
  if (idUp.startsWith('WMS-') || idUp.startsWith('WMS_') || idUp.startsWith('CC-') || idUp.startsWith('KC-')) {
    return 'WMS'
  }
  if (topOwner) return topOwner
  if (exceptionId || summaryText) {
    return 'PSMS'
  }
  return null
}

export function classifyPsmsException(
  rawExceptionId: unknown,
  rawException: unknown,
  rawExceptionOwner?: unknown,
): {
  exceptionId: string | null
  summary: string | null
  owner: PsmsExceptionOwner
  exceptions: PsmsNormalizedException[]
} {
  const topOwner = normalizeExplicitOwner(rawExceptionOwner)
  let excId = cleanStr(rawExceptionId)
  const list: PsmsNormalizedException[] = []

  const extractObj = (obj: PsmsExceptionObject): PsmsNormalizedException => {
    // 严格仅采信正式 exceptionId / exception_id，绝不拿仓储 eventId 或 countId 充当异常单号
    const id = cleanStr(obj.exceptionId ?? obj.exception_id)
    const eventId = cleanStr(obj.eventId ?? obj.event_id)
    const locationCode = cleanStr(obj.locationCode ?? obj.location_code ?? obj.location)
    const countId = cleanStr(obj.countId ?? obj.count_id)
    const sum = cleanStr(obj.message ?? obj.summary ?? obj.title ?? obj.reason ?? obj.description)
    const hint = [obj.owner, obj.exceptionOwner, obj.sourceSystem, obj.source_system, obj.system, obj.domain, obj.category, obj.type]
      .map(cleanStr)
      .filter(Boolean)
      .join(' ')
    const owner = detectExceptionOwner(obj.owner ?? obj.exceptionOwner, topOwner, id, hint, sum ?? '')
    return {
      exceptionId: id,
      summary: sum,
      owner,
      status: cleanStr(obj.status),
      locationCode,
      countId,
      eventId,
    }
  }

  if (Array.isArray(rawException)) {
    for (const item of rawException) {
      if (item && typeof item === 'object') {
        const norm = extractObj(item as PsmsExceptionObject)
        if (norm.exceptionId || norm.summary || norm.locationCode || norm.eventId) list.push(norm)
      } else {
        const txt = cleanStr(item)
        if (txt) {
          list.push({
            exceptionId: null,
            summary: txt,
            owner: detectExceptionOwner(null, topOwner, null, '', txt),
            status: null,
            locationCode: null,
            countId: null,
            eventId: null,
          })
        }
      }
    }
    const primary = list[0]
    if (primary) {
      const effId = excId ?? primary.exceptionId
      const effOwner = topOwner ?? primary.owner
      return { exceptionId: effId, summary: primary.summary, owner: effOwner, exceptions: list }
    }
    return {
      exceptionId: excId,
      summary: null,
      owner: detectExceptionOwner(topOwner, topOwner, excId, '', ''),
      exceptions: list,
    }
  }

  if (rawException && typeof rawException === 'object') {
    const norm = extractObj(rawException as PsmsExceptionObject)
    if (!excId) excId = norm.exceptionId
    const effOwner = topOwner ?? norm.owner
    if (excId || norm.summary || norm.locationCode || norm.eventId) {
      list.push({ ...norm, exceptionId: excId, owner: effOwner })
    }
    return { exceptionId: excId, summary: norm.summary, owner: effOwner, exceptions: list }
  }

  const summary = cleanStr(rawException)
  const owner = detectExceptionOwner(topOwner, topOwner, excId, '', summary ?? '')
  if (excId || summary) {
    list.push({ exceptionId: excId, summary, owner, status: null, locationCode: null, countId: null, eventId: null })
  }
  return { exceptionId: excId, summary, owner, exceptions: list }
}

/**
 * 严格按外层 revision 一致性校核，并仅按 taskId 合并 plans 与 executions。
 * - 不使用 planId、数组下标或 plan.version === execution.version 匹配；
 * - 缺失字段诚实为 null，不自行推断设备位置或生成进度百分比。
 */
export function mergePsmsPlansAndExecutions(
  plansRes: PsmsRawListResponse<PsmsPlanRecord> | null | undefined,
  executionsRes: PsmsRawListResponse<PsmsExecutionRecord> | null | undefined,
):
  | { matched: true; revision: number; items: PsmsMergedTaskItem[] }
  | { matched: false; reason: 'REVISION_MISMATCH' | 'INVALID_PAYLOAD'; plansRev?: unknown; executionsRev?: unknown } {
  if (
    !plansRes ||
    !executionsRes ||
    !isValidRevision(plansRes.revision) ||
    !isValidRevision(executionsRes.revision) ||
    !Array.isArray(plansRes.data) ||
    !Array.isArray(executionsRes.data)
  ) {
    return { matched: false, reason: 'INVALID_PAYLOAD' }
  }

  if (plansRes.revision !== executionsRes.revision) {
    return {
      matched: false,
      reason: 'REVISION_MISMATCH',
      plansRev: plansRes.revision,
      executionsRev: executionsRes.revision,
    }
  }

  const plansByTask = new Map<string, PsmsPlanRecord>()
  const planOrder: string[] = []
  for (const row of plansRes.data) {
    if (!row || typeof row !== 'object') continue
    const tid = cleanStr(row.taskId)
    if (!tid) continue
    if (!plansByTask.has(tid)) planOrder.push(tid)
    plansByTask.set(tid, row)
  }

  const execsByTask = new Map<string, PsmsExecutionRecord>()
  const execOrder: string[] = []
  for (const row of executionsRes.data) {
    if (!row || typeof row !== 'object') continue
    const tid = cleanStr(row.taskId)
    if (!tid) continue
    if (!execsByTask.has(tid)) execOrder.push(tid)
    execsByTask.set(tid, row)
  }

  const orderedIds: string[] = []
  const seen = new Set<string>()
  for (const tid of [...execOrder, ...planOrder]) {
    if (!seen.has(tid)) {
      seen.add(tid)
      orderedIds.push(tid)
    }
  }

  const items: PsmsMergedTaskItem[] = orderedIds.map((tid) => {
    const p = plansByTask.get(tid)
    const e = execsByTask.get(tid)
    const status = e ? cleanStr(e.status) : null
    const exc = classifyPsmsException(e?.exceptionId, e?.exception, e?.exceptionOwner)
    return {
      taskId: tid,
      hasPlan: Boolean(p),
      hasExecution: Boolean(e),
      planId: p ? cleanStr(p.planId) : null,
      planVersion: p ? cleanStr(p.version) : null,
      lineId: p ? cleanStr(p.lineId) : null,
      route: (p ? cleanStr(p.route) : null) ?? (e ? cleanStr(e.route) : null),
      cargo: (p ? cleanStr(p.cargo) : null) ?? (e ? cleanStr(e.cargo) : null),
      spec: (p ? cleanStr(p.spec) : null) ?? (e ? cleanStr(e.spec) : null),
      plannedQty: p ? cleanNum(p.plannedQty) : null,
      area: p ? cleanStr(p.area) : null,
      startAt: p ? cleanStr(p.startAt) : null,
      endAt: p ? cleanStr(p.endAt) : null,
      executionVersion: e ? cleanNum(e.version) : null,
      stage: e ? cleanStr(e.stage) : null,
      step: e ? cleanNum(e.step) : null,
      node: e ? cleanStr(e.node) : null,
      status,
      isArchived: isArchivedPsmsStatus(status),
      closeReason: e ? cleanStr(e.closeReason) : null,
      progress: e ? cleanNum(e.progress) : null,
      completedQty: e ? cleanNum(e.completedQty) : null,
      receivedQty: e ? cleanNum(e.receivedQty) : null,
      unit: (e ? cleanStr(e.unit) : null) ?? (p ? cleanStr(p.unit) : null),
      device: e ? cleanStr(e.device) : null,
      workPosition: e ? cleanStr(e.workPosition) : null,
      location: e ? cleanStr(e.location) : null,
      track: e ? cleanStr(e.track) : null,
      storage: e ? cleanStr(e.storage) : null,
      waitReason: e ? cleanStr(e.waitReason) : null,
      blocked: typeof e?.blocked === 'boolean' ? e.blocked : null,
      exceptionId: exc.exceptionId,
      exception: exc.summary,
      exceptionOwner: exc.owner,
      exceptions: exc.exceptions,
      updatedAt: e ? cleanStr(e.updatedAt) : null,
    }
  })

  return { matched: true, revision: plansRes.revision, items }
}

export function computePsmsCounts(items: PsmsMergedTaskItem[]): PsmsProgressCounts {
  const active = items.filter((x) => !x.isArchived)
  const archived = items.filter((x) => x.isArchived)
  return {
    total: items.length,
    active: active.length,
    archived: archived.length,
    blocked: active.filter((x) => x.blocked === true).length,
    withException: items.filter((x) => Boolean(x.exceptionId || x.exception)).length,
  }
}

export function formatEmptyableText(val?: string | null, fallback = EMPTY_DATA_LABEL): string {
  const s = cleanStr(val)
  return s ?? fallback
}

export function formatEmptyableQuantity(val?: number | null, unit?: string | null, fallback = EMPTY_DATA_LABEL): string {
  if (typeof val !== 'number' || !Number.isFinite(val)) return fallback
  const u = cleanStr(unit)
  return u ? `${val} ${u}` : String(val)
}

export function formatEmptyablePercent(val?: number | null, fallback = EMPTY_DATA_LABEL): string {
  if (typeof val !== 'number' || !Number.isFinite(val)) return fallback
  return `${val}%`
}

/**
 * 将接口统一输出的 UTC ISO-8601 时间（如 2026-12-22T03:01:42.456Z）按北京时间（UTC+8）格式化展示；
 * 若原始串无时区后缀，按工艺侧约定视作北京时间解释；缺失返回“暂无数据”。
 */
export function formatPsmsTimestamp(raw?: string | null, fallback = EMPTY_DATA_LABEL): string {
  const s = cleanStr(raw)
  if (!s) return fallback
  const hasTz = /(?:Z|[+-]\d{2}:?\d{2})$/i.test(s)
  const normalized = hasTz ? s : `${s.replace(' ', 'T')}+08:00`
  const dt = new Date(normalized)
  if (Number.isNaN(dt.getTime())) return s
  // 固定转换到 UTC+8 北京时间，不依赖运行主机本地时区
  const bj = new Date(dt.getTime() + 8 * 3600 * 1000)
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${bj.getUTCFullYear()}-${pad(bj.getUTCMonth() + 1)}-${pad(bj.getUTCDate())} ${pad(bj.getUTCHours())}:${pad(bj.getUTCMinutes())}:${pad(bj.getUTCSeconds())} (+08)`
}

function normalizePageBaseUrl(pageBaseUrl: string): URL | null {
  const raw = (pageBaseUrl || '').trim()
  if (!raw) return null
  try {
    const fallbackOrigin =
      typeof window !== 'undefined' && window.location?.origin ? window.location.origin : 'https://psms.bpoc.internal'
    const u = new URL(raw, fallbackOrigin)
    if (u.protocol !== 'http:' && u.protocol !== 'https:') return null
    let p = u.pathname.replace(/\/+$/, '')
    // 防止误配已带目标后缀或历史旧路径导致重复拼接
    p = p.replace(/\/process\/(records|exceptions)$/i, '')
    p = p.replace(/\/monitor\/exceptions$/i, '')
    u.pathname = p
    u.search = ''
    u.hash = ''
    return u
  } catch {
    return null
  }
}

function stripForbiddenCredentialParams(u: URL): URL {
  for (const key of FORBIDDEN_URL_CREDENTIAL_KEYS) {
    u.searchParams.delete(key)
  }
  return u
}

/**
 * EXT_PSMS_LNK (GYE073) 任务跳转：
 * {工艺页面基址}/process/records?taskId=<realTaskId>&from=dts
 * - 使用接口返回的真实 ID，参数编码，绝不携带令牌；
 * - 无真实 taskId 时返回 null，避免静默打开其他工单。
 */
export function buildPsmsRecordJumpUrl(pageBaseUrl: string, taskId?: string | null): string | null {
  const tid = cleanStr(taskId)
  if (!tid) return null
  const base = normalizePageBaseUrl(pageBaseUrl)
  if (!base) return null
  base.pathname = `${base.pathname}/process/records`.replace(/\/{2,}/g, '/')
  base.searchParams.set('taskId', tid)
  base.searchParams.set('from', 'dts')
  return stripForbiddenCredentialParams(base).href
}

/**
 * EXT_BIZ_LNK (GYE073) 工艺异常跳转：
 * {工艺页面基址}/process/exceptions?exceptionId=<realExceptionId>&from=dts
 * - 仓储异常 (owner === 'WMS') 严禁拼工艺链接，返回 null；
 * - 无真实 exceptionId 时返回 null，避免静默打开其他工单。
 */
export function buildPsmsExceptionJumpUrl(
  pageBaseUrl: string,
  exceptionId?: string | null,
  owner?: PsmsExceptionOwner,
): string | null {
  if (owner === 'WMS') return null
  const eid = cleanStr(exceptionId)
  if (!eid) return null
  const base = normalizePageBaseUrl(pageBaseUrl)
  if (!base) return null
  base.pathname = `${base.pathname}/process/exceptions`.replace(/\/{2,}/g, '/')
  base.searchParams.set('exceptionId', eid)
  base.searchParams.set('from', 'dts')
  return stripForbiddenCredentialParams(base).href
}

/**
 * 仓储异常按归属转 S2 仓储系统（严禁拼工艺链接；对齐 2026-12-22 确认单）：
 * - 必须具备仓储正式异常单号 (exceptionId) 才生成跳转链接；
 * - 若仅有 eventId / locationCode / countId 而无正式 exceptionId（即 exceptionId 为 null），
 *   返回 null，不生成链接、不拿事件号跳转，前端仅展示归属、位置与原因。
 */
export function buildWmsExceptionJumpUrl(
  wmsBaseUrl: string,
  opts: {
    exceptionId?: string | null
    storage?: string | null
    location?: string | null
    taskId?: string | null
  },
): string | null {
  const eid = cleanStr(opts.exceptionId)
  if (!eid) return null
  const base = normalizePageBaseUrl(wmsBaseUrl)
  if (!base) return null
  const loc = cleanStr(opts.storage) ?? cleanStr(opts.location)
  const tid = cleanStr(opts.taskId)
  base.searchParams.set('exceptionId', eid)
  if (loc) base.searchParams.set('locationCode', loc)
  if (tid) base.searchParams.set('taskId', tid)
  base.searchParams.set('from', 'dts')
  const cleaned = stripForbiddenCredentialParams(base)
  const nextPath = '/inventory' + cleaned.search
  const ssoParams = new URLSearchParams()
  ssoParams.set('page', 'WMS:inventory')
  ssoParams.set('next', nextPath)
  return `${base.origin}/sso/start?${ssoParams.toString()}`
}

export interface PsmsPollerOptions {
  apiBaseUrl: string
  regionId?: string
  projectId?: string
  taskId?: string | null
  psmsPageBaseUrl?: string
  refreshIntervalMs?: number
  timeoutMs?: number
  maxRevisionRetries?: number
  /** 'aggregated' 走 /dts/process/progress（默认）；'paired' 并发拉取 /dts/process/plans + /executions 并在端侧复核 revision */
  transportMode?: 'aggregated' | 'paired'
  fetchImpl?: typeof fetch
  onChange?: (state: PsmsProgressState) => void
}

export function createInitialPsmsProgressState(
  regionId = 'SHEN_TIE',
  refreshIntervalMs = 3000,
  psmsPageBaseUrl = 'https://psms.bpoc.internal',
): PsmsProgressState {
  return {
    loading: false,
    hasLoadedOnce: false,
    ok: false,
    enabled: true,
    regionId,
    regionIsolated: false,
    revision: null,
    stale: false,
    lastSuccessAt: null,
    refreshIntervalMs,
    psmsPageBaseUrl,
    errorCode: '',
    errorMessage: '',
    items: [],
    activeItems: [],
    archivedItems: [],
    counts: { total: 0, active: 0, archived: 0, blocked: 0, withException: 0 },
    observedExceptions: [],
  }
}

export class PsmsProcessPoller {
  private readonly apiBaseUrl: string
  private readonly projectId: string
  private readonly timeoutMs: number
  private readonly maxRevisionRetries: number
  private readonly transportMode: 'aggregated' | 'paired'
  private readonly fetchImpl: typeof fetch
  private readonly onChange?: (state: PsmsProgressState) => void
  private readonly pinnedInterval: boolean

  private regionId: string
  private taskId: string | null
  private refreshIntervalMs: number
  private timer: ReturnType<typeof setTimeout> | null = null
  private activeAbort: AbortController | null = null
  private disposed = false
  private running = false
  private requestSeq = 0
  private latestAppliedSeq = 0
  private state: PsmsProgressState

  constructor(opts: PsmsPollerOptions) {
    this.apiBaseUrl = (opts.apiBaseUrl || '/api/v1').replace(/\/+$/, '')
    this.regionId = (opts.regionId || 'SHEN_TIE').trim().toUpperCase()
    this.projectId = (opts.projectId || 'PROJECT_B').trim()
    this.taskId = cleanStr(opts.taskId)
    this.pinnedInterval = typeof opts.refreshIntervalMs === 'number' && opts.refreshIntervalMs >= 1000
    this.refreshIntervalMs = Math.max(1000, opts.refreshIntervalMs ?? 3000)
    this.timeoutMs = Math.max(300, opts.timeoutMs ?? 5000)
    this.maxRevisionRetries = Math.max(0, Math.min(5, opts.maxRevisionRetries ?? 2))
    this.transportMode = opts.transportMode ?? 'aggregated'
    this.fetchImpl = opts.fetchImpl ?? ((input, init) => fetch(input, init))
    this.onChange = opts.onChange
    this.state = createInitialPsmsProgressState(
      this.regionId,
      this.refreshIntervalMs,
      opts.psmsPageBaseUrl || 'https://psms.bpoc.internal',
    )
  }

  getState(): PsmsProgressState {
    return {
      ...this.state,
      items: [...this.state.items],
      activeItems: [...this.state.activeItems],
      archivedItems: [...this.state.archivedItems],
      counts: { ...this.state.counts },
      observedExceptions: [...(this.state.observedExceptions ?? [])],
    }
  }

  setRegionId(nextRegion: string) {
    const norm = (nextRegion || 'SHEN_TIE').trim().toUpperCase()
    if (norm === this.regionId) return
    this.regionId = norm
    // 切换区域时原子清空前一区域快照，严禁跨区串数
    this.state = createInitialPsmsProgressState(
      norm,
      this.refreshIntervalMs,
      this.state.psmsPageBaseUrl,
    )
    this.emit()
    if (this.running && !this.disposed) {
      void this.pollOnce()
    }
  }

  setTaskFilter(taskId: string | null) {
    const norm = cleanStr(taskId)
    if (norm === this.taskId) return
    this.taskId = norm
    if (this.running && !this.disposed) {
      void this.pollOnce()
    }
  }

  start() {
    if (this.disposed) {
      this.disposed = false
    }
    if (this.running) return
    this.running = true
    void this.pollLoop()
  }

  stop() {
    this.running = false
    this.disposed = true
    if (this.timer) {
      clearTimeout(this.timer)
      this.timer = null
    }
    if (this.activeAbort) {
      this.activeAbort.abort()
      this.activeAbort = null
    }
  }

  private async pollLoop() {
    if (!this.running || this.disposed) return
    await this.pollOnce()
    if (!this.running || this.disposed) return
    if (this.timer) clearTimeout(this.timer)
    this.timer = setTimeout(() => {
      this.timer = null
      void this.pollLoop()
    }, this.refreshIntervalMs)
  }

  private buildQuery(): string {
    const params = new URLSearchParams()
    params.set('regionId', this.regionId)
    if (this.projectId) params.set('projectId', this.projectId)
    if (this.taskId) params.set('taskId', this.taskId)
    return params.toString()
  }

  private async fetchJson(path: string, signal: AbortSignal): Promise<{ status: number; body: unknown }> {
    const traceId = `dts-psms-${Date.now()}-${this.requestSeq}`
    // 浏览器严禁携带任何 GY_DTS_READ_TOKEN，仅通过同源 DTS 自有权限访问
    const res = await this.fetchImpl(`${this.apiBaseUrl}${path}`, {
      method: 'GET',
      credentials: 'same-origin',
      headers: {
        Accept: 'application/json',
        'X-Trace-Id': traceId,
      },
      signal,
    })
    let body: unknown = null
    try {
      body = await res.json()
    } catch {
      body = null
    }
    return { status: res.status, body }
  }

  private async pollPaired(signal: AbortSignal): Promise<PsmsProgressSnapshotResponse> {
    const qs = this.buildQuery()
    const maxAttempts = 1 + this.maxRevisionRetries
    let lastErrorCode = 'UPSTREAM_UNAVAILABLE'
    let lastErrorMessage = 'S1 工艺只读接口读取失败'
    let lastStatus = 0

    for (let attempt = 1; attempt <= maxAttempts; attempt += 1) {
      const [pRes, eRes] = await Promise.all([
        this.fetchJson(`/dts/process/plans?${qs}`, signal),
        this.fetchJson(`/dts/process/executions?${qs}`, signal),
      ])

      const pBody = (pRes.body && typeof pRes.body === 'object' ? pRes.body : {}) as Record<string, unknown>
      const eBody = (eRes.body && typeof eRes.body === 'object' ? eRes.body : {}) as Record<string, unknown>

      if (pRes.status !== 200 || eRes.status !== 200 || pBody.ok === false || eBody.ok === false) {
        const failBody = pRes.status !== 200 || pBody.ok === false ? pBody : eBody
        lastStatus = pRes.status !== 200 ? pRes.status : eRes.status
        lastErrorCode = cleanStr(failBody.errorCode ?? failBody.code) ?? `HTTP_${lastStatus}`
        lastErrorMessage = cleanStr(failBody.errorMessage ?? failBody.message) ?? `接口返回异常 HTTP ${lastStatus}`
        if (lastErrorCode === 'UPSTREAM_FORBIDDEN' || lastStatus === 403 || lastStatus === 401) break
        continue
      }

      const merged = mergePsmsPlansAndExecutions(
        { revision: pBody.revision as number, data: (pBody.data as PsmsPlanRecord[]) ?? [] },
        { revision: eBody.revision as number, data: (eBody.data as PsmsExecutionRecord[]) ?? [] },
      )
      if (merged.matched) {
        const counts = computePsmsCounts(merged.items)
        return {
          ok: true,
          enabled: true,
          regionId: this.regionId,
          regionIsolated: Boolean(pBody.regionIsolated || eBody.regionIsolated),
          revision: merged.revision,
          stale: false,
          lastSuccessAt: cleanStr(eBody.lastSuccessAt ?? pBody.lastSuccessAt) ?? new Date().toISOString(),
          refreshIntervalMs: cleanNum(eBody.refreshIntervalMs ?? pBody.refreshIntervalMs) ?? this.refreshIntervalMs,
          psmsPageBaseUrl: cleanStr(eBody.psmsPageBaseUrl ?? pBody.psmsPageBaseUrl) ?? this.state.psmsPageBaseUrl,
          upstreamStatus: 200,
          attempts: attempt,
          items: merged.items,
          activeItems: merged.items.filter((x) => !x.isArchived),
          archivedItems: merged.items.filter((x) => x.isArchived),
          counts,
        }
      }

      lastErrorCode = merged.reason
      lastErrorMessage =
        merged.reason === 'REVISION_MISMATCH'
          ? `计划与执行快照 revision 不一致（plans=${String(merged.plansRev)}, executions=${String(merged.executionsRev)}），已保留上次完整快照`
          : '计划或执行响应结构不符合契约'
    }

    return {
      ok: false,
      enabled: true,
      regionId: this.regionId,
      regionIsolated: false,
      revision: this.state.revision,
      stale: true,
      lastSuccessAt: this.state.lastSuccessAt,
      upstreamStatus: lastStatus,
      errorCode: lastErrorCode,
      errorMessage: lastErrorMessage,
      items: this.state.items,
      activeItems: this.state.activeItems,
      archivedItems: this.state.archivedItems,
      counts: this.state.counts,
    }
  }

  async pollOnce(): Promise<PsmsProgressState> {
    if (this.disposed) return this.getState()
    const seq = ++this.requestSeq
    const controller = new AbortController()
    this.activeAbort = controller
    const timeoutHandle = setTimeout(() => controller.abort(), this.timeoutMs)

    if (!this.state.hasLoadedOnce) {
      this.state.loading = true
      this.emit()
    }

    try {
      let payload: PsmsProgressSnapshotResponse
      if (this.transportMode === 'paired') {
        payload = await this.pollPaired(controller.signal)
      } else {
        const qs = this.buildQuery()
        const res = await this.fetchJson(`/dts/process/progress?${qs}`, controller.signal)
        if (res.status === 401 || res.status === 403) {
          const b = (res.body && typeof res.body === 'object' ? res.body : {}) as Record<string, unknown>
          payload = {
            ok: false,
            enabled: true,
            revision: this.state.revision,
            stale: true,
            lastSuccessAt: this.state.lastSuccessAt,
            errorCode: cleanStr(b.code ?? b.errorCode) ?? (res.status === 403 ? 'DTS_FORBIDDEN' : 'DTS_UNAUTHORIZED'),
            errorMessage: cleanStr(b.message ?? b.errorMessage) ?? `访问受限（HTTP ${res.status}）`,
            items: this.state.items,
          }
        } else if (res.status !== 200 || !res.body || typeof res.body !== 'object') {
          payload = {
            ok: false,
            enabled: true,
            revision: this.state.revision,
            stale: true,
            lastSuccessAt: this.state.lastSuccessAt,
            errorCode: `HTTP_${res.status}`,
            errorMessage: `DTS 只读网关返回异常状态 HTTP ${res.status}`,
            items: this.state.items,
          }
        } else {
          payload = res.body as PsmsProgressSnapshotResponse
        }
      }

      // 忽略乱序旧请求覆盖或组件已卸载后的延迟响应
      if (this.disposed || seq < this.latestAppliedSeq) {
        return this.getState()
      }
      this.latestAppliedSeq = seq

      if (!this.pinnedInterval && typeof payload.refreshIntervalMs === 'number' && payload.refreshIntervalMs >= 1000 && payload.refreshIntervalMs <= 60000) {
        this.refreshIntervalMs = payload.refreshIntervalMs
      }
      const nextBaseUrl = cleanStr(payload.psmsPageBaseUrl) ?? this.state.psmsPageBaseUrl

      if (payload.enabled === false) {
        this.state = {
          ...this.state,
          loading: false,
          hasLoadedOnce: true,
          ok: false,
          enabled: false,
          stale: false,
          refreshIntervalMs: this.refreshIntervalMs,
          psmsPageBaseUrl: nextBaseUrl,
          errorCode: cleanStr(payload.errorCode) ?? 'PSMS_DISABLED',
          errorMessage: cleanStr(payload.errorMessage) ?? 'S1 工艺只读接入已关闭',
        }
        this.emit()
        return this.getState()
      }

      if (payload.ok && !payload.stale && Array.isArray(payload.items)) {
        const items = payload.items
        const activeItems = payload.activeItems ?? items.filter((x) => !x.isArchived)
        const archivedItems = payload.archivedItems ?? items.filter((x) => x.isArchived)
        const counts = payload.counts ?? computePsmsCounts(items)
        this.state = {
          loading: false,
          hasLoadedOnce: true,
          ok: true,
          enabled: true,
          regionId: cleanStr(payload.regionId) ?? this.regionId,
          regionIsolated: Boolean(payload.regionIsolated),
          revision: isValidRevision(payload.revision) ? payload.revision : this.state.revision,
          stale: false,
          lastSuccessAt: cleanStr(payload.lastSuccessAt) ?? new Date().toISOString(),
          refreshIntervalMs: this.refreshIntervalMs,
          psmsPageBaseUrl: nextBaseUrl,
          errorCode: '',
          errorMessage: '',
          items,
          activeItems,
          archivedItems,
          counts,
          observedExceptions: mergeObservedPsmsExceptions(this.state.observedExceptions, payload.observedExceptions, items),
        }
      } else {
        // 不可达 / 超时 / 403 / revision 不一致：严格保留上次完整快照与最后成功时间，绝不切回模拟值
        const preservedItems =
          this.state.items.length > 0
            ? this.state.items
            : Array.isArray(payload.items) && payload.items.length > 0
              ? payload.items
              : []
        const preservedActive = preservedItems.filter((x) => !x.isArchived)
        const preservedArchived = preservedItems.filter((x) => x.isArchived)
        this.state = {
          ...this.state,
          loading: false,
          hasLoadedOnce: true,
          ok: false,
          enabled: true,
          revision: this.state.revision ?? (isValidRevision(payload.revision) ? payload.revision : null),
          stale: true,
          lastSuccessAt: this.state.lastSuccessAt ?? cleanStr(payload.lastSuccessAt),
          refreshIntervalMs: this.refreshIntervalMs,
          psmsPageBaseUrl: nextBaseUrl,
          errorCode: cleanStr(payload.errorCode) ?? 'UPSTREAM_UNAVAILABLE',
          errorMessage: cleanStr(payload.errorMessage) ?? 'S1 工艺只读接口暂不可达，已保留上次完整快照',
          items: preservedItems,
          activeItems: preservedActive,
          archivedItems: preservedArchived,
          counts: computePsmsCounts(preservedItems),
          observedExceptions: payload.observedExceptions && payload.observedExceptions.length
            ? payload.observedExceptions
            : (this.state.observedExceptions ?? []),
        }
      }
      this.emit()
      return this.getState()
    } catch (err) {
      if (this.disposed || seq < this.latestAppliedSeq) {
        return this.getState()
      }
      this.latestAppliedSeq = seq
      const isTimeout = err instanceof Error && err.name === 'AbortError'
      const errMsg = isTimeout
        ? `请求超时（>${(this.timeoutMs / 1000).toFixed(1)}s），已保留上次完整快照`
        : `DTS 只读网关不可达（${err instanceof Error ? err.message : '网络异常'}），已保留上次完整快照`
      this.state = {
        ...this.state,
        loading: false,
        hasLoadedOnce: true,
        ok: false,
        stale: true,
        errorCode: isTimeout ? 'CLIENT_TIMEOUT' : 'NETWORK_ERROR',
        errorMessage: errMsg,
      }
      this.emit()
      return this.getState()
    } finally {
      clearTimeout(timeoutHandle)
      if (this.activeAbort === controller) {
        this.activeAbort = null
      }
    }
  }

  private emit() {
    this.onChange?.(this.getState())
  }
}
