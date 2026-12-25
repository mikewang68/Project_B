import { computed, ref, shallowRef } from 'vue'
import { defineStore } from 'pinia'
import {
  getEffectiveConfig,
  getProjectDirectory,
  type EffectiveConfigResponse,
  type ProjectDirectoryItem,
} from '@/api/meta'

function parseClampedMs(raw: string | undefined, fallback: number, min: number, max: number): number {
  if (!raw) return fallback
  const n = Number(raw)
  if (!Number.isFinite(n) || n <= 0) return fallback
  return Math.min(max, Math.max(min, Math.round(n)))
}

export const usePlatformConfigStore = defineStore('platformConfig', () => {
  const loaded = shallowRef(false)
  const loading = shallowRef(false)
  const configSource = shallowRef('LOCAL_DEFAULT')
  const directorySource = shallowRef('CONTEXT_FALLBACK')
  const values = ref<Record<string, string>>({})
  const projects = ref<ProjectDirectoryItem[]>([])

  let inflight: Promise<void> | null = null

  const siteTitle = computed(() => {
    const v = values.value
    return (v['site.title'] || v['system.siteTitle'] || v['system.title'] || '').trim()
  })

  const refreshIntervalMs = computed(() =>
    parseClampedMs(values.value['monitor.refresh.intervalMs'], 15_000, 5_000, 120_000),
  )

  const heartbeatIntervalMs = computed(() =>
    parseClampedMs(values.value['monitor.heartbeat.intervalMs'], 5_000, 1_000, 60_000),
  )

  const slowThresholdMs = computed(() =>
    parseClampedMs(values.value['monitor.request.slowThresholdMs'], 3_000, 200, 60_000),
  )

  function parseBoundedM(raw: string | undefined, fallback: number): number {
    if (!raw) return fallback
    const n = Number(raw)
    if (!Number.isFinite(n) || n < 0.5 || n > 100) return fallback
    return n
  }

  /** 读取带 scs. 前缀的主键，缺失或空白时平滑回退旧无前缀键。 */
  function pickValue(primaryKey: string, legacyKey?: string): string | undefined {
    const primary = values.value[primaryKey]
    if (primary !== undefined && primary.trim() !== '') return primary
    return legacyKey ? values.value[legacyKey] : undefined
  }

  /** 防碰撞三级距离阈值（米），优先读 scs.collision.* 并兼容旧 collision.*，缺失或倒挂时回退 10/6/3。 */
  const collisionThresholds = computed(() => {
    const warning = parseBoundedM(
      pickValue('scs.collision.distance.warningThresholdM', 'collision.distance.warningThresholdM'),
      10,
    )
    const severe = parseBoundedM(
      pickValue('scs.collision.distance.severeThresholdM', 'collision.distance.severeThresholdM'),
      6,
    )
    const urgent = parseBoundedM(
      pickValue('scs.collision.distance.urgentThresholdM', 'collision.distance.urgentThresholdM'),
      3,
    )
    if (!(urgent < severe && severe <= warning)) return { warning: 10, severe: 6, urgent: 3 }
    return { warning, severe, urgent }
  })

  function normalizePushLevel(raw: string | undefined): 'INFO' | 'WARNING' | 'SERIOUS' | 'CRITICAL' {
    const upper = (raw || '').trim().toUpperCase()
    if (upper === 'INFO' || upper === 'NORMAL' || upper === 'LOW') return 'INFO'
    if (upper === 'WARNING' || upper === 'MEDIUM') return 'WARNING'
    if (upper === 'SERIOUS' || upper === 'SEVERE' || upper === 'HIGH') return 'SERIOUS'
    if (upper === 'CRITICAL' || upper === 'URGENT') return 'CRITICAL'
    return 'WARNING'
  }

  /** 告警推送最低级别（默认 WARNING）。 */
  const alarmPushMinLevel = computed(() => normalizePushLevel(values.value['scs.alarm.pushMinLevel']))

  /** DTS 三维大屏强制弹窗最低级别（默认 WARNING）。 */
  const dtsPushMinLevel = computed(() => normalizePushLevel(values.value['scs.dts.pushMinLevel']))

  function fmtThreshold(v: number): string {
    return Number.isInteger(v) ? `${v}m` : `${v.toFixed(1)}m`
  }

  function resolveProjectName(projectId: string | null | undefined): string {
    if (!projectId) return ''
    const found = projects.value.find((p) => p.projectId === projectId)
    return found?.projectName || projectId
  }

  function resolveRegionName(
    projectId: string | null | undefined,
    regionId: string | null | undefined,
  ): string {
    if (!regionId) return ''
    const proj = projects.value.find((p) => p.projectId === projectId)
    const found = proj?.regions.find((r) => r.regionId === regionId)
    return found?.regionName || regionId
  }

  function applyEffectiveConfig(snapshot: EffectiveConfigResponse): void {
    configSource.value = snapshot.source || 'LOCAL_DEFAULT'
    values.value = { ...(snapshot.values ?? {}) }
  }

  async function ensureLoaded(force = false): Promise<void> {
    if (!force && loaded.value) return
    if (inflight) return inflight

    loading.value = true
    inflight = Promise.allSettled([getEffectiveConfig(), getProjectDirectory()])
      .then(([cfgResult, dirResult]) => {
        if (cfgResult.status === 'fulfilled') {
          applyEffectiveConfig(cfgResult.value)
        }
        if (dirResult.status === 'fulfilled') {
          directorySource.value = dirResult.value.source || 'CONTEXT_FALLBACK'
          projects.value = dirResult.value.projects ?? []
        }
        loaded.value = true
      })
      .finally(() => {
        loading.value = false
        inflight = null
      })

    return inflight
  }

  function reset(): void {
    loaded.value = false
    loading.value = false
    configSource.value = 'LOCAL_DEFAULT'
    directorySource.value = 'CONTEXT_FALLBACK'
    values.value = {}
    projects.value = []
    inflight = null
  }

  return {
    loaded,
    loading,
    configSource,
    directorySource,
    values,
    projects,
    siteTitle,
    refreshIntervalMs,
    heartbeatIntervalMs,
    slowThresholdMs,
    collisionThresholds,
    alarmPushMinLevel,
    dtsPushMinLevel,
    fmtThreshold,
    resolveProjectName,
    resolveRegionName,
    applyEffectiveConfig,
    ensureLoaded,
    reset,
  }
})
