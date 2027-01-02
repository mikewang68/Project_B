/**
 * DTS 运行时动态参数客户端（只读 GET /api/v1/dts/runtime-config，纯 TS 零框架依赖，可直接在 Node 单测）。
 *
 * 消费 SYS 经 DTS 只读观察者透视聚合的参数：
 * - dts.render.qualityPreset (HIGH / BALANCED / PERFORMANCE)
 * - dts.layer.defaultVisibilityJson (storage/health/safety/routeGuides/plannedZones/cadOverlay)
 * - wms.silo.highLevelAlertPct / wms.silo.lowLevelAlertPct / wms.silo.totalCount / wms.steel.spanCount
 * - ehms.health.warningScore / ehms.health.criticalScore
 * - scs.gantry.minWarningSpacingM / scs.gantry.minHardSpacingM
 * - public.* 公共目录摘要
 */

export type DtsRenderQualityPreset = 'HIGH' | 'BALANCED' | 'PERFORMANCE'

export interface DtsLayerVisibilityConfig {
  storage: boolean
  health: boolean
  safety: boolean
  routeGuides: boolean
  plannedZones: boolean
  cadOverlay: boolean
}

export interface DtsRuntimeConfigSnapshot {
  ok: boolean
  source: 'SYS_CONFIG' | 'FALLBACK_DEFAULT' | string
  configVersion: number | null
  dts: {
    pollIntervalMs: number
    renderQualityPreset: DtsRenderQualityPreset
    defaultLayerVisibility: DtsLayerVisibilityConfig
  }
  wms: {
    steelSpanCount: number
    steelSlotsPerSpan: number
    steelMaxStackLayers: number
    siloTotalCount: number
    siloHighLevelAlertPct: number
    siloLowLevelAlertPct: number
  }
  ehms: {
    healthWarningScore: number
    healthCriticalScore: number
  }
  scs: {
    gantryMinWarningSpacingM: number
    gantryMinHardSpacingM: number
  }
  publicCatalogs: {
    cargoTypesCount: number
    workstationsCount: number
    equipmentTypesCount: number
    waitReasonsCount: number
  }
}

export const DEFAULT_DTS_RUNTIME_CONFIG: DtsRuntimeConfigSnapshot = {
  ok: true,
  source: 'FALLBACK_DEFAULT',
  configVersion: null,
  dts: {
    pollIntervalMs: 5000,
    renderQualityPreset: 'BALANCED',
    defaultLayerVisibility: {
      storage: false,
      health: true,
      safety: false,
      routeGuides: false,
      plannedZones: true,
      cadOverlay: false,
    },
  },
  wms: {
    steelSpanCount: 13,
    steelSlotsPerSpan: 10,
    steelMaxStackLayers: 6,
    siloTotalCount: 40,
    siloHighLevelAlertPct: 85,
    siloLowLevelAlertPct: 15,
  },
  ehms: {
    healthWarningScore: 75,
    healthCriticalScore: 50,
  },
  scs: {
    gantryMinWarningSpacingM: 15.0,
    gantryMinHardSpacingM: 6.0,
  },
  publicCatalogs: {
    cargoTypesCount: 4,
    workstationsCount: 6,
    equipmentTypesCount: 7,
    waitReasonsCount: 5,
  },
}

export function normalizeQualityPreset(raw: unknown): DtsRenderQualityPreset {
  const s = String(raw || '').trim().toUpperCase()
  if (s === 'HIGH' || s === 'PERFORMANCE') return s
  return 'BALANCED'
}

export function resolveQualityRenderParams(preset: DtsRenderQualityPreset): {
  resolutionScale: number
  fxaaEnabled: boolean
} {
  if (preset === 'HIGH') {
    return { resolutionScale: 1.25, fxaaEnabled: true }
  }
  if (preset === 'PERFORMANCE') {
    return { resolutionScale: 0.75, fxaaEnabled: false }
  }
  // BALANCED：严格保持 144/36 FPS 性能基线
  return { resolutionScale: 1.0, fxaaEnabled: true }
}

function safeNum(v: unknown, fallback: number, min: number, max: number): number {
  const n = Number(v)
  return Number.isFinite(n) && n >= min && n <= max ? n : fallback
}

