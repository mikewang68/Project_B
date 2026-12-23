<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { buildTrackReview } from '@/components/personnel/trackReview'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus/es'
import { Search, Timer } from '@element-plus/icons-vue'
import SafetyMapCanvas from '@/components/shared/SafetyMapCanvas.vue'
import { useMapPositions } from '@/composables/useMapPositions'
import { isMapPoint } from '@/adapters/overview'
import PersonnelList from '@/components/personnel/PersonnelList.vue'
import PersonnelDetailDrawer from '@/components/personnel/PersonnelDetailDrawer.vue'
import TrackPlayback from '@/components/personnel/TrackPlayback.vue'
import type { PersonnelRecord, TrackPoint, UwbStationHealth } from '@/types/personnel'
import type { PersonnelPoint } from '@/types/overview'
import type { FenceRecord } from '@/types/fence'

const router = useRouter()
const route = useRoute()
import { personnelApi } from '@/api/personnel'
import { fenceApi } from '@/api/fences'
import { isDomainLiveEvent, sharedLiveSocket } from '@/api/live'

let pendingPersonId = typeof route?.query?.person === 'string' ? route.query.person.trim() : ''
const initialArea = typeof route?.query?.area === 'string' ? route.query.area.trim() : ''
const query = ref(''), team = ref(''), area = ref(initialArea), state = ref(''), bracelet = ref(''), onlyAbnormal = ref(false)
const selectedId = ref(pendingPersonId || 'P-ZHAO'), drawerOpen = ref(false), reviewing = ref(false)
const map = ref<InstanceType<typeof SafetyMapCanvas> | null>(null)
function locatePerson() {
  drawerOpen.value = false
  map.value?.locate()
}
const playing = shallowRef(false), trackIndex = shallowRef(0), speed = shallowRef(1)
const people = ref<PersonnelRecord[]>([])
const fences = shallowRef<FenceRecord[]>([])
const track = shallowRef<TrackPoint[]>([])
const trackOpen = computed(() => track.value.length > 0)
const trackReview = computed(() => buildTrackReview(track.value, trackOpen.value ? fences.value : []))
const reviewTrack = computed<TrackPoint[]>(() => trackReview.value.frames.map(frame => ({
  ...frame.point,
  time: frame.time,
})))
const playbackPerson = shallowRef<PersonnelPoint>()
const backendStats = ref({ online: 0, abnormal: 0, bandOffline: 0, lowBattery: 0 })
const refreshInterval = ref(1000)
const uwbHealth = ref<UwbStationHealth | null>(null)
let uwbTimer: ReturnType<typeof setInterval> | undefined
let uwbInFlight = false
let disposed = false
let timer: ReturnType<typeof setInterval> | undefined
let reloadTimer: ReturnType<typeof setTimeout> | undefined
let livePollTimer: ReturnType<typeof setInterval> | undefined
let disposeLive: (() => void) | undefined

const dataAvailable = ref(false)
const filteredPeople = useMapPositions(() => people.value)
const selectedPerson = computed(() => filteredPeople.value.find((person) => person.id === selectedId.value))
const activeFrame = computed(() => trackReview.value.frames[trackIndex.value])
const mapPeople = computed<PersonnelPoint[]>(() => {
  const current = filteredPeople.value.filter(isMapPoint)
  const person = selectedPerson.value ?? playbackPerson.value
  const point = activeFrame.value?.point
  if (!person || !point) return current
  // 回放时实时筛选或坐标缺失不应抹掉历史图标。统计与详情仍使用实时列表。
  return [...current.filter(p => p.id !== person.id), { ...person, x: point.x, y: point.y }]
})
const stats = computed(() => [
  { label: '在线人员', value: backendStats.value.online, tone: 'primary' },
  { label: '异常人员', value: backendStats.value.abnormal, tone: 'warning' },
  { label: '手环离线', value: backendStats.value.bandOffline, tone: 'muted' },
  { label: '低电量', value: backendStats.value.lowBattery, tone: 'warning' },
  { label: 'UWB 基站', value: uwbHealth.value
    ? `${uwbHealth.value.summary.online}/${uwbHealth.value.summary.total}` : '—', tone: 'primary' },
])

