import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import type { AlertEvent, AlertRisk } from '@/types/alert'
import type { IncidentPhoto, MobileIncident } from '@/types/incident'
import { alertApi, type TreatmentPayload } from '@/api/alerts'
import { mobileApi, type MobileHome } from '@/api/mobile'
import { screenApi, type ScreenOverview } from '@/api/screen'
import { mapAlertPage, mapAlertEvent } from '@/adapters/alert'
import { isDispatched, mapAlertToMobileIncident } from '@/adapters/mobileAlert'

function hms(d = new Date()): string {
  return d.toLocaleTimeString('zh-CN', { hour12: false })
}

const PAGE_SIZE = 200

/** 最近一页 + 仍未关闭的告警；较早的待办不会因为超出一页而从列表和角标里消失。 */
async function loadAlerts(): Promise<AlertEvent[]> {
  const recent = mapAlertPage(await alertApi.getAlerts({ page: 1, pageSize: PAGE_SIZE }))
  if (recent.total <= recent.list.length) return recent.list
  const open = mapAlertPage(await alertApi.getAlerts({ page: 1, pageSize: PAGE_SIZE, status: '未关闭' }))
  const known = new Set(recent.list.map((alert) => alert.id))
  return [...recent.list, ...open.list.filter((alert) => !known.has(alert.id))]
}

/**
 * 大屏 + 移动端共享事件 store。
 * 第四阶段起：Alert 后端是唯一权威事件源，本 store 只做加载/投影与写操作转发；
 * 跨页面联动经 Backend WebSocket 触发 reload，不再使用 BroadcastChannel 同步业务状态。
 */
