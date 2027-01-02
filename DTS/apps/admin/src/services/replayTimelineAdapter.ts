/**
 * DTS 三维纯动画回放时间轴适配器与网络守卫（纯 TS 无框架依赖，可直接在 Node 24 单测）。
 *
 * 严格遵循契约二 4.2：
 * - 回放驱动步骤只消费 BIZ_STEP / EXCEPTION（CLICK / AUTH 归入 auditEvents，绝不驱动三维机构，防止自埋点套娃）；
 * - 空步骤绝不伪造样本步骤；
 * - 回放网络守卫拦截一切非 GET/HEAD/OPTIONS 或设备控制路径。
 */
import { buildSsoStartUrl } from './ssoJumpUrl.ts'

export type ReplayProcessKind = 'steel' | 'bulk'
export type ReplaySourceKind = 'SYS_TASK_LOG' | 'SAMPLE_REPLAY' | 'PSMS_TIMELINE' | string

export interface ReplayStepRaw {
  id: string
  index?: number
  clientEventId?: string | null
  taskId: string
  rootTaskId?: string | null
  traceId?: string | null
  eventTime: string
  eventTimeMs?: number
  relativeMs?: number
  subsystemCode: string
  actionType: string
  actionCode: string
  stepSeq?: number | null
  objectType?: string | null
  objectId?: string | null
  deviceCode?: string | null
  locationCode?: string | null
  targetLocationCode?: string | null
  cargoInfo?: string | null
  statusCode: string
  outcomeSummary?: string | null
  durationMs?: number | null
  username?: string | null
  sourceKind?: string | null
  stageHint?: string | null
  params?: Record<string, unknown> | null
}

export interface ReplayExceptionPoint {
  eventId: string
  stepIndex: number
  triggeredAt?: string
  relativeMs?: number
  deviceCode?: string | null
  locationCode?: string | null
  fenceCode?: string | null
  cadX?: number | null
  cadY?: number | null
  severity?: string
  message?: string
  actionCode?: string
}

export interface ReplayTimelineResponse {
  ok: boolean
  taskId: string
  sourceKind: ReplaySourceKind
  dataSourceLabel?: string
  processKind?: ReplayProcessKind
  projectId?: string | null
  projectFilterUsed?: string
  regionId?: string | null
  t0Ms?: number
  totalSpanMs?: number
  stepCount?: number
  hasException?: boolean
  steps: ReplayStepRaw[]
  exceptionPoints?: ReplayExceptionPoint[]
  scsReviewPack?: Record<string, unknown> | null
  auditEvents?: ReplayStepRaw[]
  replayControlCount?: number
  totalRawEventCount?: number
  reconstructedNote?: string
}

export interface ReplayTaskIndexItem {
  taskId: string
  stepCount: number
  startedAt?: string | null
  lastEventAt?: string | null
  hasException: boolean
  processKind?: ReplayProcessKind | null
  sampleSubsystem: string
  sourceKind: ReplaySourceKind
  dataSourceLabel?: string
  title?: string
}

export interface ReplayTaskListResponse {
  ok: boolean
  sysReachable: boolean
  sysConfigured: boolean
  sysError?: string | null
  count: number
  tasks: ReplayTaskIndexItem[]
  unauthorized?: boolean
}

export interface ReplayMappedStep extends ReplayStepRaw {
  stepIndex: number
  stageIndex: number
  stageTitle: string
  stageFractionStart: number
  stageFractionEnd: number
  virtualStartMs: number
  virtualEndMs: number
  virtualDurationMs: number
  isException: boolean
}

export interface ReplayActorsContext {
  gantryId: 'CR-01' | 'CR-02' | 'CR-03'
  bulkGantryId: 'CR-BULK-01' | 'CR-BULK-02' | 'CR-BULK-03'
  bridgeId: string
  bayIndex: number
  tipperId: string
  siloId: string
  elevatorId: string
  loaderId: string
  detectedFromLog: boolean
  detectedDeviceCodes: string[]
}

