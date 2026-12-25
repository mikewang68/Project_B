<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, shallowRef } from 'vue'
import { Flag, Van, UserFilled } from '@element-plus/icons-vue'
import { zonesApi } from '@/api/zones'
import { useLiveStore } from '@/stores/live'
import type { ZonePresence, ZoneState } from '@/types/zone'

/**
 * 装卸区状态卡片：
 * ① 实时在场——固定作业区按人员实时坐标归区计数（UWB 1Hz），已生效临时围栏按多边形判定（含隔离带）；
 * ② 设备上报——A 区限位开关判人员作业，B 区位置传感器判车辆进出。
 *
 * 未收到设备上报时后端返回 online=false、字段为 null，这里显示「未接入」——
 * 不能当成「无人 / 无车」，两者语义完全不同。
 */
const zones = ref<ZoneState[]>([])
const presence = ref<ZonePresence[]>([])
const fencesExpanded = shallowRef(false)
const liveStore = useLiveStore()
let disposeLive: (() => void) | undefined
let disposeReconnect: (() => void) | undefined
let timer: number | undefined

async function load(): Promise<void> {
  try {
    const data = await apiRequestBoth()
    zones.value = data.zones
    presence.value = data.presence
  } catch {
    // 首页其它卡片各自处理错误，这里静默保留上次数据，避免整页被一张卡片拖红
  }
}

async function apiRequestBoth(): Promise<{ zones: ZoneState[]; presence: ZonePresence[] }> {
  const [zones, presence] = await Promise.all([zonesApi.list(), zonesApi.presence()])
  return { zones, presence }
}

/** 事件可能密集到达，做 300ms 合并，避免每次上报都打一次接口 */
function scheduleReload(): void {
  if (timer !== undefined) return
  timer = window.setTimeout(() => { timer = undefined; void load() }, 300)
}

onMounted(() => {
  void load()
  // person.moved（1Hz 人员位置）/ zone.changed（设备上报）/ fence.changed（围栏生命周期）都触发合并刷新
  disposeLive = liveStore.onAlertEvent((event) => {
    if (event.type.startsWith('zone.') || event.type.startsWith('person.') || event.type.startsWith('fence.')) {
      scheduleReload()
    }
  })
  disposeReconnect = liveStore.onReconnected(() => void load())
})

onUnmounted(() => {
  disposeLive?.()
  disposeReconnect?.()
  if (timer !== undefined) window.clearTimeout(timer)
})

const fixedAreas = computed<ZonePresence[]>(() => presence.value.filter((p) => p.kind === 'fixed'))
const tempFences = computed<ZonePresence[]>(() => {
  const list = presence.value.filter((p) => p.kind === 'fence')
  return [...list].sort((a, b) => {
    const aActive = a.personCount > 0 || a.bufferCount > 0 ? 1 : 0
    const bActive = b.personCount > 0 || b.bufferCount > 0 ? 1 : 0
    if (bActive !== aActive) return bActive - aActive
    return (b.personCount + b.bufferCount) - (a.personCount + a.bufferCount)
  })
})
const activeTempFences = computed(() => tempFences.value.filter((f) => f.personCount > 0 || f.bufferCount > 0))
const idleTempFenceCount = computed(() => tempFences.value.length - activeTempFences.value.length)
const defaultFenceCount = computed(() => (activeTempFences.value.length > 0 ? activeTempFences.value.length : Math.min(4, tempFences.value.length)))
const visibleTempFences = computed(() => (fencesExpanded.value ? tempFences.value : tempFences.value.slice(0, defaultFenceCount.value)))
const hiddenTempFenceCount = computed(() => Math.max(0, tempFences.value.length - visibleTempFences.value.length))
const canToggleTempFences = computed(() => tempFences.value.length > defaultFenceCount.value)
const empty = computed(() => !fixedAreas.value.length && !tempFences.value.length && !rows.value.length)

interface Row {
  key: string
  title: string
  sensor: string
  icon: unknown
  label: string
  detail: string
  tone: 'on' | 'off' | 'unknown'
}

