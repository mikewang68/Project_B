<script setup lang="ts">
import { computed, getCurrentInstance, markRaw, onMounted, onUnmounted, ref, shallowRef } from 'vue'
import { useRoute, useRouter, type RouteLocationRaw } from 'vue-router'
import { alertApi } from '@/api/alerts'
import { useAuthStore } from '@/stores/auth'
import { missingAlertLocation, resolveAlertLocation, type AlertLocationInput } from '@/adapters/alertLocation'
import { createLatestGuard } from '@/composables/useLatestGuard'
import { Bell, CircleCheckFilled, Clock, Connection, User, WarningFilled } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus/es'
import AlertDrawer from './AlertDrawer.vue'
import DeviceHealth from './DeviceHealth.vue'
import LoadingAreaPanel from './LoadingAreaPanel.vue'
import RealtimeAlertFeed from './RealtimeAlertFeed.vue'
import RiskDistributionChart from './RiskDistributionChart.vue'
import RiskTrendChart from './RiskTrendChart.vue'
import { useMapPositions } from '@/composables/useMapPositions'
import SafetyMap from './SafetyMap.vue'
import SafetyStatCard from './SafetyStatCard.vue'
import { overviewApi } from '@/api/overview'
import { collisionApi } from '@/api/collision'
import { personnelApi } from '@/api/personnel'
import { screenApi } from '@/api/screen'
import { mapFences } from '@/adapters/overview'
import { ApiError } from '@/api/http'
import { useLiveStore } from '@/stores/live'
import type {
  EquipmentPoint,
  MapCollisionPair,
  OverviewAlert,
  OverviewDistributionDto,
  OverviewSummaryDto,
  OverviewTrendDto,
  PersonnelPoint,
} from '@/types/overview'
import type { FenceRecord } from '@/types/fence'

// ---------- 后端聚合数据（告警为真实口径；人员/设备坐标为 Demo 底图） ----------
const summary = ref<OverviewSummaryDto>({
  onDuty: 0, deviceOnline: 0, deviceTotal: 0, activeAlerts: 0, processingAlerts: 0,
  urgentAlerts: 0, severeAlerts: 0, pendingAi: 0, riskyDevices: 0,
  onDutyDemo: true, deviceDemo: true, riskyDevicesDemo: true,
})
const mapPeople = ref<PersonnelPoint[]>([])
const people = useMapPositions(() => mapPeople.value)
const deviceHealthItems = ref<{ label: string; online: number; total: number }[]>([])
const deviceHealthDemo = ref(true)
const equipment = ref<EquipmentPoint[]>([])
const collisionPairs = ref<MapCollisionPair[]>([])
const fences = ref<FenceRecord[]>([])
const liveOverlay = ref(false)
const simulatorEnabled = shallowRef(false)
const alerts = ref<OverviewAlert[]>([])
const trend = ref<OverviewTrendDto>({ demo: true, points: [] })
const distribution = ref<OverviewDistributionDto>({ items: [] })

const selectedAlert = ref<OverviewAlert>()
const drawerOpen = ref(false)
const reviewingPersonId = ref('')
const togglingEquipmentId = ref('')

async function loadSummary(): Promise<void> {
  summary.value = await overviewApi.getSummary()
  try {
    const screen = await screenApi.getOverview()
    deviceHealthItems.value = (screen.deviceHealth ?? []).map((h) => ({ label: h.name, online: h.online, total: h.total }))
    deviceHealthDemo.value = screen.deviceHealth?.some((h) => h.demo) ?? true
  } catch {
    // 设备健康卡片保留上次数据；summary 的聚合值不受影响
  }
}
const mapGuard = createLatestGuard()
const mapAvailable = ref(false)
async function loadMap(): Promise<void> {
  const token = mapGuard.next()
  const map = await overviewApi.getMap().catch(error => {
    if (mapGuard.isLatest(token)) mapAvailable.value = false
    throw error
  })
  if (!mapGuard.isLatest(token)) return
  mapAvailable.value = true
  mapPeople.value = map.people
  equipment.value = map.equipment
  collisionPairs.value = map.collisionPairs ?? []
  fences.value = mapFences(map)
  liveOverlay.value = map.liveOverlay
  simulatorEnabled.value = Boolean(map.simulatorEnabled)
  syncRecoverTimer()
}
async function loadFeed(): Promise<void> {
  alerts.value = await overviewApi.getFeed(10)
}
async function loadTrend(): Promise<void> {
  trend.value = await overviewApi.getTrend('7d')
}
async function loadDistribution(): Promise<void> {
  distribution.value = await overviewApi.getDistribution()
}

