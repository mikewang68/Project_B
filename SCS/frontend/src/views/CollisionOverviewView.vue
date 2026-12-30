<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { createLatestGuard } from '@/composables/useLatestGuard'
import { ElMessage, ElMessageBox } from 'element-plus/es'
import { Connection, Cpu, DataLine, RefreshRight, VideoPause, WarningFilled } from '@element-plus/icons-vue'
import EquipmentRelationMap from '@/components/collision/EquipmentRelationMap.vue'
import RiskStatusPanel from '@/components/collision/RiskStatusPanel.vue'
import DistanceTrendChart from '@/components/collision/DistanceTrendChart.vue'
import SafetyLinkagePanel from '@/components/collision/SafetyLinkagePanel.vue'
import EquipmentDetailDrawer from '@/components/collision/EquipmentDetailDrawer.vue'
import ManualTakeoverDialog from '@/components/collision/ManualTakeoverDialog.vue'
import RiskReleaseDialog from '@/components/collision/RiskReleaseDialog.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import type { CollisionEquipment, CollisionPair, CollisionRisk, CollisionSimulateResult, DistancePoint, LinkageStep } from '@/types/collision'
import type { FenceRecord } from '@/types/fence'
import type { PersonnelPoint } from '@/types/overview'
import { mapFences } from '@/adapters/overview'
import { collisionApi } from '@/api/collision'
import { overviewApi } from '@/api/overview'
import { sharedLiveSocket } from '@/api/live'
import { useAuthStore } from '@/stores/auth'
import { usePlatformConfigStore } from '@/stores/platformConfig'
import { useRoute, useRouter } from 'vue-router'

const auth = useAuthStore()
const isSimulatorEnabled = computed(() => auth.simulatorEnabled)
const platformConfig = usePlatformConfigStore()
const collisionThresholds = computed(() => platformConfig.collisionThresholds)
const router = useRouter()
const route = useRoute()
const devices = ref<CollisionEquipment[]>([])
const contextFences = ref<FenceRecord[]>([])
const contextPeople = ref<PersonnelPoint[]>([])
let pendingDeviceId = typeof route?.query?.device === 'string' ? route.query.device.trim() : ''
const selectedType = ref<'转运车辆' | '翻箱机' | '龙门吊'>('转运车辆')
const selectedCurrentId = ref('')
const pair = ref<CollisionPair>()
const pairLoading = ref(false), simulationRunning = ref(false)
const radarDown = computed(() => pair.value?.radarDown === true)
const distance = computed(() => radarDown.value ? undefined : pair.value?.distance)
const risk = computed<CollisionRisk>(() => distance.value === undefined ? '待确认' : pair.value?.risk ?? '待确认')
const deviceStopped = ref(false), controlFailure = ref(false), takeoverDone = ref(false)
const plcStatus = ref('待命'), selectedEquipmentId = ref<string>(), drawerOpen = ref(false)
const takeoverOpen = ref(false), releaseOpen = ref(false)
const trendPoints = ref<DistancePoint[]>([])
const linkageSteps = ref<LinkageStep[]>([])
let approachTimer: ReturnType<typeof setTimeout> | undefined
let disposeLive: (() => void) | undefined
let selectionVersion = 0