async function loadUwbStations(): Promise<void> {
  if (uwbInFlight || disposed) return
  uwbInFlight = true
  try {
    const result = await personnelApi.uwbStations()
    if (!disposed) uwbHealth.value = result
  } catch {
    if (!disposed) uwbHealth.value = null
  } finally {
    uwbInFlight = false
  }
}

let inFlight = false
let pendingReload = false
async function loadList(): Promise<void> {
  if (inFlight) {
    pendingReload = true
    return
  }
  inFlight = true
  try {
    const res = await personnelApi.list({
      keyword: query.value, team: team.value, area: area.value, state: state.value,
      bracelet: bracelet.value, onlyAbnormal: onlyAbnormal.value || undefined,
    })
    people.value = res.list
    dataAvailable.value = true
    backendStats.value = res.stats
  } catch (err) {
    dataAvailable.value = false
    ElMessage.error(err instanceof Error ? err.message : '人员数据加载失败')
  } finally {
    inFlight = false
    if (pendingReload) {
      pendingReload = false
      void loadList()
    }
  }
}

async function loadFences(): Promise<void> {
  try {
    fences.value = (await fenceApi.list()).filter((f) => f.status !== '已停用')
  } catch {
    // 复查-E：留痕便于排障
    fences.value = []
  }
}

async function loadConfig(): Promise<void> {
  try {
    const cfg = await personnelApi.getConfig()
    if (cfg?.refreshIntervalMs) {
      refreshInterval.value = cfg.refreshIntervalMs
      restartLiveTimer()
    }
  } catch {
    // 保持默认 1000ms
  }
}

async function onRefreshIntervalChange(val: number): Promise<void> {
  try {
    const updated = await personnelApi.updateConfig({ refreshIntervalMs: val })
    refreshInterval.value = updated.refreshIntervalMs
    restartLiveTimer()
    ElMessage.success(`人员定位刷新频率已更新为 ${val >= 1000 ? (val / 1000).toFixed(1) + ' 秒/次' : val + 'ms/次'}`)
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '更新刷新频率失败')
  }
}

function restartLiveTimer(): void {
  if (livePollTimer) clearInterval(livePollTimer)
  if (refreshInterval.value > 0) {
    livePollTimer = setInterval(() => {
      void loadList()
    }, refreshInterval.value)
  }
}

/** 筛选变化后请求后端（轻量防抖，避免输入时逐字请求） */
function scheduleReload(): void {
  if (reloadTimer) clearTimeout(reloadTimer)
  reloadTimer = setTimeout(loadList, 220)
}
;[query, team, area, state, bracelet, onlyAbnormal].forEach((r) => watch(r, scheduleReload))

let playbackRequest = 0
function selectPerson(person: PersonnelPoint, mapOnly = false): void {
  if (selectedId.value !== person.id) exitPlayback()
  selectedId.value = person.id
  drawerOpen.value = !mapOnly
}
function play(): void {
  if (trackReview.value.frames.length < 2) return
  if (trackIndex.value === trackReview.value.frames.length - 1) trackIndex.value = 0
  playing.value = true
}
function pause(): void { playing.value = false }
function setSpeed(value: number): void { speed.value = value }
async function startPlayback(minutes = 30): Promise<void> {
  drawerOpen.value = false
  exitPlayback()
  const request = playbackRequest
  const person = selectedPerson.value
  const points = await personnelApi.track(selectedId.value, minutes).catch(() => null)
  if (disposed || request !== playbackRequest) return
  if (!points) {
    ElMessage.error('历史轨迹加载失败，请重试')
    return
  }
  if (!points.length) {
    ElMessage.info('暂无历史轨迹：请等待定位数据积累后重试')
    return
  }
  playbackPerson.value = person
  track.value = points
  play()
}
async function seek(index: number, focus = false): Promise<void> {
  if (!trackReview.value.frames[index]) return
  playing.value = false
  trackIndex.value = index
  if (!focus) return
  const request = playbackRequest
  await nextTick()
  if (!disposed && request === playbackRequest) map.value?.locate()
}
function exitPlayback(): void {
  playbackRequest++
  track.value = []
  playbackPerson.value = undefined
  playing.value = false
  trackIndex.value = 0
}