export interface ReplayPlan {
  taskId: string
  processKind: ReplayProcessKind
  stageCount: number
  sourceKind: ReplaySourceKind
  isSample: boolean
  dataSourceLabel: string
  reconstructedNote: string
  projectFilterUsed: string
  t0Ms: number
  rawSpanMs: number
  virtualTotalMs: number
  steps: ReplayMappedStep[]
  exceptionPoints: ReplayExceptionPoint[]
  replayActors: ReplayActorsContext
  scsReviewPack?: Record<string, unknown> | null
  auditEvents: ReplayStepRaw[]
  replayControlCount: number
}

export interface ReplayFrame {
  cursorMs: number
  progressPct: number
  stepIndex: number
  step: ReplayMappedStep | null
  stageIndex: number
  stageFraction: number
  approxRawTimeMs: number
}

const STEEL_STAGE_LABELS = [
  '1. 专列进站/门吊对位',
  '2. 门吊高位越梁落月台',
  '3. 室内桥吊接驳入库',
  '4. 平板车过磅西门入库',
  '5. 桥吊装车出库复磅',
] as const

const BULK_STAGE_LABELS = [
  '1. 散料专列进站/门吊落箱',
  '2. 翻箱机入棚抱夹开箱门',
  '3. 75°前倾卸料输送入筒仓',
  '4. 回落关门东退吊回平车',
  '5. 罐车过磅绕行倒车入仓',
  '6. 仓底定量装车复磅出场',
] as const

const CONTROL_PATH_RE = /\/(plc|control|command|ptz|write|actuator|estop|dispatch-write)(?:\/|$|\?)/i

export function assertReplayRequestAllowed(method: string, url: string): void {
  const m = (method || 'GET').trim().toUpperCase()
  if (m !== 'GET' && m !== 'HEAD' && m !== 'OPTIONS') {
    throw new Error(`回放纯动画模式仅只允许 GET/HEAD/OPTIONS 请求，已拦截 ${m} ${url}`)
  }
  if (CONTROL_PATH_RE.test(url || '')) {
    throw new Error(`回放纯动画模式禁止硬件控制路径请求：${url}`)
  }
}

export function buildReplaySelfSsoUrl(
  taskId?: string,
  projectId?: string,
  dtsOrigin = 'https://dts.bpoc.internal',
): string {
  const q = new URLSearchParams()
  q.set('replay', '1')
  if (taskId && taskId.trim()) q.set('taskId', taskId.trim())
  if (projectId && projectId.trim()) q.set('projectId', projectId.trim())
  return buildSsoStartUrl(dtsOrigin, 'DTS:home', `/dts/?${q.toString()}`, dtsOrigin)
}

export function mapStepToStageIndex(
  step: Pick<ReplayStepRaw, 'stageHint' | 'actionCode' | 'subsystemCode' | 'outcomeSummary'>,
  stepIdx: number,
  totalSteps: number,
  processKind: ReplayProcessKind,
): number {
  const maxStage = processKind === 'bulk' ? 5 : 4
  const hint = (step.stageHint || '').trim().toLowerCase()
  const blob = `${step.actionCode || ''} ${step.outcomeSummary || ''}`.toLowerCase()

  if (processKind === 'bulk') {
    if (hint === 'task_create' || hint === 'dispatch' || hint === 'arrival' || hint === 'gantry') return 0
    if (hint === 'tipper') {
      if (blob.includes('75') || blob.includes('tip_75') || blob.includes('斜槽') || blob.includes('入仓')) return 2
      return 1
    }
    if (hint === 'return') return 3
    if (hint === 'truck') return 4
    if (hint === 'loading' || hint === 'weigh_exit') return 5

    if (/(train|arrival|container_lift|dispatch|task_create|silo_reserve)/.test(blob)) return 0
    if (/(tipper_rail|clamp|bellows|seal|manual_confirm)/.test(blob)) return 1
    if (/(tip_75|前倾|斜槽|elevator|斗提)/.test(blob)) return 2
    if (/(return|回落|空箱)/.test(blob)) return 3
    if (/(dock|tanker|进场|倒车)/.test(blob)) return 4
    if (/(bulk_load|weigh_out|task_complete|归档|复磅)/.test(blob)) return 5
  } else {
    if (hint === 'task_create' || hint === 'dispatch' || hint === 'arrival') return 0
    if (hint === 'gantry') return 1
    if (hint === 'bridge') return 2
    if (hint === 'truck') return 3
    if (hint === 'weigh_exit') return 4

    if (/(task_create|dispatch|receive_task|permit_issue|train_arrived)/.test(blob)) return 0
    if (/(gantry|crane_hook|anti_collision|manual_confirm|门吊)/.test(blob)) return 1
    if (/(bridge|apron|月台|桥吊)/.test(blob)) return 2
    if (/(truck|load_bind|平板车|装车)/.test(blob)) return 3
    if (/(stock_in|weigh|permit_close|task_complete|归档|过账|完成)/.test(blob)) return 4
  }

  if (totalSteps <= 1) return 0
  return Math.min(maxStage, Math.floor((stepIdx / Math.max(1, totalSteps - 1)) * maxStage))
}