const decorate = (equipment: CollisionEquipment | undefined): CollisionEquipment | undefined => {
  if (!equipment) return undefined
  const stoppedHere = deviceStopped.value && equipment.id === selectedCurrentId.value
  return {
    ...equipment,
    status: stoppedHere ? '已停止' : equipment.status,
    speed: stoppedHere ? 0 : equipment.speed,
    radarStatus: radarDown.value && equipment.id === selectedCurrentId.value ? '数据中断' : equipment.radarStatus,
    controlStatus: controlFailure.value && equipment.id === selectedCurrentId.value ? '状态未确认' : stoppedHere ? '停机已确认' : equipment.controlStatus,
  }
}
const currentEquipment = computed(() => decorate(devices.value.find((item) => item.id === selectedCurrentId.value)))
// 配对查询由当前设备定位其配置的配对，关联设备跟随设备台账。
const selectedRelatedId = computed(() => currentEquipment.value?.relatedEquipmentId ?? '')
const relatedEquipment = computed(() => decorate(devices.value.find((item) => item.id === selectedRelatedId.value)))
const hasPair = computed(() => !!(currentEquipment.value && relatedEquipment.value))
const selectedEquipment = computed(() => {
  const item = selectedEquipmentId.value ? decorate(devices.value.find((candidate) => candidate.id === selectedEquipmentId.value)) : undefined
  if (!item || item.relatedEquipment || !item.relatedEquipmentId) return item
  const related = devices.value.find((candidate) => candidate.id === item.relatedEquipmentId)
  return related ? { ...item, relatedEquipment: related.name } : item
})
const currentChoices = computed(() => devices.value.filter((item) => item.type === selectedType.value))
const summaryStats = computed(() => {
  const online = devices.value.filter((d) => d.communication && !d.communication.includes('离线')).length
  const radarOk = devices.value.filter((d) => d.radarStatus === '正常').length
  return [
  { label: '在线设备', value: `${online} / ${devices.value.length}`, icon: Connection, tone: 'primary' },
  { label: '雷达正常', value: radarOk + ' / ' + devices.value.length, icon: DataLine, tone: radarDown.value ? 'warning' : 'success' },
  { label: '当前风险', value: risk.value, icon: WarningFilled, tone: risk.value === '紧急' ? 'danger' : risk.value === '安全' ? 'success' : 'warning' },
  { label: '示警链路', value: pair.value?.pairId ? '声光示警' : !pair.value || controlFailure.value ? '待确认' : '正常', icon: Cpu, tone: controlFailure.value ? 'danger' : pair.value ? 'success' : 'warning' },
  ]
})
// 「PLC 已确认停机」是旧版后端的文案，滚动升级期间仍可能收到
const STOP_CONFIRMED = ['设备上报已停机', '人工确认停机', 'PLC 已确认停机']
const releaseChecks = computed(() => [
  { label: '设备已经停止', passed: deviceStopped.value },
  { label: '安全回撤路径已确认', passed: deviceStopped.value },
  { label: '传感器工作正常', passed: risk.value !== '待确认' },
  { label: '已有设备上报或人工确认停机', passed: STOP_CONFIRMED.includes(plcStatus.value) },
])

function upsertDevice(device: CollisionEquipment): void {
  const index = devices.value.findIndex((item) => item.id === device.id)
  if (index >= 0) devices.value.splice(index, 1, device)
}

let collisionReloadTimer: ReturnType<typeof setTimeout> | undefined
const devicesGuard = createLatestGuard()
const pairGuard = createLatestGuard()
const trendGuard = createLatestGuard()

function scheduleCollisionReload(): void {
  clearTimeout(collisionReloadTimer)
  collisionReloadTimer = setTimeout(refreshOverview, 250)
}

function refreshReadings(): void {
  void loadPair()
  void loadTrend()
}

function refreshOverview(): void {
  void loadDevices()
  refreshReadings()
  void loadMapContext()
}

async function loadMapContext(): Promise<void> {
  if (!auth.canPage('/overview')) return
  try {
    const map = await overviewApi.getMap()
    contextFences.value = mapFences(map)
    contextPeople.value = map.people
  } catch {
    // 周边人员与围栏是增强上下文，加载失败不影响设备防碰撞主链
  }
}

async function loadDevices(): Promise<void> {
  const token = devicesGuard.next()
  try {
    const data = await collisionApi.devices()
    if (!devicesGuard.isLatest(token)) return
    devices.value = data
    const requestedId = pendingDeviceId
    pendingDeviceId = ''
    const requested = requestedId ? data.find((item) => item.id === requestedId) : undefined
    if (requested) {
      selectedType.value = requested.type
      selectedCurrentId.value = requested.id
      return
    }
    if (!data.some((item) => item.id === selectedCurrentId.value)) {
      const first = data.find((item) => item.type === selectedType.value) ?? data[0]
      if (first) selectedType.value = first.type
      selectedCurrentId.value = first?.id ?? ''
    }
  } catch (err) {
    if (devicesGuard.isLatest(token)) ElMessage.error(err instanceof Error ? err.message : '设备数据加载失败')
  }
}

