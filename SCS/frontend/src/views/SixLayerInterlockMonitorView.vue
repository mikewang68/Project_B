<script setup lang="ts">
import { computed, onMounted, onUnmounted, shallowRef, watch } from 'vue'
import { getActivePinia } from 'pinia'
import { ElMessage } from 'element-plus/es'
import { sixLayerMonitorApi, type InterlockLayerSummary, type InterlockMonitorOverview, type InterlockNodeEvent } from '@/api/sixLayerMonitor'
import { ApiError } from '@/api/http'
import { usePlatformConfigStore } from '@/stores/platformConfig'
import { useAuthStore } from '@/stores/auth'

const platformConfig = getActivePinia() ? usePlatformConfigStore() : null
const auth = getActivePinia() ? useAuthStore() : null
const isSimulatorEnabled = computed(() =>
  auth ? auth.simulatorEnabled : import.meta.env.MODE !== 'production',
)
const canVisit = (path: string): boolean => !auth || !auth.user || auth.canPage(path)
const pollIntervalMs = computed(() => platformConfig?.heartbeatIntervalMs ?? 5000)

const overview = shallowRef<InterlockMonitorOverview>()
const events = shallowRef<InterlockNodeEvent[]>([])
const loading = shallowRef(false)
const acting = shallowRef('')
const error = shallowRef('')
const selectedLayer = shallowRef('')
const selectedState = shallowRef('')
const selectedDevice = shallowRef('')
const selectedSimLayer = shallowRef('L5_WIND')
let loadSeq = 0

const devices = computed(() => {
  const set = new Set<string>()
  for (const layer of overview.value?.layers ?? []) {
    for (const node of layer.nodes) set.add(node.deviceCode)
  }
  return Array.from(set).sort()
})

watch(devices, (list) => {
  if (!list.length) {
    selectedDevice.value = ''
  } else if (!selectedDevice.value || !list.includes(selectedDevice.value)) {
    selectedDevice.value = list[0]!
  }
}, { immediate: true })

const filteredLayers = computed<InterlockLayerSummary[]>(() => {
  const list = overview.value?.layers ?? []
  if (!selectedLayer.value) return list
  return list.filter((l) => l.layerCode === selectedLayer.value)
})

function formatTime(iso: string | null | undefined): string {
  if (!iso) return '无'
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? iso : d.toLocaleTimeString('zh-CN', { hour12: false })
}