// 复查-P1：overviewGuard 保证旧一批响应不覆盖新一批；WS 事件经 300ms 合并防请求风暴
const overviewGuard = createLatestGuard()

async function refreshAll(): Promise<void> {
  const token = overviewGuard.next()
  try {
    await Promise.all([loadSummary(), loadMap(), loadFeed(), loadTrend(), loadDistribution()])
    if (!overviewGuard.isLatest(token)) return
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '安全态势数据加载失败')
  }
}

let refreshTimer: ReturnType<typeof setTimeout> | undefined
function scheduleRefresh(): void {
  if (refreshTimer) clearTimeout(refreshTimer)
  refreshTimer = setTimeout(() => { void refreshAll() }, 300)
}

/**
 * 人员位置是 1Hz 级的实时流：只重拉底图，不能每条事件都全量刷新五个接口。
 * 拉取失败不弹提示——下一批上报很快会再触发，弹窗会连成一片；重连时仍走全量同步兜底。
 */
let mapTimer: ReturnType<typeof setTimeout> | undefined
let recoverTimer: ReturnType<typeof setTimeout> | undefined
function syncRecoverTimer(): void {
  if (recoverTimer) {
    clearTimeout(recoverTimer)
    recoverTimer = undefined
  }
  if (mapPeople.value.some((p) => p.zoneStatus === 'BUFFER_RECOVERING')) {
    recoverTimer = setTimeout(() => { recoverTimer = undefined; scheduleMapRefresh() }, 2000)
  }
}
async function reviewPersonZone(personId: string): Promise<void> {
  if (!personId || reviewingPersonId.value) return
  reviewingPersonId.value = personId
  try {
    const res = await personnelApi.reviewZoneRisk(personId)
    const closed = res.closedAlertIds?.length ?? 0
    ElMessage.success(closed > 0 ? `已复核解除，并同步关闭 ${closed} 条关联告警` : '已复核解除，状态恢复正常')
    void refreshAll()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '复核解除失败')
  } finally {
    reviewingPersonId.value = ''
  }
}
async function toggleEquipmentStatus(equipmentId: string, nextStatus: string): Promise<void> {
  if (!equipmentId || togglingEquipmentId.value) return
  togglingEquipmentId.value = equipmentId
  try {
    const updated = await collisionApi.setDeviceStatus(equipmentId, nextStatus)
    ElMessage.success(
      nextStatus === 'auto'
        ? `${updated.name} 已恢复自动采信遥测状态（当前：${updated.status}）`
        : `${updated.name} 模拟状态已标记为「${updated.status}」（仅演示）`,
    )
    void refreshAll()
  } catch (error) {
    ElMessage.error(error instanceof ApiError ? error.message : '模拟状态标记更新失败')
  } finally {
    togglingEquipmentId.value = ''
  }
}
async function refreshMapOnly(): Promise<void> {
  const token = overviewGuard.next()
  try {
    await loadMap()
    if (!overviewGuard.isLatest(token)) return
  } catch {
    // 实时刷新静默失败，保留上一帧位置
  }
}
function scheduleMapRefresh(): void {
  if (mapTimer) return
  mapTimer = setTimeout(() => { mapTimer = undefined; void refreshMapOnly() }, 300)
}