function parseRawMs(step: ReplayStepRaw, fallbackMs: number): number {
  if (typeof step.eventTimeMs === 'number' && Number.isFinite(step.eventTimeMs) && step.eventTimeMs > 0) {
    return step.eventTimeMs
  }
  const parsed = Date.parse(step.eventTime || '')
  return Number.isFinite(parsed) ? parsed : fallbackMs
}

function pad2(n: number): string {
  return String(n).padStart(2, '0')
}

function defaultReplayActors(): ReplayActorsContext {
  return {
    gantryId: 'CR-02',
    bulkGantryId: 'CR-BULK-02',
    bridgeId: 'BC-07',
    bayIndex: 7,
    tipperId: 'TIPPER-02',
    siloId: 'SILO-09',
    elevatorId: 'ELV-02',
    loaderId: 'LOADER-02',
    detectedFromLog: false,
    detectedDeviceCodes: [],
  }
}

/**
 * 扫描 TaskID 日志步骤中的 deviceCode / locationCode / targetLocationCode / objectId，
 * 自动解析参与作业的真实三维设备上下文；日志未提及的设备严格回退默认兜底（CR-02 / BC-07 / TIPPER-02 / SILO-09）。
 */
export function extractReplayActors(
  steps: ReadonlyArray<Pick<ReplayStepRaw, 'deviceCode' | 'locationCode' | 'targetLocationCode' | 'objectId'>>,
  exceptionPoints?: ReadonlyArray<Pick<ReplayExceptionPoint, 'deviceCode' | 'locationCode'>>,
): ReplayActorsContext {
  let gantryId: 'CR-01' | 'CR-02' | 'CR-03' | null = null
  let bulkGantryId: 'CR-BULK-01' | 'CR-BULK-02' | 'CR-BULK-03' | null = null
  let bayIndex: number | null = null
  let bridgeId: string | null = null
  let tipperId: string | null = null
  let siloId: string | null = null
  let elevatorId: string | null = null
  let loaderId: string | null = null
  const detectedSet = new Set<string>()

  const inspectToken = (raw: string | null | undefined) => {
    const s = String(raw || '').trim().toUpperCase()
    if (!s) return

    const bulkGantryM = s.match(/(?:^|[^A-Z0-9])(CR-BULK-0?([1-3]))(?:$|[^A-Z0-9])/)
    if (bulkGantryM) {
      const norm = `CR-BULK-0${bulkGantryM[2]}` as 'CR-BULK-01' | 'CR-BULK-02' | 'CR-BULK-03'
      detectedSet.add(norm)
      if (!bulkGantryId) bulkGantryId = norm
    }

    const gantryM = s.match(/(?:^|[^A-Z0-9])(CR-0?([1-3]))(?:$|[^A-Z0-9])/)
    if (gantryM) {
      const norm = `CR-0${gantryM[2]}` as 'CR-01' | 'CR-02' | 'CR-03'
      detectedSet.add(norm)
      if (!gantryId) gantryId = norm
    }

    const bcM = s.match(/(?:^|[^A-Z0-9])BC-0?([1-9]|1[0-3])(?:$|[^A-Z0-9])/)
    if (bcM) {
      const num = Number.parseInt(bcM[1], 10)
      if (num >= 1 && num <= 13) {
        const norm = `BC-${pad2(num)}`
        detectedSet.add(norm)
        if (!bridgeId) {
          bridgeId = norm
          bayIndex = num
        }
      }
    }

    const bayM = s.match(/(?:REBAR-BAY|STEEL[-_]?(?:SPAN|BAY)|(?:^|[^A-Z0-9])BAY)[-_]?0?([1-9]|1[0-3])(?:$|[^A-Z0-9])/)
    if (bayM) {
      const num = Number.parseInt(bayM[1], 10)
      if (num >= 1 && num <= 13) {
        const normBay = `REBAR-BAY-${pad2(num)}`
        detectedSet.add(normBay)
        if (bayIndex === null) bayIndex = num
        if (!bridgeId) bridgeId = `BC-${pad2(num)}`
      }
    }

    const tipperM = s.match(/(?:^|[^A-Z0-9])TIPPER-0?([1-8])(?:$|[^A-Z0-9])/)
    if (tipperM) {
      const num = Number.parseInt(tipperM[1], 10)
      const norm = `TIPPER-${pad2(num)}`
      detectedSet.add(norm)
      if (!tipperId) tipperId = norm
    }

    const siloM = s.match(/(?:^|[^A-Z0-9])SILO-0?([1-9]|[1-3]\d|40)(?:$|[^A-Z0-9])/)
    if (siloM) {
      const num = Number.parseInt(siloM[1], 10)
      if (num >= 1 && num <= 40) {
        const norm = `SILO-${pad2(num)}`
        detectedSet.add(norm)
        if (!siloId) siloId = norm
      }
    }

    const elvM = s.match(/(?:^|[^A-Z0-9])ELV-0?([1-4])(?:$|[^A-Z0-9])/)
    if (elvM) {
      const norm = `ELV-0${elvM[1]}`
      detectedSet.add(norm)
      if (!elevatorId) elevatorId = norm
    }

    const loaderM = s.match(/(?:^|[^A-Z0-9])LOADER-0?([1-4])(?:$|[^A-Z0-9])/)
    if (loaderM) {
      const norm = `LOADER-0${loaderM[1]}`
      detectedSet.add(norm)
      if (!loaderId) loaderId = norm
    }
  }

  for (const step of steps || []) {
    inspectToken(step.deviceCode)
    inspectToken(step.locationCode)
    inspectToken(step.targetLocationCode)
    inspectToken(step.objectId)
  }
  for (const ep of exceptionPoints || []) {
    inspectToken(ep.deviceCode)
    inspectToken(ep.locationCode)
  }

  const finalBay = bayIndex ?? 7
  const finalBridge = bridgeId ?? `BC-${pad2(finalBay)}`
  const finalTipper = tipperId ?? 'TIPPER-02'
  const finalSilo = siloId ?? 'SILO-09'
  const tipperNum = Number.parseInt(finalTipper.replace(/\D+/g, ''), 10)
  const complexMod = Number.isFinite(tipperNum) && tipperNum >= 1 ? ((tipperNum - 1) % 4) + 1 : 2
  const siloNum = Number.parseInt(finalSilo.replace(/\D+/g, ''), 10)
  const siloMod =
    !Number.isFinite(siloNum) || siloNum < 1
      ? 2
      : siloNum <= 8
        ? 1
        : siloNum <= 20
          ? 2
          : siloNum <= 30
            ? 3
            : 4

  return {
    gantryId: gantryId ?? 'CR-02',
    bulkGantryId: bulkGantryId ?? 'CR-BULK-02',
    bridgeId: finalBridge,
    bayIndex: finalBay,
    tipperId: finalTipper,
    siloId: finalSilo,
    elevatorId: elevatorId ?? `ELV-0${complexMod}`,
    loaderId: loaderId ?? `LOADER-0${siloMod}`,
    detectedFromLog: detectedSet.size > 0,
    detectedDeviceCodes: [...detectedSet],
  }
}