export const useIncidentStore = defineStore('incident', () => {
  const incidents = ref<MobileIncident[]>([])
  const overview = ref<ScreenOverview | null>(null)
  const home = ref<MobileHome | null>(null)
  const loading = ref(false)
  const error = ref('')
  const loaded = ref(false)
  /** 大屏已读的紧急事件 id（确认已读后不再弹窗；新升级事件自动弹出） */
  const acknowledged = ref<Set<string>>(new Set())
  const syncAt = ref('')

  // ---- 统计 ----
  // 移动端首页卡片、列表页签和底部角标共用这一组，避免同一个词出现不同数字
  const dispatched = computed(() => incidents.value.filter(isDispatched))
  const pending = computed(() => dispatched.value.filter((i) => i.status === '待接单'))
  const handling = computed(() => dispatched.value.filter((i) => ['已接单', '已到场', '处理中'].includes(i.status)))
  const reviewing = computed(() => dispatched.value.filter((i) => i.status === '待复核'))
  const urgentOpen = computed(() => dispatched.value.filter((i) => i.risk === '紧急' && i.status !== '已关闭'))
  const pendingCount = computed(() => pending.value.length)
  /** 累计已关闭数（后端字段名为 closedToday，但口径是全部已关闭） */
  const closedCount = computed(() => home.value?.closedToday ?? incidents.value.filter((i) => i.status === '已关闭').length)

  /** 当前需要大屏弹窗的紧急未关闭事件（未确认已读、按时间最新） */
  const criticalIncident = computed(() => {
    const candidates = incidents.value
      .filter((i) => i.risk === '紧急' && i.status !== '已关闭' && !acknowledged.value.has(i.id))
      .sort((a, b) => (b.occurredAt ?? b.time).localeCompare(a.occurredAt ?? a.time))
    return candidates[0] ?? null
  })
  /** 存在未读紧急事件时，地图进入高风险演示态 */
  const breachActive = computed(() => criticalIncident.value !== null)

  function byId(id: string): MobileIncident | undefined {
    return incidents.value.find((i) => i.id === id)
  }

  function upsert(incident: MobileIncident): void {
    const idx = incidents.value.findIndex((i) => i.id === incident.id)
    if (idx >= 0) incidents.value.splice(idx, 1, incident)
    else incidents.value.unshift(incident)
  }

  // ---- 加载（REST 权威读取） ----
  async function loadAll(): Promise<void> {
    loading.value = true
    error.value = ''
    try {
      const [alerts, overviewResult, homeResult] = await Promise.all([
        loadAlerts(),
        screenApi.getOverview(),
        mobileApi.getHome(),
      ])
      incidents.value = alerts.map(mapAlertToMobileIncident)
      overview.value = overviewResult
      home.value = homeResult
      loaded.value = true
      syncAt.value = hms()
    } catch (cause) {
      error.value = cause instanceof Error ? cause.message : '事件加载失败'
    } finally {
      loading.value = false
    }
  }

  /** 拉取单条权威详情并更新本地投影（打开详情 / 写操作后调用） */
  async function loadDetail(id: string): Promise<MobileIncident | undefined> {
    const dto = await alertApi.getAlertDetail(id)
    const incident = mapAlertToMobileIncident(mapAlertEvent(dto))
    upsert(incident)
    return incident
  }

  let refreshTimer: number | undefined
  /** WS 事件触发的去抖刷新（避免一次状态变更触发多次请求） */
  function scheduleRefresh(): void {
    if (refreshTimer) window.clearTimeout(refreshTimer)
    refreshTimer = window.setTimeout(() => { void loadAll() }, 280)
  }

  let overviewTimer: number | undefined
  /** 非告警领域事件（设备健康/围栏/区域/运维）只轻量刷新大屏总览，不重拉告警列表。 */
  function scheduleOverviewRefresh(): void {
    if (overviewTimer) window.clearTimeout(overviewTimer)
    overviewTimer = window.setTimeout(() => {
      overviewTimer = undefined
      void screenApi.getOverview()
        .then((result) => { overview.value = result })
        .catch(() => {
          // 大屏保留上一帧总览，避免单次失败把指标清空
        })
    }, 800)
  }

  // ---- 大屏紧急事件 ----
  function acknowledgeCritical(): void {
    if (criticalIncident.value) acknowledged.value.add(criticalIncident.value.id)
    // 触发响应式更新
    acknowledged.value = new Set(acknowledged.value)
  }

  /** 重新定位当前紧急事件（清除其已读标记并重新拉取，不构造虚假事件） */
  async function spotlightCritical(): Promise<boolean> {
    await loadAll()
    const current = incidents.value.find((i) => i.risk === '紧急' && i.status !== '已关闭')
    if (!current) return false
    acknowledged.value = new Set([...acknowledged.value].filter((id) => id !== current.id))
    return true
  }

  // ---- 移动端处置（全部转发后端，成功后以 REST 详情为准） ----
  async function accept(id: string): Promise<void> {
    await mobileApi.accept(id)
    await loadDetail(id)
  }

  async function arrive(id: string): Promise<void> {
    await mobileApi.arrive(id)
    await loadDetail(id)
  }

  async function startHandle(id: string): Promise<void> {
    await alertApi.startAlert(id)
    await loadDetail(id)
  }

  async function submitTreatment(id: string, payload: {
    measures: string[]
    siteNote: string
    riskCleared: boolean
    note: string
    photos: IncidentPhoto[]
  }): Promise<void> {
    const body: TreatmentPayload = {
      measures: payload.measures,
      result: payload.riskCleared ? '风险已解除' : '仍需观察',
      photoIds: payload.photos.map(photo => photo.id),
      note: [payload.siteNote, payload.note].filter(Boolean).join('；') || undefined,
      riskResolved: payload.riskCleared,
    }
    await alertApi.submitTreatment(id, body)
    await loadDetail(id)
  }

  async function reviewClose(id: string): Promise<void> {
    // 复核人不写死：后端以会话主体作为审计兜底
    await alertApi.reviewAlert(id)
    await loadDetail(id)
  }

  async function escalate(id: string, payload: { reason: string; level: AlertRisk; targets: string }): Promise<void> {
    await alertApi.escalateAlert(id, { level: payload.level, reason: `${payload.reason}（通知：${payload.targets}）` })
    // 升级后的紧急事件需要在大屏自动弹窗
    acknowledged.value = new Set([...acknowledged.value].filter((ackId) => ackId !== id))
    await loadDetail(id)
  }

  /** 请求紧急联动（移动端不直接控制设备，调用后端演示链路 success/fail） */
  async function requestLinkage(id: string, mode: 'success' | 'fail' = 'success'): Promise<void> {
    await alertApi.triggerLinkage(id, mode)
    await loadDetail(id)
  }

  return {
    incidents, overview, home, loading, error, loaded, syncAt,
    dispatched, pending, handling, reviewing, urgentOpen, pendingCount, closedCount,
    criticalIncident, breachActive,
    byId, loadAll, loadDetail, scheduleRefresh, scheduleOverviewRefresh,
    acknowledgeCritical, spotlightCritical,
    accept, arrive, startHandle, submitTreatment, reviewClose, escalate, requestLinkage,
  }
})