const auth = useAuthStore()
const alertGuard = createLatestGuard()
const locationInput = shallowRef<AlertLocationInput>()
const locateRequest = ref(0)
const location = computed(() => locationInput.value && resolveAlertLocation(locationInput.value, mapAvailable.value
  ? { people: people.value, equipment: equipment.value, fences: fences.value }
  : { people: [], equipment: [], fences: [] }, locateRequest.value))
const locationMessage = computed(() => {
  if (!locationInput.value || location.value) return ''
  return mapAvailable.value ? missingAlertLocation : '地图数据暂不可用，无法定位该告警。'
})

async function openAlert(alert: OverviewAlert): Promise<void> {
  const token = alertGuard.next()
  locationInput.value = undefined
  // 首页投影只有 objectName。拥有告警查看权限时，独立读取完整证据，不阻塞原详情抽屉。
  const evidence = auth.canPage('/alarms')
    ? alertApi.getAlertDetail(alert.id).catch(() => undefined) : undefined
  try {
    const detail = await overviewApi.getAlertDetail(alert.id)
    if (!alertGuard.isLatest(token)) return
    selectedAlert.value = detail?.id === alert.id ? detail : alert
  } catch (error) {
    if (!alertGuard.isLatest(token)) return
    selectedAlert.value = alert
    if (error instanceof ApiError) ElMessage.error(error.message)
  }
  drawerOpen.value = true
  const full = await evidence
  if (!alertGuard.isLatest(token)) return
  locateRequest.value++
  const target = selectedAlert.value.objectName || alert.objectName
  locationInput.value = full?.id === alert.id ? { ...full, target: full.target || target } : { id: alert.id, target }
}

function showOnMap() {
  drawerOpen.value = false
  locateRequest.value++
}

const hasRouter = Boolean(getCurrentInstance()?.appContext.config.globalProperties.$router)
const router = hasRouter ? useRouter() : null
const dutyGuideCollapsed = shallowRef(false)

const highRiskCount = computed(() => summary.value.urgentAlerts + summary.value.severeAlerts)
const hasDutyTodos = computed(() =>
  summary.value.activeAlerts > 0 || summary.value.pendingAi > 0 || highRiskCount.value > 0,
)
const canGoAlarms = computed(() => auth.canPage('/alarms'))
const canGoAi = computed(() => auth.canPage('/ai'))

const dutySummarySegments = computed(() => {
  const s = summary.value
  const parts: string[] = []
  if (s.activeAlerts > 0) {
    parts.push(
      highRiskCount.value > 0
        ? `活动告警 ${s.activeAlerts} 条（含高风险 ${highRiskCount.value} 起）`
        : `活动告警 ${s.activeAlerts} 条`,
    )
  } else if (highRiskCount.value > 0) {
    parts.push(`高风险事件 ${highRiskCount.value} 起`)
  }
  if (s.pendingAi > 0) parts.push(`AI 待复核 ${s.pendingAi} 条`)
  return parts
})

function navigateTo(target?: RouteLocationRaw): void {
  if (!target || !router) return
  void router.push(target)
}

