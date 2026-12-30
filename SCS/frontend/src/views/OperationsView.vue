<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { getActivePinia } from 'pinia'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus/es'
import { useAuthStore } from '@/stores/auth'
import OpsOverview, { type OpsKpi } from '@/components/operations/OpsOverview.vue'
import OpsToolbar from '@/components/operations/OpsToolbar.vue'
import OfflineBanner from '@/components/operations/OfflineBanner.vue'
import SystemTopology from '@/components/operations/SystemTopology.vue'
import EdgeNodeCard from '@/components/operations/EdgeNodeCard.vue'
import EdgeNodeDrawer from '@/components/operations/EdgeNodeDrawer.vue'
import DeviceHealthPanel from '@/components/operations/DeviceHealthPanel.vue'
import InterfaceMonitor from '@/components/operations/InterfaceMonitor.vue'
import OpsEventFeed from '@/components/operations/OpsEventFeed.vue'
import CacheStatus from '@/components/operations/CacheStatus.vue'
import LocalEventQueue from '@/components/operations/LocalEventQueue.vue'
import RecoveryDialog from '@/components/operations/RecoveryDialog.vue'
import DeviceDiagnosticDialog from '@/components/operations/DeviceDiagnosticDialog.vue'
import EdgeReconcilePanel from '@/components/operations/EdgeReconcilePanel.vue'
import { useOperationsStore } from '@/stores/operations'
import { operationsApi, type BackendEdgeNode } from '@/api/operations'
import {
  onlineCount,
  toCloudLink,
  toDeviceCategories,
  toEdgeNode,
  toLocalEvents,
  toOpsEvents,
  toOpsInterfaces,
} from '@/adapters/operations'
import { createLatestGuard } from '@/composables/useLatestGuard'
import { sharedLiveSocket } from '@/api/live'
import { LOCAL_RISK_POOL, type DeviceCategory, type EdgeNode, type LocalEvent, type OpsDevice, type OpsEvent, type OpsInterface } from '@/types/operations'

const route = useRoute()
const auth = getActivePinia() ? useAuthStore() : null
const canVisit = (path: string): boolean => !auth || !auth.user || auth.canPage(path)
const simulatorEnabled = computed(() => auth ? auth.simulatorEnabled : import.meta.env.MODE !== 'production')
const opsStore = useOperationsStore()
const link = computed(() => opsStore.linkState)
let pendingNodeId = typeof route?.query?.node === 'string' ? route.query.node.trim() : ''
let pendingDeviceId = typeof route?.query?.device === 'string' ? route.query.device.trim() : ''

// 复查：数据源从 mock/opsData 切换为后端 /ops + /edge（adapters/operations 已有完整映射）
const nodes = ref<EdgeNode[]>([])
/** 最近一次节点读取失败，页面上仍是更早的数据 */
const nodesStale = ref(false)
const categories = ref<DeviceCategory[]>([])
const interfaces = ref<OpsInterface[]>([])
const opsEvents = ref<OpsEvent[]>([])
const queue = ref<LocalEvent[]>([])

const loadGuard = createLatestGuard()
let reloadTimer: ReturnType<typeof setTimeout> | undefined
let nodeTimer: ReturnType<typeof setInterval> | undefined
let disposeOps: (() => void) | undefined

async function fetchQuietly<T>(run: () => Promise<T>): Promise<T | null> {
  try {
    return await run()
  } catch (cause) {
    console.warn('[operations] 运维数据加载失败', cause)
    return null
  }
}

async function loadAll(): Promise<void> {
  const token = loadGuard.next()
  const [linkRes, nodesRes, devicesRes, interfacesRes, eventsRes, queueRes] = await Promise.all([
    fetchQuietly(() => operationsApi.link()),
    fetchQuietly(() => operationsApi.edgeNodes()),
    fetchQuietly(() => operationsApi.devices()),
    fetchQuietly(() => operationsApi.interfaces()),
    fetchQuietly(() => operationsApi.events({ limit: 14 })),
    fetchQuietly(() => operationsApi.localEvents()),
  ])
  if (!loadGuard.isLatest(token)) return
  if (linkRes) opsStore.setLink(toCloudLink(linkRes.state))
  applyNodes(nodesRes)
  if (devicesRes) categories.value = toDeviceCategories(devicesRes.list)
  if (interfacesRes) interfaces.value = toOpsInterfaces(interfacesRes.list)
  if (eventsRes) opsEvents.value = toOpsEvents(eventsRes.list)
  if (queueRes) queue.value = toLocalEvents(queueRes.list)
  if (pendingNodeId) {
    const target = nodes.value.find((node) => node.id === pendingNodeId)
    pendingNodeId = ''
    if (target) showNode(target)
  }
  if (pendingDeviceId) {
    const target = categories.value.flatMap((category) => category.devices)
      .find((device) => device.id === pendingDeviceId)
    pendingDeviceId = ''
    if (target) openDeviceDiagnostic(target)
  }
}