export function buildReplayPlan(timeline: ReplayTimelineResponse): ReplayPlan {
  const processKind: ReplayProcessKind = timeline.processKind === 'bulk' ? 'bulk' : 'steel'
  const stageLabels = processKind === 'bulk' ? BULK_STAGE_LABELS : STEEL_STAGE_LABELS
  const stageCount = stageLabels.length
  const sourceKind = timeline.sourceKind || 'SYS_TASK_LOG'
  const isSample = sourceKind === 'SAMPLE_REPLAY'

  const rawList = Array.isArray(timeline.steps) ? timeline.steps : []
  const driveRaw: ReplayStepRaw[] = []
  const extraAudits: ReplayStepRaw[] = []
  for (const s of rawList) {
    const at = (s.actionType || 'BIZ_STEP').toUpperCase()
    if (at === 'BIZ_STEP' || at === 'EXCEPTION') {
      driveRaw.push(s)
    } else {
      extraAudits.push(s)
    }
  }

  const auditEvents = [...(Array.isArray(timeline.auditEvents) ? timeline.auditEvents : []), ...extraAudits]
  const baseDefaultNote =
    timeline.reconstructedNote ||
    '基于记录节点的轨迹重建（离散事件间隔已做演示压缩，非毫秒级物理采样），纯三维动画复现，不控任何现场设备'

  if (driveRaw.length === 0) {
    return {
      taskId: timeline.taskId,
      processKind,
      stageCount,
      sourceKind,
      isSample,
      dataSourceLabel:
        timeline.dataSourceLabel ||
        (isSample ? '标准契约样例数据（SAMPLE_REPLAY，非现场真实记录）' : 'SYS 任务日志汇聚库（sys.sys_task_event_log）'),
      reconstructedNote: baseDefaultNote,
      projectFilterUsed: timeline.projectFilterUsed || '',
      t0Ms: timeline.t0Ms || 0,
      rawSpanMs: timeline.totalSpanMs || 0,
      virtualTotalMs: 0,
      steps: [],
      exceptionPoints: [],
      replayActors: defaultReplayActors(),
      auditEvents,
      replayControlCount: timeline.replayControlCount || 0,
    }
  }

  // 计算每步映射到的三维骨架阶段，并保持单调不倒退（避免杂散系统事件引起机构倒飞）
  const stageIndices: number[] = []
  let maxSeenStage = 0
  for (let i = 0; i < driveRaw.length; i++) {
    const rawStage = mapStepToStageIndex(driveRaw[i], i, driveRaw.length, processKind)
    const clamped = Math.max(maxSeenStage, Math.min(stageCount - 1, rawStage))
    maxSeenStage = clamped
    stageIndices.push(clamped)
  }

  // 统计同一阶段连续步骤数，把阶段内 [0.05..0.95] 动画区间平滑切分给共享同一阶段的步骤
  const stageGroups = new Map<number, number[]>()
  for (let i = 0; i < stageIndices.length; i++) {
    const st = stageIndices[i]
    const arr = stageGroups.get(st) ?? []
    arr.push(i)
    stageGroups.set(st, arr)
  }

  // 压缩总时长：保证在 32s ~ 75s 的观赏节奏区间，单步至少 2.5s、至多 6s
  const targetTotal = Math.max(16000, Math.min(72000, driveRaw.length * 4600))
  const weights = driveRaw.map((s) =>
    (s.actionType || '').toUpperCase() === 'EXCEPTION' || (s.statusCode || '').toUpperCase() === 'EXCEPTION' ? 1.35 : 1.0,
  )
  const weightSum = weights.reduce((a, b) => a + b, 0) || 1

  const t0Ms = timeline.t0Ms && timeline.t0Ms > 0 ? timeline.t0Ms : parseRawMs(driveRaw[0], Date.now())
  const lastRawMs = parseRawMs(driveRaw[driveRaw.length - 1], t0Ms)
  const rawSpanMs = Math.max(0, timeline.totalSpanMs ?? lastRawMs - t0Ms)

  let cursor = 0
  const mappedSteps: ReplayMappedStep[] = []
  const exceptions: ReplayExceptionPoint[] = []

  for (let i = 0; i < driveRaw.length; i++) {
    const raw = driveRaw[i]
    const stIdx = stageIndices[i]
    const group = stageGroups.get(stIdx) ?? [i]
    const posInGroup = group.indexOf(i)
    const segCount = Math.max(1, group.length)
    const isException =
      (raw.actionType || '').toUpperCase() === 'EXCEPTION' ||
      ['EXCEPTION', 'ERROR', 'FAULT'].includes((raw.statusCode || '').toUpperCase())

    const fracStart = Number((0.04 + (posInGroup / segCount) * 0.92).toFixed(4))
    // 异常步骤在三维上将机构冻结在当前故障姿态（fracEnd === fracStart），凸显联锁暂停效果
    const fracEnd = isException ? fracStart : Number((0.04 + ((posInGroup + 1) / segCount) * 0.92).toFixed(4))

    const dur = Math.max(2200, Math.round((weights[i] / weightSum) * targetTotal))
    const vStart = cursor
    const vEnd = cursor + dur
    cursor = vEnd

    const evMs = parseRawMs(raw, t0Ms + i * 10000)
    mappedSteps.push({
      ...raw,
      eventTimeMs: evMs,
      relativeMs: raw.relativeMs ?? Math.max(0, evMs - t0Ms),
      stepIndex: i,
      stageIndex: stIdx,
      stageTitle: stageLabels[stIdx] ?? `阶段 ${stIdx + 1}`,
      stageFractionStart: fracStart,
      stageFractionEnd: fracEnd,
      virtualStartMs: vStart,
      virtualEndMs: vEnd,
      virtualDurationMs: dur,
      isException,
    })

    if (isException) {
      const upstreamEp = Array.isArray(timeline.exceptionPoints)
        ? timeline.exceptionPoints.find((ep) => ep.stepIndex === i || ep.eventId === String(raw.id || ''))
        : undefined
      exceptions.push({
        eventId: String(raw.id || `exc-${i + 1}`),
        stepIndex: i,
        triggeredAt: raw.eventTime,
        relativeMs: raw.relativeMs ?? Math.max(0, evMs - t0Ms),
        deviceCode: raw.deviceCode,
        locationCode: raw.locationCode,
        fenceCode: upstreamEp?.fenceCode ?? null,
        cadX: upstreamEp?.cadX ?? null,
        cadY: upstreamEp?.cadY ?? null,
        severity: 'HIGH',
        message: raw.outcomeSummary || raw.actionCode,
        actionCode: raw.actionCode,
      })
    }
  }

  const replayActors = extractReplayActors(driveRaw, exceptions)

  return {
    taskId: timeline.taskId,
    processKind,
    stageCount,
    sourceKind,
    isSample,
    dataSourceLabel:
      timeline.dataSourceLabel ||
      (isSample ? '标准契约样例数据（SAMPLE_REPLAY，非现场真实记录）' : 'SYS 任务日志汇聚库（sys.sys_task_event_log）'),
    reconstructedNote: baseDefaultNote,
    projectFilterUsed: timeline.projectFilterUsed || '',
    t0Ms,
    rawSpanMs,
    virtualTotalMs: cursor,
    steps: mappedSteps,
    exceptionPoints: exceptions,
    replayActors,
    scsReviewPack: timeline.scsReviewPack ?? null,
    auditEvents,
    replayControlCount: timeline.replayControlCount || 0,
  }
}