async function loadTrend(): Promise<void> {
  const token = trendGuard.next()
  if (!hasPair.value) return
  try {
    const points = await collisionApi.trend(selectedCurrentId.value)
    if (trendGuard.isLatest(token)) trendPoints.value = points
  } catch {
    if (trendGuard.isLatest(token)) trendPoints.value = []
  }
}

async function loadPair(): Promise<void> {
  const token = pairGuard.next()
  pairLoading.value = hasPair.value
  if (!hasPair.value) return
  try {
    const result = await collisionApi.pair(selectedCurrentId.value, selectedRelatedId.value)
    if (!pairGuard.isLatest(token)) return
    pair.value = result
    linkageSteps.value = result.steps
  } catch {
    if (!pairGuard.isLatest(token)) return
    pair.value = undefined
    linkageSteps.value = []
  } finally {
    if (pairGuard.isLatest(token)) pairLoading.value = false
  }
}

async function simulate(scenario: string, selection: number): Promise<CollisionSimulateResult | undefined> {
  const result = await collisionApi.simulate(selectedCurrentId.value, scenario)
  if (selection !== selectionVersion) return undefined
  // 模拟回执只提供距离和风险，完整读数由下一次配对查询填入。
  pair.value = result
  deviceStopped.value = result.deviceStopped
  controlFailure.value = result.controlFailure
  plcStatus.value = result.plcStatus
  linkageSteps.value = result.steps
  upsertDevice(result.device)
  upsertDevice(result.related)
  refreshReadings()
  return result
}

function simulateApproach(): void {
  simulationRunning.value = true
  const selection = selectionVersion
  let previousRisk = risk.value

  async function step(index: number): Promise<void> {
    try {
      const result = await simulate('approach', selection)
      if (!result) return
      if (result.risk !== previousRisk) {
        if (result.risk === '预警') ElMessage.warning('设备距离进入预警范围，建议减速')
        if (result.risk === '严重') ElMessage.warning('设备距离进入严重风险范围')
        previousRisk = result.risk
      }
      if (index < 5) {
        approachTimer = setTimeout(() => void step(index + 1), 850)
        return
      }
      if (!result.pairId && result.risk === '紧急') {
        ElMessage.error('紧急碰撞风险，正在向设备控制层推送防护告警')
        const steps = await collisionApi.linkage(selectedCurrentId.value, 'success')
        if (selection !== selectionVersion) return
        linkageSteps.value = steps
        if (steps.some((item) => item.id === 'plc' && item.state === 'success')) {
          deviceStopped.value = true
          plcStatus.value = '设备上报已停机'
          ElMessage.success('已收到设备侧上报的停机状态')
        } else {
          ElMessage.warning('防护通知已推送设备控制层，本体安全停机由本地 PLC 独立执行')
        }
        void loadDevices()
        void loadPair()
      }
      simulationRunning.value = false
    } catch (err) {
      if (selection !== selectionVersion) return
      simulationRunning.value = false
      ElMessage.error(err instanceof Error ? err.message : '模拟失败')
    }
  }

  approachTimer = setTimeout(() => void step(1), 850)
}

async function simulateFailure(): Promise<void> {
  const selection = selectionVersion
  simulationRunning.value = true
  try {
    const result = await simulate('linkageFail', selection)
    if (result?.controlFailure) ElMessage.error('未收到设备侧停机回执，请现场确认')
  } catch (err) {
    if (selection === selectionVersion) ElMessage.error(err instanceof Error ? err.message : '联动失败模拟失败')
  } finally {
    if (selection === selectionVersion) simulationRunning.value = false
  }
}