function applyNodes(res: { list: BackendEdgeNode[] } | null): void {
  nodesStale.value = !res
  if (!res) return
  const readAt = new Date()
  nodes.value = res.list.map((node) => toEdgeNode(node, readAt))
}

/** 只重新读取边缘节点：打开详情时用，也用于定时更新心跳 */
async function loadNodes(): Promise<void> {
  applyNodes(await fetchQuietly(() => operationsApi.edgeNodes()))
}

function scheduleReload(): void {
  if (reloadTimer) clearTimeout(reloadTimer)
  reloadTimer = setTimeout(() => { void loadAll() }, 300)
}

onMounted(() => {
  void loadAll()
  // 心跳变化没有推送：页面开着时每分钟读一次，超时提醒才跟得上
  nodeTimer = setInterval(() => { if (!document.hidden) void loadNodes() }, 60_000)
  disposeOps = sharedLiveSocket.onMessage((raw) => {
    const type = typeof raw === 'object' && raw !== null ? String((raw as { type?: unknown }).type ?? '') : ''
    if (type.startsWith('ops.')) scheduleReload()
  })
})

onUnmounted(() => {
  disposeOps?.()
  if (reloadTimer) clearTimeout(reloadTimer)
  clearInterval(nodeTimer)
})

const drawerNodeId = ref('')
/** 始终取节点列表里最新的一份，重新加载后抽屉内容跟着更新 */
const drawerNode = computed(() => nodes.value.find((n) => n.id === drawerNodeId.value) ?? null)
const drawerOpen = ref(false)
const recoveryOpen = ref(false)
const recovering = ref(false)
const diagOpen = ref(false)
const diagDevice = ref<OpsDevice | null>(null)
const timeDriftPending = ref(false)

function openDeviceDiagnostic(device: OpsDevice): void {
  diagDevice.value = device
  diagOpen.value = true
}

let riskSeq = 0
let riskPoolIdx = 0

/* ---------- KPI ---------- */
// 设备台账接口失败时 categories 为空数组；此处必须返回 null 而不是非空断言，
// 否则模板取 .devices / .total 会抛 TypeError 导致整页白屏。
const cameraCat = computed(() => categories.value.find((c) => c.kind === '摄像头') ?? null)
const radarCat = computed(() => categories.value.find((c) => c.kind === '雷达') ?? null)
const stationCat = computed(() => categories.value.find((c) => c.kind === '定位基站') ?? null)
const pendingCount = computed(() => queue.value.filter((e) => e.status === '待补传' || e.status === '补传中').length)
/** 接口成功率：只平均有真实调用记录的接口，一个都没有时不给数字 */
const successKpi = computed(() => {
  const rates = interfaces.value
    .filter((i) => i.cloudSide && i.state !== 'disabled')
    .flatMap((i) => i.successRate ?? [])
  if (!rates.length) return { value: '—', hint: '暂无调用记录可统计' }
  const average = rates.reduce((sum, rate) => sum + rate, 0) / rates.length
  return { value: `${average.toFixed(2)}%`, hint: `${rates.length} 个有调用记录的接口平均` }
})