const stats = computed(() => {
  const s = summary.value
  const deviceRate = s.deviceTotal ? ((s.deviceOnline / s.deviceTotal) * 100).toFixed(1) : '0'
  const highRisk = highRiskCount.value
  const processingRatio = s.activeAlerts > 0 ? Math.min(100, Math.round((s.processingAlerts / s.activeAlerts) * 100)) : 16
  const highRiskRatio = s.activeAlerts > 0 ? Math.min(100, Math.round((highRisk / s.activeAlerts) * 100)) : (highRisk > 0 ? 45 : 10)
  const peopleTarget: RouteLocationRaw | undefined = auth.canPage('/people') ? { path: '/people' } : undefined
  const deviceTarget: RouteLocationRaw | undefined = auth.canPage('/devices')
    ? { path: '/devices' }
    : auth.canPage('/operations')
      ? { path: '/operations' }
      : undefined
  const activeAlarmsTarget: RouteLocationRaw | undefined = auth.canPage('/alarms')
    ? { path: '/alarms', query: { status: '未关闭' } }
    : undefined
  const processingTarget: RouteLocationRaw | undefined = auth.canPage('/alarms')
    ? { path: '/alarms', query: { status: '已确认未关闭' } }
    : undefined
  const highRiskTarget: RouteLocationRaw | undefined = auth.canPage('/alarms')
    ? s.urgentAlerts > 0 && s.severeAlerts === 0
      ? { path: '/alarms', query: { risk: '紧急', status: '未关闭' } }
      : s.severeAlerts > 0 && s.urgentAlerts === 0
        ? { path: '/alarms', query: { risk: '严重', status: '未关闭' } }
        : { path: '/alarms', query: { preset: 'high-risk', status: '未关闭' } }
    : undefined

  return [
    { label: '在岗人员', value: s.onDuty, suffix: '人', note: s.onDutyDemo ? '演示基线数据' : '实时在岗', icon: markRaw(User), tone: 'blue' as const, variant: 'default' as const, progress: s.onDuty > 0 ? Math.min(100, Math.max(32, s.onDuty * 12)) : 12, to: peopleTarget },
    { label: '在线设备', value: `${s.deviceOnline} / ${s.deviceTotal}`, suffix: '台', note: `在线率 ${deviceRate}%`, icon: markRaw(Connection), tone: 'green' as const, variant: 'progress' as const, progress: Number(deviceRate), to: deviceTarget },
    { label: '活动告警', value: s.activeAlerts, suffix: '条', note: `AI 待复核 ${s.pendingAi} 条`, icon: markRaw(Bell), tone: 'blue' as const, variant: 'signal' as const, to: activeAlarmsTarget },
    { label: '处置中', value: s.processingAlerts, suffix: '条', note: '含待复核', icon: markRaw(Clock), tone: 'amber' as const, variant: 'default' as const, progress: processingRatio, to: processingTarget },
    {
      label: '高风险事件', value: highRisk, suffix: '起',
      note: highRisk > 0 ? '需要立即关注' : '当前状态平稳',
      icon: markRaw(WarningFilled), tone: 'red' as const, variant: 'risk' as const, progress: highRiskRatio, to: highRiskTarget,
    },
  ]
})

// ---------- WebSocket：告警/AI 变化后按需刷新；重连后全量同步 ----------
const liveStore = useLiveStore()
const route = hasRouter ? useRoute() : null
const focusEquipmentId = computed(() => typeof route?.query?.device === 'string' ? route.query.device.trim() : '')
let disposeLive: (() => void) | undefined
let disposeReconnect: (() => void) | undefined

/** 告警中心「地图定位」入口：/overview?alert=<id> 自动打开事件详情并定位到地图对象。 */
async function openAlertFromRoute(): Promise<void> {
  const id = typeof route?.query?.alert === 'string' ? route.query.alert.trim() : ''
  if (!id) return
  try {
    const detail = await overviewApi.getAlertDetail(id)
    if (detail?.id) await openAlert(detail)
  } catch {
    // 深链加载失败不阻塞首页其余数据展示
  }
}

onMounted(() => {
  void refreshAll()
  void openAlertFromRoute()
  disposeLive = liveStore.onAlertEvent((event) => {
    if (event.type.startsWith('alert.') || event.type.startsWith('ai.')) {
      scheduleRefresh()
    } else if (event.type.startsWith('person.') || event.type.startsWith('fence.') || event.type.startsWith('collision.')) {
      // UWB 上报的人员位置：只刷底图点位
      scheduleMapRefresh()
    }
  })
  disposeReconnect = liveStore.onReconnected(() => void refreshAll())
  onUnmounted(() => {
    if (refreshTimer) clearTimeout(refreshTimer)
    if (mapTimer) clearTimeout(mapTimer)
    if (recoverTimer) clearTimeout(recoverTimer)
  })
})

onUnmounted(() => {
  disposeLive?.()
  disposeReconnect?.()
})
</script>