export function normalizeDtsRuntimeConfig(raw: unknown): DtsRuntimeConfigSnapshot {
  const def = DEFAULT_DTS_RUNTIME_CONFIG
  if (!raw || typeof raw !== 'object') return structuredClone(def)
  const r = raw as Record<string, unknown>
  const dts = (r.dts && typeof r.dts === 'object' ? r.dts : {}) as Record<string, unknown>
  const vis = (dts.defaultLayerVisibility && typeof dts.defaultLayerVisibility === 'object'
    ? dts.defaultLayerVisibility
    : {}) as Record<string, unknown>
  const wms = (r.wms && typeof r.wms === 'object' ? r.wms : {}) as Record<string, unknown>
  const ehms = (r.ehms && typeof r.ehms === 'object' ? r.ehms : {}) as Record<string, unknown>
  const scs = (r.scs && typeof r.scs === 'object' ? r.scs : {}) as Record<string, unknown>
  const pub = (r.publicCatalogs && typeof r.publicCatalogs === 'object' ? r.publicCatalogs : {}) as Record<string, unknown>

  const highPct = safeNum(wms.siloHighLevelAlertPct, def.wms.siloHighLevelAlertPct, 2, 99)
  const lowPct = Math.min(highPct - 1, safeNum(wms.siloLowLevelAlertPct, def.wms.siloLowLevelAlertPct, 1, 98))
  const warnScore = safeNum(ehms.healthWarningScore, def.ehms.healthWarningScore, 2, 100)
  const critScore = Math.min(warnScore - 1, safeNum(ehms.healthCriticalScore, def.ehms.healthCriticalScore, 1, 99))
  const warnSpace = safeNum(scs.gantryMinWarningSpacingM, def.scs.gantryMinWarningSpacingM, 2, 100)
  const hardSpace = Math.min(warnSpace - 0.5, safeNum(scs.gantryMinHardSpacingM, def.scs.gantryMinHardSpacingM, 1, 99))

  return {
    ok: r.ok !== false,
    source: typeof r.source === 'string' ? r.source : def.source,
    configVersion: typeof r.configVersion === 'number' && Number.isFinite(r.configVersion) ? r.configVersion : null,
    dts: {
      pollIntervalMs: safeNum(dts.pollIntervalMs, def.dts.pollIntervalMs, 1000, 60000),
      renderQualityPreset: normalizeQualityPreset(dts.renderQualityPreset),
      defaultLayerVisibility: {
        storage: typeof vis.storage === 'boolean' ? vis.storage : def.dts.defaultLayerVisibility.storage,
        health: typeof vis.health === 'boolean' ? vis.health : def.dts.defaultLayerVisibility.health,
        safety: typeof vis.safety === 'boolean' ? vis.safety : def.dts.defaultLayerVisibility.safety,
        routeGuides: typeof vis.routeGuides === 'boolean' ? vis.routeGuides : def.dts.defaultLayerVisibility.routeGuides,
        plannedZones: typeof vis.plannedZones === 'boolean' ? vis.plannedZones : def.dts.defaultLayerVisibility.plannedZones,
        cadOverlay: typeof vis.cadOverlay === 'boolean' ? vis.cadOverlay : def.dts.defaultLayerVisibility.cadOverlay,
      },
    },
    wms: {
      steelSpanCount: Math.round(safeNum(wms.steelSpanCount, def.wms.steelSpanCount, 1, 30)),
      steelSlotsPerSpan: Math.round(safeNum(wms.steelSlotsPerSpan, def.wms.steelSlotsPerSpan, 1, 30)),
      steelMaxStackLayers: Math.round(safeNum(wms.steelMaxStackLayers, def.wms.steelMaxStackLayers, 1, 12)),
      siloTotalCount: Math.round(safeNum(wms.siloTotalCount, def.wms.siloTotalCount, 1, 120)),
      siloHighLevelAlertPct: highPct,
      siloLowLevelAlertPct: lowPct,
    },
    ehms: {
      healthWarningScore: warnScore,
      healthCriticalScore: critScore,
    },
    scs: {
      gantryMinWarningSpacingM: warnSpace,
      gantryMinHardSpacingM: hardSpace,
    },
    publicCatalogs: {
      cargoTypesCount: Math.max(0, Math.round(Number(pub.cargoTypesCount) || def.publicCatalogs.cargoTypesCount)),
      workstationsCount: Math.max(0, Math.round(Number(pub.workstationsCount) || def.publicCatalogs.workstationsCount)),
      equipmentTypesCount: Math.max(0, Math.round(Number(pub.equipmentTypesCount) || def.publicCatalogs.equipmentTypesCount)),
      waitReasonsCount: Math.max(0, Math.round(Number(pub.waitReasonsCount) || def.publicCatalogs.waitReasonsCount)),
    },
  }
}

export async function fetchDtsRuntimeConfig(opts?: {
  apiBaseUrl?: string
  projectId?: string
  regionId?: string
  refresh?: boolean
  fetchImpl?: typeof fetch
}): Promise<DtsRuntimeConfigSnapshot> {
  const fetchFn = opts?.fetchImpl ?? (typeof fetch !== 'undefined' ? fetch : undefined)
  if (!fetchFn) return structuredClone(DEFAULT_DTS_RUNTIME_CONFIG)
  const base = (opts?.apiBaseUrl ?? '').replace(/\/+$/, '')
  const qs = new URLSearchParams()
  if (opts?.projectId) qs.set('projectId', opts.projectId)
  if (opts?.regionId) qs.set('regionId', opts.regionId)
  if (opts?.refresh) qs.set('refresh', '1')
  const suffix = qs.toString() ? `?${qs.toString()}` : ''
  const path = base.endsWith('/api/v1') ? '/dts/runtime-config' : '/api/v1/dts/runtime-config'
  const url = `${base}${path}${suffix}`
  try {
    const resp = await fetchFn(url, {
      method: 'GET',
      credentials: 'include',
      headers: { Accept: 'application/json' },
    })
    if (!resp.ok) return structuredClone(DEFAULT_DTS_RUNTIME_CONFIG)
    const body = await resp.json().catch(() => null)
    return normalizeDtsRuntimeConfig(body)
  } catch {
    return structuredClone(DEFAULT_DTS_RUNTIME_CONFIG)
  }
}