async function remind(): Promise<void> {
  if (!selectedId.value) return
  try {
    const res = await personnelApi.remind(selectedId.value)
    ElMessage.success(res.message)
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '提醒发送失败')
  }
}

async function reviewZoneRisk(): Promise<void> {
  if (!selectedId.value || reviewing.value) return
  reviewing.value = true
  try {
    const res = await personnelApi.reviewZoneRisk(selectedId.value)
    const closed = res.closedAlertIds?.length ?? 0
    ElMessage.success(closed > 0 ? `已复核解除，并同步关闭 ${closed} 条关联告警` : '已复核解除，状态恢复正常')
    void loadList()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '复核解除失败')
  } finally {
    reviewing.value = false
  }
}

function showAlerts(): void {
  if (!selectedId.value) return
  void router.push({ path: '/alarms', query: { keyword: selectedId.value } })
}

function tick(): void {
  const last = trackReview.value.frames.length - 1
  if (trackIndex.value < last) trackIndex.value++
  if (trackIndex.value >= last) playing.value = false
}
watch([playing, speed], () => { if (timer) clearInterval(timer); timer = playing.value ? setInterval(tick, 850 / speed.value) : undefined }, { immediate: true })
watch(trackReview, (review, previous) => {
  // 围栏刷新可能增删交点，按原采样点重新对齐，避免用旧帧号跳到别处。
  const last = previous.frames[trackIndex.value]
  if (!last || !review.frames.length) return
  const exact = review.frames.findIndex(f => f.sample === last.sample && f.point.x === last.point.x && f.point.y === last.point.y)
  trackIndex.value = exact >= 0 ? exact : Math.max(0, review.frames.findIndex(f => f.sample === last.sample))
})

function focusRoutePerson(): void {
  if (!pendingPersonId) return
  const id = pendingPersonId
  pendingPersonId = ''
  if (!people.value.some(person => person.id === id)) return
  selectedId.value = id
  drawerOpen.value = true
  void nextTick(() => map.value?.locate())
}

onMounted(() => {
  void loadUwbStations()
  uwbTimer = setInterval(() => { void loadUwbStations() }, 5000)
  void loadList().then(focusRoutePerson)
  void loadFences()
  void loadConfig()
  sharedLiveSocket.connect()
  disposeLive = sharedLiveSocket.onMessage((raw) => {
    if (!isDomainLiveEvent(raw)) return
    if (['person.config.changed', 'person.config_changed'].includes(String(raw.type))) void loadConfig()
    if (String(raw.type).startsWith('person.') || String(raw.type).startsWith('alert.')) void loadList()
    if (String(raw.type) === 'fence.changed') void loadFences()
  })
})
onBeforeUnmount(() => {
  disposed = true
  if (uwbTimer) clearInterval(uwbTimer)
  if (timer) clearInterval(timer)
  if (reloadTimer) clearTimeout(reloadTimer)
  if (livePollTimer) clearInterval(livePollTimer)
  disposeLive?.()
})
</script>