async function confirmTakeover(): Promise<void> {
  takeoverOpen.value = false
  const selection = selectionVersion
  try {
    const result = await collisionApi.takeover(selectedCurrentId.value, auth.displayName || '现场操作员', '现场停机人工复核登记')
    if (selection !== selectionVersion) return
    controlFailure.value = false
    takeoverDone.value = true
    deviceStopped.value = true
    plcStatus.value = result.plcStatus
    ElMessage.success('已登记现场确认，设备记录为停止')
    void loadDevices()
    void loadPair()
  } catch (err) {
    if (selection === selectionVersion) ElMessage.error(err instanceof Error ? err.message : '现场确认登记失败')
  }
}

async function toggleRadar(): Promise<void> {
  const selection = selectionVersion
  simulationRunning.value = true
  try {
    const result = await simulate(radarDown.value ? 'radarRecover' : 'radarDown', selection)
    if (!result) return
    if (result.radarDown) {
      ElMessage.warning('传感器降级，建议限制设备运行')
    } else {
      takeoverDone.value = false
      ElMessage.success('雷达数据已恢复，安全距离重新确认')
    }
  } catch (err) {
    if (selection === selectionVersion) ElMessage.error(err instanceof Error ? err.message : '雷达状态切换失败')
  } finally {
    if (selection === selectionVersion) simulationRunning.value = false
  }
}

function releaseRisk(): void {
  releaseOpen.value = false
  const selection = selectionVersion
  ElMessageBox.confirm('确认提交设备运行限制解除申请？提交后由人员审批，不会控制设备。', '申请解除限制', { confirmButtonText: '确认申请', cancelButtonText: '取消', type: 'warning' })
    .then(async () => {
      if (selection !== selectionVersion) return
      try {
        const response = await collisionApi.releaseRequest(selectedCurrentId.value, auth.displayName || '现场操作员', releaseChecks.value.filter((item) => item.passed).map((item) => item.label))
        if (selection !== selectionVersion) return
        if (await simulate('reset', selection)) {
          takeoverDone.value = false
          ElMessage.success('解除限制申请 ' + response.requestId + ' 已提交，等待审批')
        }
      } catch (err) {
        if (selection === selectionVersion) ElMessage.error(err instanceof Error ? err.message : '解除申请失败')
      }
    }).catch(() => undefined)
}

function openEquipment(equipment: CollisionEquipment): void {
  selectedEquipmentId.value = equipment.id
  drawerOpen.value = true
}

/** 同页深链切换：例如从设备详情点击关联设备时，直接切到目标设备而不必整页刷新。 */
function applyRequestedDevice(raw: unknown): void {
  const id = typeof raw === 'string' ? raw.trim() : ''
  if (!id) return
  const requested = devices.value.find((item) => item.id === id)
  if (!requested) {
    pendingDeviceId = id
    void loadDevices()
    return
  }
  selectedType.value = requested.type
  selectedCurrentId.value = requested.id
  if (drawerOpen.value) selectedEquipmentId.value = requested.id
}

function updateType(type: typeof selectedType.value): void {
  selectedType.value = type
  selectedCurrentId.value = currentChoices.value[0]?.id ?? ''
}

watch([selectedCurrentId, selectedRelatedId, hasPair], () => {
  selectionVersion += 1
  clearTimeout(approachTimer)
  pair.value = undefined
  trendPoints.value = []
  linkageSteps.value = []
  simulationRunning.value = false
  deviceStopped.value = false
  controlFailure.value = false
  takeoverDone.value = false
  plcStatus.value = '待命'
  takeoverOpen.value = false
  releaseOpen.value = false
  refreshReadings()
})

watch(() => route.query.device, (value) => {
  applyRequestedDevice(value)
})

onMounted(() => {
  void loadDevices()
  void loadMapContext()
  sharedLiveSocket.connect()
  disposeLive = sharedLiveSocket.onMessage((raw) => {
    if (typeof raw.type === 'string' && (raw.type.startsWith('collision.') || (pair.value?.pairId && raw.type.startsWith('alert.')))) {
      scheduleCollisionReload()
    }
  })
})
onBeforeUnmount(() => {
  selectionVersion += 1
  devicesGuard.next()
  pairGuard.next()
  trendGuard.next()
  clearTimeout(approachTimer)
  clearTimeout(collisionReloadTimer)
  disposeLive?.()
})
</script>