const rows = computed<Row[]>(() => zones.value.map((z) => {
  const isA = z.code === 'LOADING-A'
  const icon = isA ? UserFilled : Van
  if (!z.online) {
    return { key: z.code, title: z.name, sensor: z.sensorType, icon,
      label: '未接入', detail: '尚未收到设备上报', tone: 'unknown' as const }
  }
  if (isA) {
    const working = z.personnelWorking === true
    return { key: z.code, title: z.name, sensor: z.sensorType, icon,
      label: z.personnelWorking === null ? '状态未知' : working ? '作业中' : '空闲',
      detail: z.signal,
      tone: z.personnelWorking === null ? 'unknown' as const : working ? 'on' as const : 'off' as const }
  }
  const present = z.vehiclePresent === true
  const distance = z.distanceMm === null ? '' : ` · ${(z.distanceMm / 1000).toFixed(1)}m`
  return { key: z.code, title: z.name, sensor: z.sensorType, icon,
    label: z.vehiclePresent === null ? '状态未知' : present ? '有车' : '无车',
    detail: `${z.signal}${distance}`,
    tone: z.vehiclePresent === null ? 'unknown' as const : present ? 'on' as const : 'off' as const }
}))
</script>

<template>
  <article class="dashboard-card loading-area-card">
    <header class="dashboard-card__header">
      <div>
        <span>LOADING AREA</span>
        <h2>装卸区状态</h2>
        <p>实时在场：固定区域按人员坐标归区 · 已生效临时围栏按多边形判定</p>
      </div>
      <div v-if="fixedAreas.length || tempFences.length" class="loading-area-summary">
        <span v-if="fixedAreas.length">作业区 <b>{{ fixedAreas.length }}</b></span>
        <span v-if="tempFences.length">围栏 <b>{{ activeTempFences.length }}</b>/{{ tempFences.length }} 有人</span>
      </div>
    </header>

    <div class="loading-area-body">
      <ul class="loading-area-list loading-area-grid">
        <li v-for="area in fixedAreas" :key="area.code" :data-tone="area.personCount > 0 ? 'on' : 'off'">
          <RouterLink class="loading-area-link" :to="{ path: '/people', query: { area: area.name } }" :title="`查看 ${area.name} 人员定位`">
            <span class="loading-area-icon"><el-icon><UserFilled /></el-icon></span>
            <div class="loading-area-main">
              <b>{{ area.name }}</b>
              <small>{{ area.personCount > 0 ? '人员在场' : '当前无人' }}</small>
            </div>
            <em>{{ area.personCount > 0 ? `${area.personCount} 人` : '无人' }}</em>
          </RouterLink>
        </li>
        <li v-if="empty" class="loading-area-empty">暂无区域数据</li>
      </ul>

      <div v-if="tempFences.length" class="loading-area-fence-section">
        <div class="loading-area-fence-head">
          <div class="loading-area-fence-title">
            <el-icon><Flag /></el-icon>
            <span>临时围栏 · 已生效</span>
            <small class="loading-area-fence-stats">
              共 {{ tempFences.length }} 处 · 有人 {{ activeTempFences.length }} · 无人 {{ idleTempFenceCount }}
            </small>
          </div>
          <button
            v-if="canToggleTempFences"
            type="button"
            class="loading-area-toggle-btn"
            :aria-expanded="fencesExpanded"
            @click="fencesExpanded = !fencesExpanded"
          >
            {{ fencesExpanded ? '收起无人围栏 ▴' : `展开其余 ${hiddenTempFenceCount} 处无人围栏 ▾` }}
          </button>
        </div>
        <ul class="loading-area-list loading-area-list--fence loading-area-grid">
          <li
            v-for="fence in visibleTempFences"
            :key="fence.code"
            :data-tone="fence.personCount > 0 || fence.bufferCount > 0 ? 'on' : 'off'"
          >
            <RouterLink class="loading-area-link" :to="fence.fenceId ? { path: '/fences', query: { fence: fence.fenceId } } : '/fences'">
              <span class="loading-area-icon"><el-icon><Flag /></el-icon></span>
              <div class="loading-area-main">
                <b :title="fence.name">{{ fence.name }}</b>
                <small>
                  {{ fence.bufferCount > 0 ? `隔离带 ${fence.bufferCount} 人` : '核心区内' }}
                </small>
              </div>
              <em>{{ fence.personCount > 0 ? `${fence.personCount} 人` : '无人' }}</em>
            </RouterLink>
          </li>
        </ul>
      </div>

      <div v-if="rows.length" class="loading-area-device-section">
        <div class="loading-area-device-title">设备上报</div>
        <ul class="loading-area-list loading-area-list--device">
          <li v-for="row in rows" :key="row.key" :data-tone="row.tone">
            <div class="loading-area-main">
              <b>{{ row.title }}</b>
              <small>{{ row.sensor }} · {{ row.detail }}</small>
            </div>
            <em>{{ row.label }}</em>
          </li>
        </ul>
      </div>
    </div>
  </article>