<template>
  <section class="page-content safety-overview">
    <div class="safety-stat-grid">
      <SafetyStatCard
        v-for="stat in stats"
        :key="stat.label"
        :label="stat.label"
        :value="stat.value"
        :suffix="stat.suffix"
        :note="stat.note"
        :icon="stat.icon"
        :tone="stat.tone"
        :variant="stat.variant"
        :progress="stat.progress ?? 0"
        :clickable="Boolean(stat.to)"
        @select="navigateTo(stat.to)"
      />
    </div>

    <div
      v-if="!dutyGuideCollapsed"
      class="duty-guide-bar"
      :data-tone="hasDutyTodos ? (highRiskCount > 0 ? 'urgent' : 'attention') : 'calm'"
      data-testid="duty-guide-bar"
      role="region"
      aria-label="值班待办引导"
    >
      <div class="duty-guide-bar__main">
        <span class="duty-guide-bar__icon" aria-hidden="true">
          <el-icon><WarningFilled v-if="hasDutyTodos" /><CircleCheckFilled v-else /></el-icon>
        </span>
        <div class="duty-guide-bar__copy">
          <strong>{{ hasDutyTodos ? '值班待办提醒' : '当前现场运行平稳' }}</strong>
          <span v-if="hasDutyTodos">
            需优先关注：{{ dutySummarySegments.join(' · ') }}
          </span>
          <span v-else>当前无未关闭告警与待复核 AI 事件，请按常规巡检节奏值守。</span>
        </div>
      </div>
      <div class="duty-guide-bar__actions">
        <button
          v-if="hasDutyTodos && canGoAlarms && (summary.activeAlerts > 0 || highRiskCount > 0)"
          type="button"
          class="duty-guide-btn duty-guide-btn--primary"
          data-testid="duty-go-alarms"
          @click="navigateTo({ path: '/alarms', query: { status: '未关闭' } })"
        >
          去处理告警
        </button>
        <button
          v-if="hasDutyTodos && canGoAi && summary.pendingAi > 0"
          type="button"
          class="duty-guide-btn"
          data-testid="duty-go-ai"
          @click="navigateTo({ path: '/ai' })"
        >
          去 AI 复核
        </button>
        <button
          type="button"
          class="duty-guide-collapse"
          data-testid="duty-guide-collapse"
          aria-label="收起值班待办引导条"
          @click="dutyGuideCollapsed = true"
        >
          收起
        </button>
      </div>
    </div>
    <div v-else class="duty-guide-collapsed" data-testid="duty-guide-collapsed">
      <button
        type="button"
        class="duty-guide-expand"
        data-testid="duty-guide-expand"
        @click="dutyGuideCollapsed = false"
      >
        <i :data-tone="hasDutyTodos ? 'attention' : 'calm'"></i>
        <span>{{ hasDutyTodos ? `展开值班待办（告警 ${summary.activeAlerts} · AI 待复核 ${summary.pendingAi}）` : '展开值班状态提示' }}</span>
      </button>
    </div>

    <div class="safety-core-grid">
      <SafetyMap :people="people" :equipment="equipment" :collision-pairs="collisionPairs" :fences="fences"
        :data-available="mapAvailable" :live-overlay="liveOverlay" :simulator-enabled="simulatorEnabled"
        :location="location ?? null" :location-message="locationMessage"
        :focus-equipment-id="focusEquipmentId" :reviewing-person-id="reviewingPersonId" :toggling-equipment-id="togglingEquipmentId"
        @review-person="reviewPersonZone" @toggle-equipment-status="toggleEquipmentStatus" />
      <RealtimeAlertFeed :alerts="alerts" :pending="summary.processingAlerts" @select="openAlert" />
    </div>

    <div class="safety-data-grid">
      <RiskTrendChart :points="trend.points" :demo="trend.demo" />
      <RiskDistributionChart :items="distribution.items" />
      <DeviceHealth :items="deviceHealthItems" :demo="deviceHealthDemo" />
      <LoadingAreaPanel />
    </div>

    <AlertDrawer v-model="drawerOpen" :alert="selectedAlert" :location-label="location?.label ?? ''"
      :location-message="locationMessage" @locate="showOnMap" />
  </section>
</template>