<template>
  <section class="page-content collision-page">
    <header class="module-intro collision-intro header-actions-only">
      <div class="collision-summary-stats"><div v-for="item in summaryStats" :key="item.label" :data-tone="item.tone"><span><el-icon><component :is="item.icon" /></el-icon></span><div><small>{{ item.label }}</small><b>{{ item.value }}</b></div></div></div>
    </header>

    <div class="dashboard-card collision-filter-bar">
      <div class="equipment-type-chips"><small>设备类型</small><button v-for="type in ['转运车辆','翻箱机','龙门吊'] as const" :key="type" type="button" :class="{ active: selectedType === type }" @click="updateType(type)">{{ type }}</button></div>
      <label><small>当前设备</small><el-select v-model="selectedCurrentId" aria-label="当前设备"><el-option v-for="item in currentChoices" :key="item.id" :label="item.name" :value="item.id" /></el-select></label>
      <div class="collision-paired-device"><small>关联设备</small><b>{{ relatedEquipment?.name || '暂无配对设备' }}</b></div>
      <div class="filter-device-state"><small>状态</small><StatusBadge :status="currentEquipment?.status ?? '—'" /></div>
      <div v-if="isSimulatorEnabled" class="collision-demo-actions">
        <button type="button" class="primary" :disabled="!pair || simulationRunning || radarDown" @click="simulateApproach"><el-icon><VideoPause /></el-icon>{{ simulationRunning ? '模拟进行中' : '模拟接近风险' }}</button>
        <button v-if="pair && !pair.pairId" type="button" :disabled="simulationRunning" @click="simulateFailure">模拟联动失败</button>
        <button type="button" :class="{ warning: radarDown }" :disabled="!pair || simulationRunning" @click="toggleRadar"><el-icon><RefreshRight /></el-icon>{{ radarDown ? '恢复雷达' : '模拟雷达断数' }}</button>
      </div>
    </div>

    <div class="collision-core-grid">
      <EquipmentRelationMap
        v-if="currentEquipment && relatedEquipment"
        :current="currentEquipment"
        :related="relatedEquipment"
        :all-devices="devices"
        :fences="contextFences"
        :people="contextPeople"
        :distance="distance"
        :rel-speed="pair?.relSpeed"
        :direction="pair?.direction"
        :risk="risk"
        :radar-down="radarDown"
        :mitigation-code="pair?.mitigationCode"
        :mitigation-label="pair?.mitigationLabel"
        @select-equipment="openEquipment"
        :warning-m="collisionThresholds.warning"
        :severe-m="collisionThresholds.severe"
        :urgent-m="collisionThresholds.urgent"
      />
      <RiskStatusPanel :risk="risk" :distance="distance" :pair="pair" :loading="pairLoading" :has-pair="hasPair" :device-stopped="deviceStopped" :plc-status="plcStatus" :control-failure="controlFailure" :takeover-done="takeoverDone" @refresh="refreshOverview" @takeover="takeoverOpen = true" @release="releaseOpen = true" />
    </div>

    <div class="collision-bottom-grid"><DistanceTrendChart :points="trendPoints" :risk="risk" :warning-m="collisionThresholds.warning" :severe-m="collisionThresholds.severe" :urgent-m="collisionThresholds.urgent" /><SafetyLinkagePanel :steps="linkageSteps" :sound-light-only="!!pair?.pairId" /></div>

    <EquipmentDetailDrawer v-model="drawerOpen" :equipment="selectedEquipment" @history="router.push({ path: '/alarms', query: { keyword: selectedEquipment?.id } })" @locate="router.push({ path: '/overview', query: { device: selectedEquipment?.id } })" @request-release="releaseOpen = true" />
    <ManualTakeoverDialog v-model="takeoverOpen" @confirm="confirmTakeover" />
    <RiskReleaseDialog v-model="releaseOpen" :checks="releaseChecks" @confirm="releaseRisk" />
  </section>
</template>