export function resolveFrameAtVirtualMs(plan: ReplayPlan, rawCursorMs: number): ReplayFrame {
  if (!plan.steps.length || plan.virtualTotalMs <= 0) {
    return {
      cursorMs: 0,
      progressPct: 0,
      stepIndex: 0,
      step: null,
      stageIndex: 0,
      stageFraction: 0,
      approxRawTimeMs: plan.t0Ms,
    }
  }
  const cursorMs = Math.max(0, Math.min(plan.virtualTotalMs, rawCursorMs))
  let chosen = plan.steps[plan.steps.length - 1]
  for (const s of plan.steps) {
    if (cursorMs < s.virtualEndMs || s.stepIndex === plan.steps.length - 1) {
      chosen = s
      break
    }
  }
  const localRatio =
    chosen.virtualDurationMs > 0
      ? Math.max(0, Math.min(1, (cursorMs - chosen.virtualStartMs) / chosen.virtualDurationMs))
      : 1
  const stageFraction = chosen.stageFractionStart + (chosen.stageFractionEnd - chosen.stageFractionStart) * localRatio
  const nextStep = plan.steps[chosen.stepIndex + 1]
  const rawStart = chosen.eventTimeMs ?? plan.t0Ms
  const rawEnd = nextStep?.eventTimeMs ?? rawStart
  const approxRawTimeMs = Math.round(rawStart + (rawEnd - rawStart) * localRatio)

  return {
    cursorMs,
    progressPct: Math.round((cursorMs / plan.virtualTotalMs) * 1000) / 10,
    stepIndex: chosen.stepIndex,
    step: chosen,
    stageIndex: chosen.stageIndex,
    stageFraction: Math.max(0, Math.min(1, stageFraction)),
    approxRawTimeMs,
  }
}