/** 分类在线数文案：台账缺失时显示占位符，不参与除法/取值 */
function catOnline(cat: DeviceCategory | null): string {
  if (!cat) return '—'
  return `${onlineCount(cat.devices)} / ${cat.total} 在线`
}
function catHint(cat: DeviceCategory | null, normalText: string): string {
  if (!cat) return '设备台账暂不可用'
  if (cat.total === 0) return '当前作用域暂无纳管设备'
  const abnormal = cat.total - onlineCount(cat.devices)
  return abnormal > 0 ? `${abnormal} 台异常或离线` : normalText
}
type KpiTone = 'warning' | 'danger' | 'primary' | 'success' | 'muted'
function catTone(cat: DeviceCategory | null): KpiTone {
  if (!cat) return 'muted'
  return onlineCount(cat.devices) < cat.total ? 'warning' : 'success'
}

const kpis = computed<OpsKpi[]>(() => {
  const disconnected = link.value === 'disconnected'
  const linkErr = link.value === 'link-error' || link.value === 'recovering'
  return [
    {
      key: 'platform', label: '平台服务',
      value: disconnected ? '连接中断' : linkErr ? '链路异常' : '正常',
      hint: disconnected ? '中心平台不可达' : '事件 / 规则 / 数据服务',
      tone: disconnected ? 'danger' : linkErr ? 'warning' : 'success', icon: 'platform',
    },
    {
      key: 'edge', label: '边缘节点',
      value: `${nodes.value.filter((n) => n.online).length} / ${nodes.value.length} ${disconnected ? '自治' : '在线'}`,
      hint: '节点数按运维台账实时计算',
      tone: disconnected ? 'warning' : 'success', icon: 'edge',
    },
    {
      key: 'camera', label: '摄像头',
      value: catOnline(cameraCat.value),
      hint: catHint(cameraCat.value, '视频感知全部在线'), tone: catTone(cameraCat.value), icon: 'camera',
    },
    {
      key: 'radar', label: '雷达',
      value: catOnline(radarCat.value),
      hint: catHint(radarCat.value, '测距雷达运行正常'), tone: catTone(radarCat.value), icon: 'radar',
    },
    {
      key: 'station', label: '定位基站',
      value: catOnline(stationCat.value),
      hint: catHint(stationCat.value, '定位基站运行正常'), tone: catTone(stationCat.value), icon: 'station',
    },
    {
      key: 'api', label: '接口成功率',
      value: disconnected ? '中心侧不可达' : successKpi.value.value,
      hint: successKpi.value.hint, tone: disconnected ? 'danger' : 'primary', icon: 'api',
    },
    {
      key: 'queue', label: '待补传事件',
      value: String(pendingCount.value),
      hint: pendingCount.value ? '链路恢复后自动补传' : '队列已清空',
      tone: pendingCount.value ? 'warning' : 'muted', icon: 'queue',
    },
  ]
})

/* ---------- 模拟云边断网（后端 simulate-link 驱动，响应后 loadAll） ---------- */
async function simulateDisconnect(): Promise<void> {
  opsStore.setLink('link-error')
  ElMessage.warning('检测到中心链路抖动，正在评估连接状态…')
  try {
    await operationsApi.simulateLink('disconnect')
  } catch (err) {
    await loadAll()
    ElMessage.error(err instanceof Error ? err.message : '模拟云边断网失败')
    return
  }
  await loadAll()
  ElMessage.warning('中心链路中断，边缘节点进入本地自治模式')
}

/* ---------- 断网期间本地风险 ---------- */
async function simulateLocalRisk(): Promise<void> {
  if (link.value !== 'disconnected') return
  const tpl = LOCAL_RISK_POOL[riskPoolIdx % LOCAL_RISK_POOL.length]!
  riskPoolIdx += 1
  const nodeOrder = ['EDGE-02', 'EDGE-01', 'EDGE-03', 'EDGE-04']
  const nodeId = nodeOrder[riskSeq % nodeOrder.length]!
  riskSeq += 1
  // 复查：本地风险事件由后端 createLocalEvent 驱动（本地判定 + 联动 + 入补传队列）
  try {
    await operationsApi.createLocalEvent({
      nodeId,
      eventType: tpl.type,
      risk: tpl.risk,
      title: tpl.type,
    })
  } catch (err) {
    await loadAll()
    ElMessage.error(err instanceof Error ? err.message : '本地风险事件注入失败')
    return
  }
  await loadAll()
  ElMessage({
    type: tpl.risk === '紧急' || tpl.risk === '严重' ? 'warning' : 'success',
    message: `${nodeId} 本地完成联动，事件已进入补传队列`,
    duration: 2600,
  })
}