</template>

<style scoped>
.loading-area-summary {
  display: flex;
  align-items: center;
  gap: 12px;
  font-size: 12px;
  color: var(--color-text-tertiary);
  white-space: nowrap;
}
.loading-area-summary b {
  color: var(--app-text-title);
  font-variant-numeric: tabular-nums;
}
.loading-area-body {
  padding: 12px 16px 14px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.loading-area-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: 8px;
}
.loading-area-grid {
  grid-template-columns: repeat(4, minmax(0, 1fr));
}
.loading-area-list--device {
  grid-template-columns: repeat(auto-fit, minmax(260px, 1fr));
}
.loading-area-list li {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 11px;
  border-radius: 9px;
  border: 1px solid #eef2f7;
  background: #f8fafc;
  transition: border-color .16s ease, background-color .16s ease;
}
.loading-area-list li[data-tone='on'] {
  border-color: rgb(103 194 58 / 22%);
  background: rgb(240 249 235 / 55%);
}
.loading-area-list li:hover {
  border-color: #c6e2ff;
  background: #f5faff;
}
.loading-area-link {
  display: flex;
  align-items: center;
  gap: 10px;
  flex: 1;
  min-width: 0;
  color: inherit;
  text-decoration: none;
}
.loading-area-link:hover b { color: var(--color-primary); }
.loading-area-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  flex: none;
  border-radius: 8px;
  background: rgb(148 163 184 / 15%);
  color: var(--app-text-regular);
  font-size: 15px;
}
.loading-area-list li[data-tone='on'] .loading-area-icon {
  background: rgb(103 194 58 / 16%);
  color: #3d8b1c;
}
.loading-area-main {
  display: flex;
  flex-direction: column;
  gap: 1px;
  flex: 1;
  min-width: 0;
}
.loading-area-main b {
  font-size: 13px;
  font-weight: 650;
  color: var(--app-text-title);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.loading-area-main small {
  font-size: 11.5px;
  color: var(--color-text-tertiary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.loading-area-list em {
  flex: none;
  font-style: normal;
  font-size: 12px;
  font-weight: 650;
  font-variant-numeric: tabular-nums;
  padding: 2px 9px;
  border-radius: 999px;
  white-space: nowrap;
}
.loading-area-list li[data-tone='on'] em { color: #0f9d58; background: rgb(15 157 88 / 13%); }
.loading-area-list li[data-tone='off'] em { color: #64748b; background: rgb(100 116 139 / 11%); }
.loading-area-list li[data-tone='unknown'] em { color: #b45309; background: rgb(180 83 9 / 12%); }
.loading-area-empty {
  grid-column: 1 / -1;
  justify-content: center;
  opacity: .65;
  font-size: 13px;
}
.loading-area-fence-section {
  padding-top: 10px;
  border-top: 1px solid #ebeef5;
}
.loading-area-fence-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 8px;
  flex-wrap: wrap;
}
.loading-area-fence-title,
.loading-area-device-title {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12.5px;
  font-weight: 650;
  color: var(--app-text-regular);
}
.loading-area-fence-stats {
  font-size: 11.5px;
  font-weight: 500;
  color: var(--color-text-tertiary);
  font-variant-numeric: tabular-nums;
}
.loading-area-toggle-btn {
  height: 26px;
  padding: 0 10px;
  border: 1px solid #d9ecff;
  border-radius: 999px;
  background: #f3f9ff;
  color: var(--color-primary);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  transition: background-color .16s ease, border-color .16s ease;
}
.loading-area-toggle-btn:hover {
  border-color: var(--color-primary);
  background: #ecf5ff;
}
.loading-area-device-section {
  padding-top: 10px;
  border-top: 1px solid #ebeef5;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

@media (max-width: 1480px) {
  .loading-area-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}
@media (max-width: 1024px) {
  .loading-area-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 640px) {
  .loading-area-grid { grid-template-columns: 1fr; }
}
</style>