async function loadAll(): Promise<void> {
  const seq = ++loadSeq
  loading.value = true
  error.value = ''
  try {
    const [ov, ev] = await Promise.all([
      sixLayerMonitorApi.overview({ layer: selectedLayer.value || undefined, state: selectedState.value || undefined }),
      sixLayerMonitorApi.events(25),
    ])
    if (seq !== loadSeq) return
    overview.value = ov
    events.value = ev.list
  } catch (cause) {
    if (seq !== loadSeq) return
    error.value = cause instanceof ApiError ? cause.message : '六层联锁监视数据加载失败'
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

async function runSimulate(scenario: 'offline' | 'fault' | 'shielded' | 'trip' | 'recover'): Promise<void> {
  if (!selectedDevice.value) return
  acting.value = scenario
  try {
    await sixLayerMonitorApi.simulate({ deviceCode: selectedDevice.value, layer: selectedSimLayer.value, scenario })
    const labelMap = { offline: '心跳离线', fault: '状态异常', shielded: '联锁被屏蔽', trip: '保护动作', recover: '恢复正常' }
    ElMessage.success(`已模拟 ${selectedDevice.value} 节点「${labelMap[scenario]}」监视场景`)
    await loadAll()
  } catch (cause) {
    ElMessage.error(cause instanceof ApiError ? cause.message : '演示模拟不可用（生产环境默认关闭模拟器）')
  } finally {
    acting.value = ''
  }
}

function stateTone(state: string): string {
  if (state === 'ACTIVE') return 'normal'
  if (state === 'TRIPPED') return 'info'
  if (state === 'SHIELDED' || state === 'FAULT') return 'danger'
  return 'warning'
}

let timer: ReturnType<typeof setInterval> | undefined
function restartPolling(intervalMs: number): void {
  if (timer) clearInterval(timer)
  timer = setInterval(() => { if (!document.hidden) void loadAll() }, Math.max(1000, intervalMs))
}
watch(pollIntervalMs, (ms) => { restartPolling(ms) })
onMounted(() => {
  void loadAll()
  restartPolling(pollIntervalMs.value)
})
onUnmounted(() => { if (timer) clearInterval(timer) })
</script>

<template>
  <section class="page-content interlock-monitor-page">
    <div class="dashboard-card im-boundary-bar">
      <div>
        <strong>六层安全联锁节点在线监视</strong>
        <p>{{ overview?.boundaryNote || '本模块仅做状态监视、告警与记录，不关闭、不旁路任何联锁。' }}</p>
      </div>
      <div class="im-links">
        <RouterLink v-if="canVisit('/operations')" to="/operations">返回运维监控 ↗</RouterLink>
        <RouterLink v-if="canVisit('/alarms')" to="/alarms">告警中心 ↗</RouterLink>
        <el-button size="small" :loading="loading" @click="loadAll">刷新</el-button>
      </div>
    </div>

    <p v-if="error" class="im-error" role="alert">{{ error }}</p>

    <div v-if="overview" class="im-kpi-row">
      <div class="dashboard-card im-kpi"><span>受监视节点</span><b>{{ overview.totalNodes }}</b></div>
      <div class="dashboard-card im-kpi is-normal"><span>正常 / 保护中</span><b>{{ overview.normal }}</b></div>
      <div class="dashboard-card im-kpi is-danger"><span>异常 / 被屏蔽</span><b>{{ overview.abnormal }}</b></div>
      <div class="dashboard-card im-kpi is-warning"><span>离线 / 未接入</span><b>{{ overview.offline }}</b></div>
      <div class="dashboard-card im-kpi"><span>未关闭关联告警</span><b>{{ overview.openAlerts }}</b></div>
    </div>

    <div v-if="isSimulatorEnabled" class="dashboard-card im-sim-bar">
      <span class="im-sim-title">节点状态模拟（演示）</span>
      <label>设备
        <select v-model="selectedDevice" :disabled="!devices.length">
          <option v-if="!devices.length" value="" disabled>当前作用域暂无设备</option>
          <option v-for="d in devices" :key="d" :value="d">{{ d }}</option>
        </select>
      </label>
      <label>联锁层
        <select v-model="selectedSimLayer">
          <option v-for="l in overview?.layers ?? []" :key="l.layerCode" :value="l.layerCode">L{{ l.layerNo }} {{ l.name }}</option>
        </select>
      </label>
      <div class="im-sim-buttons">
        <el-button size="small" :disabled="!selectedDevice" :loading="acting === 'shielded'" type="danger" @click="runSimulate('shielded')">模拟被屏蔽</el-button>
        <el-button size="small" :disabled="!selectedDevice" :loading="acting === 'fault'" type="danger" plain @click="runSimulate('fault')">模拟异常</el-button>
        <el-button size="small" :disabled="!selectedDevice" :loading="acting === 'offline'" type="warning" @click="runSimulate('offline')">模拟离线</el-button>
        <el-button size="small" :disabled="!selectedDevice" :loading="acting === 'trip'" @click="runSimulate('trip')">模拟保护动作</el-button>
        <el-button size="small" :disabled="!selectedDevice" :loading="acting === 'recover'" type="success" plain @click="runSimulate('recover')">恢复正常</el-button>
      </div>
      <small>提示：模拟功能受服务端 app.demo.simulator-enabled 开关保护；联锁保护动作由本地 PLC 独立执行。</small>
    </div>

    <div class="dashboard-card im-filter-bar">
      <span>层级筛选：</span>
      <button type="button" class="im-chip" :class="{ active: selectedLayer === '' }" @click="selectedLayer = ''; loadAll()">全部六层</button>
      <button v-for="l in overview?.layers ?? []" :key="l.layerCode" type="button" class="im-chip" :class="{ active: selectedLayer === l.layerCode }" @click="selectedLayer = l.layerCode; loadAll()">L{{ l.layerNo }}</button>
      <span class="im-filter-sep">状态：</span>
      <select v-model="selectedState" @change="loadAll">
        <option value="">全部状态</option>
        <option value="ACTIVE">正常生效</option>
        <option value="TRIPPED">保护动作中</option>
        <option value="ABNORMAL">全部异常/离线</option>
        <option value="SHIELDED">联锁被屏蔽</option>
        <option value="FAULT">状态异常</option>
        <option value="OFFLINE">离线/未接入</option>
      </select>
    </div>

    <div class="im-layer-grid">
      <article v-for="layer in filteredLayers" :key="layer.layerCode" class="dashboard-card im-layer-card">
        <header>
          <div><span class="im-layer-no">L{{ layer.layerNo }}</span><h3>{{ layer.name }}</h3></div>
          <div class="im-layer-stats"><b>{{ layer.normal }}/{{ layer.total }}</b> 正常 <em v-if="layer.shielded">{{ layer.shielded }} 屏蔽</em></div>
        </header>
        <p class="im-layer-desc">{{ layer.description }}</p>
        <ul class="im-node-list">
          <li v-for="node in layer.nodes" :key="node.nodeCode" class="im-node-item" :data-tone="stateTone(node.state)">
            <div class="im-node-head">
              <span class="im-dot" aria-hidden="true"></span>
              <strong>{{ node.deviceCode }}</strong>
              <span class="im-state-tag" :data-tone="stateTone(node.state)">{{ node.stateLabel }}</span>
              <RouterLink v-if="node.alertId" :to="{ path: '/alarms', query: { eventId: node.alertId } }" class="im-alert-link">告警 {{ node.alertId.slice(-6) }} ↗</RouterLink>
            </div>
            <p v-if="node.detail" class="im-node-detail">{{ node.detail }}</p>
            <small class="im-node-meta">节点 {{ node.nodeCode }} · 最后上报 {{ formatTime(node.lastReportAt) }}</small>
          </li>
        </ul>
        <p v-if="!layer.nodes.length" class="im-empty">当前筛选条件下暂无节点</p>
      </article>
    </div>

    <div class="dashboard-card im-events-card">
      <header><h3>最近联锁监视事件台账</h3><span>异常自动去重建告警，恢复不自动关闭（人工确认闭环）</span></header>
      <table v-if="events.length">
        <thead><tr><th>时间</th><th>联锁层级</th><th>节点</th><th>状态变化</th><th>风险</th><th>说明</th></tr></thead>
        <tbody>
          <tr v-for="(ev, idx) in events" :key="ev.time + idx">
            <td>{{ formatTime(ev.time) }}</td>
            <td>{{ ev.layerName }}</td>
            <td>{{ ev.nodeCode }}</td>
            <td>{{ ev.fromState }} → {{ ev.toState }}</td>
            <td>{{ ev.riskCode }}</td>
            <td>{{ ev.message }}</td>
          </tr>
        </tbody>
      </table>
      <p v-else class="im-empty">暂无状态变更事件（各节点当前状态如上）</p>
    </div>
  </section>
</template>

<style scoped>
.interlock-monitor-page { display: flex; flex-direction: column; gap: 14px; }
.im-boundary-bar { display: flex; justify-content: space-between; align-items: center; gap: 16px; padding: 14px 18px; flex-wrap: wrap; }
.im-boundary-bar strong { font-size: 15px; }
.im-boundary-bar p { margin: 5px 0 0; font-size: 12.5px; color: var(--color-text-secondary); }
.im-links { display: flex; align-items: center; gap: 12px; font-size: 12.5px; }
.im-links a { color: var(--color-primary); text-decoration: none; }
.im-error { margin: 0; padding: 10px 14px; border-radius: 10px; color: #c43636; background: #fef0f0; font-size: 13px; }
.im-kpi-row { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 12px; }
.im-kpi { display: flex; flex-direction: column; gap: 6px; padding: 12px 16px; }
.im-kpi span { font-size: 12px; color: var(--color-text-secondary); }
.im-kpi b { font-size: 24px; }
.im-kpi.is-normal b { color: #2d8a3e; }
.im-kpi.is-danger b { color: #d4380d; }
.im-kpi.is-warning b { color: #c47d0a; }
.im-sim-bar, .im-filter-bar { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; padding: 12px 16px; font-size: 12.5px; }
.im-sim-title { font-weight: 700; }
.im-sim-bar select, .im-filter-bar select { height: 30px; border: 1px solid var(--color-border); border-radius: 7px; padding: 0 8px; background: #fff; }
.im-sim-buttons { display: flex; flex-wrap: wrap; gap: 6px; }
.im-sim-bar small { color: var(--color-text-tertiary); width: 100%; }
.im-chip { height: 28px; padding: 0 11px; border-radius: 999px; border: 1px solid #dcdfe6; background: #fff; cursor: pointer; font-size: 12px; }
.im-chip.active { color: #fff; border-color: var(--color-primary); background: var(--color-primary); }
.im-filter-sep { margin-left: 8px; }
.im-layer-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 14px; }
.im-layer-card { padding: 14px 16px; }
.im-layer-card header { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.im-layer-card header > div:first-child { display: flex; align-items: center; gap: 8px; }
.im-layer-no { display: inline-flex; align-items: center; justify-content: center; width: 28px; height: 24px; border-radius: 6px; background: var(--color-primary-soft); color: var(--color-primary); font-weight: 700; font-size: 12px; }
.im-layer-card h3 { margin: 0; font-size: 14px; }
.im-layer-stats { font-size: 12px; color: var(--color-text-secondary); white-space: nowrap; }
.im-layer-stats em { margin-left: 6px; color: #c43636; font-style: normal; font-weight: 700; }
.im-layer-desc { margin: 8px 0 10px; font-size: 12px; color: var(--color-text-secondary); }
.im-node-list { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 8px; max-height: 360px; overflow-y: auto; }
.im-node-item { padding: 9px 10px; border-radius: 8px; border: 1px solid #ebeef5; background: #fafcff; }
.im-node-item[data-tone="danger"] { border-color: #fbc4c4; background: #fff5f5; }
.im-node-item[data-tone="warning"] { border-color: #f5dab1; background: #fffbf2; }
.im-node-item[data-tone="normal"] { border-color: #d8efdc; background: #f7fcf8; }
.im-node-head { display: flex; align-items: center; gap: 7px; font-size: 12.5px; flex-wrap: wrap; }
.im-dot { width: 8px; height: 8px; border-radius: 50%; background: #67c23a; }
.im-node-item[data-tone="danger"] .im-dot { background: #f56c6c; }
.im-node-item[data-tone="warning"] .im-dot { background: #e6a23c; }
.im-state-tag { font-size: 11px; padding: 1px 6px; border-radius: 4px; background: #eef3f8; }
.im-alert-link { margin-left: auto; color: #c43636; font-size: 11.5px; text-decoration: none; }
.im-node-detail { margin: 5px 0 3px; font-size: 12px; color: #5a6b7d; }
.im-node-meta { font-size: 11px; color: var(--color-text-tertiary); }
.im-events-card { padding: 14px 16px; overflow-x: auto; }
.im-events-card header { display: flex; align-items: baseline; gap: 12px; margin-bottom: 10px; }
.im-events-card h3 { margin: 0; font-size: 14px; }
.im-events-card header span { font-size: 12px; color: var(--color-text-secondary); }
.im-events-card table { width: 100%; border-collapse: collapse; font-size: 12px; }
.im-events-card th, .im-events-card td { text-align: left; padding: 8px 10px; border-bottom: 1px solid #eef2f6; white-space: nowrap; }
.im-events-card th { color: var(--color-text-secondary); font-weight: 600; background: #f8fafc; }
.im-events-card td:last-child { white-space: normal; min-width: 260px; }
.im-empty { font-size: 12.5px; color: var(--color-text-tertiary); }
@media (max-width: 1100px) { .im-layer-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); } .im-kpi-row { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
@media (max-width: 720px) { .im-layer-grid { grid-template-columns: 1fr; } .im-kpi-row { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>