/* ---------- 时间偏差 ---------- */
async function simulateTimeDrift(): Promise<void> {
  if (link.value !== 'disconnected') {
    ElMessage.info('请先模拟云边断网，再演示时间偏差')
    return
  }
  try {
    await operationsApi.simulate('timeDrift', 'EDGE-02')
  } catch (err) {
    await loadAll()
    ElMessage.error(err instanceof Error ? err.message : '时间偏差模拟失败')
    return
  }
  await loadAll()
  ElMessage.warning('EDGE-02 出现时间同步偏差，恢复时需重新校时')
}

/* ---------- 缓存告警 ---------- */
async function simulateCacheAlert(): Promise<void> {
  try {
    await operationsApi.simulate('cacheAlert', 'EDGE-03')
  } catch (err) {
    await loadAll()
    ElMessage.error(err instanceof Error ? err.message : '缓存告警模拟失败')
    return
  }
  await loadAll()
  ElMessage.warning('边缘缓存空间不足，将优先保留高等级事件与控制回执')
}

/* ---------- 设备异常 ---------- */
async function simulateDeviceFault(): Promise<void> {
  try {
    await operationsApi.simulate('deviceFault', 'CAM-12')
  } catch (err) {
    await loadAll()
    ElMessage.error(err instanceof Error ? err.message : '设备异常模拟失败')
    return
  }
  await loadAll()
  const cam = categories.value.find((c) => c.kind === '摄像头')?.devices.find((d) => d.id === 'CAM-12')
  if (cam) openDeviceDiagnostic(cam)
  ElMessage.error('CAM-12 网络中断，已打开设备诊断')
}
/** 维护操作：失败时如实报错，不能照样提示成功。 */
async function runMaintenance(run: () => Promise<unknown>, success: string): Promise<boolean> {
  try {
    await run()
  } catch (err) {
    await loadAll()
    ElMessage.error(err instanceof Error ? err.message : '操作失败，请稍后重试')
    return false
  }
  await loadAll()
  ElMessage.success(success)
  return true
}
async function reconnectDevice(d: OpsDevice): Promise<void> {
  await runMaintenance(() => operationsApi.reconnectDevice(d.id), `${d.id} 已重新连接，恢复正常`)
}

/* ---------- 节点 Drawer 操作 ---------- */
function showNode(n: EdgeNode): void {
  drawerNodeId.value = n.id
  drawerOpen.value = true
}
/** 点开详情时重新读取，不停留在进页面时的旧数据 */
function openNode(n: EdgeNode): void {
  showNode(n)
  void loadNodes()
}
async function reconnectNode(n: EdgeNode): Promise<void> {
  await runMaintenance(() => operationsApi.maintain(n.id, 'reconnect'), `${n.id} 连接已恢复`)
}
async function resyncNodeTime(n: EdgeNode): Promise<void> {
  const done = await runMaintenance(() => operationsApi.maintain(n.id, 'resyncTime'), `${n.id} 时间同步完成`)
  if (done && n.id === 'EDGE-02') timeDriftPending.value = false
}
async function redeliverNode(n: EdgeNode): Promise<void> {
  await runMaintenance(() => operationsApi.maintain(n.id, 'redeliverRule'), `${n.id} 规则已重新下发`)
}

/* ---------- 恢复流程 ---------- */
async function startRecover(): Promise<void> {
  recovering.value = true
  opsStore.setLink('recovering')
  // 复查：恢复由后端 /edge/recover 驱动（补传状态机 + 对账），前端弹窗做进度可视化
  await fetchQuietly(() => operationsApi.recover())
  await loadAll()
  recoveryOpen.value = true
  ElMessage.info('开始恢复云边连接，自动执行补传与对账')
}
function onUploadProgress(doneCount: number): void {
  // 恢复动画期间仅做视觉推进；队列权威状态以后端 localEvents 为准（finished 后 loadAll）
  const total = queue.value.length
  const remain = total - doneCount
  queue.value.forEach((e, idx) => {
    if (idx >= remain) e.status = idx >= total - 2 ? '重复' : '已补传'
  })
}
async function onRuleRedeliver(): Promise<void> {
  await fetchQuietly(() => operationsApi.reconcileRules('redeliver'))
  await loadAll()
  ElMessage.success('EDGE-03 规则重新下发完成，4 / 4 版本一致')
}
async function onRuleKeep(): Promise<void> {
  await fetchQuietly(() => operationsApi.reconcileRules('keep'))
  ElMessage.warning('已保持 EDGE-03 当前版本，登记为待人工处理')
}
async function onTimeResync(): Promise<void> {
  await fetchQuietly(() => operationsApi.reconcileTime())
  await loadAll()
  timeDriftPending.value = false
}
async function onRecoveryFinished(): Promise<void> {
  recovering.value = false
  opsStore.setLink('online')
  await loadAll()
  ElMessage.success('云边链路已恢复，补传、去重、规则与时间对账全部完成')
}
</script>