<template>
  <section class="page-content personnel-page">
    <header class="module-intro header-actions-only">
      <div class="module-stats">
        <div v-for="item in stats" :key="item.label" :data-tone="item.tone">
          <small>{{ item.label }}</small>
          <strong>{{ item.value }}</strong>
        </div>
        <div data-tone="primary">
          <small>刷新周期</small>
          <strong style="font-size: 13px; line-height: 24px;">
            {{ refreshInterval >= 1000 ? (refreshInterval / 1000).toFixed(1) + 's' : refreshInterval + 'ms' }}
          </strong>
        </div>
      </div>
    </header>

    <div v-if="uwbHealth && uwbHealth.stations.length" class="uwb-station-bar dashboard-card">
      <strong>UWB 基站健康</strong>
      <span v-for="station in uwbHealth.stations" :key="station.stationId"
        class="uwb-station-chip"
        :class="{ 'is-offline': !station.online, 'is-warn': station.online && (!station.clockSynced || !station.powerOk) }">
        <b>{{ station.stationId }}</b>
        <span>{{ station.online ? `${station.snrDb} dB` : '离线' }}</span>
      </span>
      <span class="uwb-station-summary">
        {{ uwbHealth.summary.allClockSynced ? '时钟同步' : '时钟异常' }}
        <template v-if="uwbHealth.summary.minSnrDb !== null"> · 最低信噪比 {{ uwbHealth.summary.minSnrDb }} dB</template>
      </span>
    </div>

    <div class="compact-filter-bar dashboard-card">
      <el-input v-model="query" clearable placeholder="搜索人员姓名/工号"><template #prefix><el-icon><Search /></el-icon></template></el-input>
      <el-select v-model="team" clearable placeholder="班组"><el-option v-for="item in ['装卸一班','装卸二班','安全管理','设备保障','外协单位']" :key="item" :label="item" :value="item" /></el-select>
      <el-select v-model="area" clearable placeholder="当前区域"><el-option v-for="item in ['装卸区 A','装卸区 B','龙门吊作业区','翻箱机区','车辆通道']" :key="item" :label="item" :value="item" /></el-select>
      <el-select v-model="state" clearable placeholder="人员状态"><el-option label="正常" value="正常" /><el-option label="异常" value="异常" /></el-select>
      <el-select v-model="bracelet" clearable placeholder="手环状态"><el-option label="在线" value="在线" /><el-option label="低电量" value="低电量" /><el-option label="离线" value="离线" /></el-select>
      <label>仅看异常<el-switch v-model="onlyAbnormal" /></label>
      <div class="refresh-rate-select">
        <el-select
          :model-value="refreshInterval"
          placeholder="刷新频率"
          @update:model-value="onRefreshIntervalChange"
        >
          <template #prefix><el-icon><Timer /></el-icon></template>
          <el-option :value="500" label="刷新率: 500ms (高频 2.0Hz)" />
          <el-option :value="1000" label="刷新率: 1.0s (标准推荐)" />
          <el-option :value="2000" label="刷新率: 2.0s (0.5Hz)" />
          <el-option :value="5000" label="刷新率: 5.0s (节能模式)" />
        </el-select>
      </div>
    </div>

    <div class="personnel-workspace">
      <article class="dashboard-card personnel-map-card">
        <header class="workspace-card-header">
          <div v-if="trackOpen" class="history-heading">
            <span>HISTORY</span><h2>{{ playbackPerson?.name || selectedId }} · 历史轨迹回放</h2>
            <p>仅所选人员的位置随回放变化，其他人员、风险和统计仍取当前数据。</p>
          </div>
          <div v-else><span>LIVE POSITION</span><h2>站场人员分布</h2><p>按当前筛选统计 · 实时上报与台账位置分列</p></div>
          <div class="map-legend"><span><i></i>正常</span><span><i></i>异常</span><span><i></i>危险</span></div>
        </header>
        <div class="personnel-map-stage"><SafetyMapCanvas ref="map" :people="mapPeople" :current-people="filteredPeople" :data-available="dataAvailable" :fences="fences" :selected-person-id="selectedId" :track="reviewTrack" :track-index="trackIndex" :show-equipment="false" @select-person="selectPerson" @clear-selection="exitPlayback(); selectedId = ''; drawerOpen = false" /></div>
        <TrackPlayback v-if="trackOpen" :playing="playing" :index="trackIndex" :review="trackReview" :speed="speed"
          @play="play" @pause="pause" @seek="seek" @jump="seek($event, true)" @speed="setSpeed" @exit="exitPlayback" />
      </article>
      <PersonnelList :people="filteredPeople" :selected-id="selectedId" @select="selectPerson" />
    </div>

    <PersonnelDetailDrawer v-model="drawerOpen" :person="selectedPerson" :fences="fences" :data-available="dataAvailable" :reviewing="reviewing" @locate="locatePerson" @playback="startPlayback" @remind="remind" @review="reviewZoneRisk" @alerts="showAlerts" />
  </section>
</template>

<style scoped>
.uwb-station-bar { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; padding: 12px 16px; margin-bottom: 12px; }
.uwb-station-chip { display: inline-flex; gap: 8px; align-items: center; padding: 5px 10px; border-radius: 6px; background: #edf7f1; color: #277a4d; }
.uwb-station-chip.is-offline { background: #f1f3f5; color: #737b84; }
.uwb-station-chip.is-warn { background: #fff4de; color: #986315; }
.uwb-station-summary { margin-left: auto; color: #667280; font-size: 13px; }
</style>