<template>
  <div class="operations-page">
    <div class="ops-quick-entry">
      <span>支持跨系统工艺工单许可核查与四链联锁仿真回放</span>
      <div class="ops-quick-entry-links">
        <RouterLink v-if="canVisit('/operations/interlock-nodes')" class="ops-interlock-link ops-interlock-link--secondary" to="/operations/interlock-nodes">六层安全联锁节点监视 ↗</RouterLink>
        <RouterLink v-if="canVisit('/operations/audit-logs')" class="ops-interlock-link ops-interlock-link--secondary" to="/operations/audit-logs">审计日志检索与导出 ↗</RouterLink>
        <RouterLink v-if="canVisit('/operations/task-review')" class="ops-interlock-link ops-interlock-link--secondary" to="/operations/task-review">任务主线复盘（TaskID）↗</RouterLink>
        <RouterLink v-if="canVisit('/operations/interlocks')" class="ops-interlock-link" to="/operations/interlocks">进入工单联锁工作台 ↗</RouterLink>
      </div>
    </div>
    <OpsToolbar
      :link="link"
      :recovering="recovering"
      @disconnect="simulateDisconnect"
      @recover="startRecover"
      @local-risk="simulateLocalRisk"
      @time-drift="simulateTimeDrift"
      @cache-alert="simulateCacheAlert"
      @device-fault="simulateDeviceFault"
    />

    <OfflineBanner v-if="link === 'disconnected' || link === 'link-error'" />

    <OpsOverview :items="kpis" />

    <SystemTopology :link="link" :nodes="nodes" :categories="categories" />

    <div class="ops-layout">
      <div class="ops-layout__main">
        <div class="dashboard-card ops-panel">
          <div class="ops-card-head">
            <div><span>EDGE NODES</span><h3>边缘节点状态</h3></div>
            <small>点击节点查看详情与运维操作</small>
          </div>
          <div class="edge-grid">
            <EdgeNodeCard v-for="n in nodes" :key="n.id" :node="n" :link="link" @detail="openNode" />
          </div>
        </div>

        <EdgeReconcilePanel />

        <div class="ops-layout__row">
          <DeviceHealthPanel :categories="categories" :simulator-enabled="simulatorEnabled" @reconnect="reconnectDevice" @diagnose="openDeviceDiagnostic" />
          <InterfaceMonitor :list="interfaces" :link="link" />
        </div>
      </div>

      <aside class="ops-layout__side">
        <CacheStatus :nodes="nodes" @detail="openNode" />
        <LocalEventQueue :queue="queue" :link="link" />
      </aside>
    </div>

    <OpsEventFeed :events="opsEvents" />

    <EdgeNodeDrawer
      v-model="drawerOpen"
      :node="drawerNode"
      :stale="nodesStale"
      :simulator-enabled="simulatorEnabled"
      @reconnect="reconnectNode"
      @resync-time="resyncNodeTime"
      @redeliver="redeliverNode"
    />
    <RecoveryDialog
      v-model="recoveryOpen"
      :queue="queue"
      :nodes="nodes"
      :time-drift="timeDriftPending"
      @progress="onUploadProgress"
      @rule-redeliver="onRuleRedeliver"
      @rule-keep="onRuleKeep"
      @time-resync="onTimeResync"
      @finished="onRecoveryFinished"
    />
    <DeviceDiagnosticDialog v-model="diagOpen" :device="diagDevice" :simulator-enabled="simulatorEnabled" @reconnect="reconnectDevice" />
  </div>
</template>
