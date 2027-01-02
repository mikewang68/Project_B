<script setup lang="ts">
import { computed, shallowRef, useTemplateRef, watch } from 'vue'
import { Close, LocationFilled } from '@element-plus/icons-vue'
import SafetyMapCanvas from '@/components/shared/SafetyMapCanvas.vue'
import MapAreaQuickBar from './MapAreaQuickBar.vue'
import type { EquipmentPoint, MapCollisionPair, PersonnelPoint } from '@/types/overview'
import type { FenceRecord } from '@/types/fence'
import type { MapLocation } from '@/types/mapLocation'

const props = withDefaults(defineProps<{
  people: PersonnelPoint[]
  equipment: EquipmentPoint[]
  collisionPairs?: MapCollisionPair[]
  fences: FenceRecord[]
  liveOverlay?: boolean
  simulatorEnabled?: boolean
  dataAvailable?: boolean
  location?: MapLocation | null
  locationMessage?: string
  focusEquipmentId?: string
  reviewingPersonId?: string
  togglingEquipmentId?: string
}>(), {
  collisionPairs: () => [],
  simulatorEnabled: false,
  dataAvailable: true,
  focusEquipmentId: '',
  reviewingPersonId: '',
  togglingEquipmentId: '',
})

const emit = defineEmits<{
  reviewPerson: [personId: string]
  toggleEquipmentStatus: [equipmentId: string, nextStatus: string]
}>()

const mapCanvas = useTemplateRef<InstanceType<typeof SafetyMapCanvas>>('mapCanvas')
const selectedId = shallowRef<string>()
const selectedEquipmentId = shallowRef<string>()
const selectedFenceId = shallowRef<string>()
const activeAreaCode = shallowRef('')

watch(() => props.location?.key, () => { clearSelection() })

// 设备防碰撞 / 告警详情跳转 /overview?device=ID 时，等地图设备数据到位后自动弹出设备信息卡一次。
let focusedEquipmentApplied = ''
watch([() => props.focusEquipmentId, () => props.equipment], ([id]) => {
  if (!id || id === focusedEquipmentApplied) return
  if (props.equipment.some((item) => item.id === id)) {
    focusedEquipmentApplied = id
    selectedId.value = undefined
    selectedFenceId.value = undefined
    selectedEquipmentId.value = id
  }
}, { immediate: true })

const selectedPerson = computed(() => props.people.find((person) => person.id === selectedId.value))
const selectedEquipment = computed(() => props.equipment.find((item) => item.id === selectedEquipmentId.value))
const selectedFence = computed(() => props.fences.find((item) => item.id === selectedFenceId.value))

const selectedEquipmentPair = computed(() => {
  const id = selectedEquipment.value?.id
  if (!id) return undefined
  return props.collisionPairs.find((pair) => pair.fromId === id || pair.toId === id)
})

const pairedEquipment = computed(() => {
  const pair = selectedEquipmentPair.value
  const currentId = selectedEquipment.value?.id
  if (!pair || !currentId) return undefined
  const partnerId = pair.fromId === currentId ? pair.toId : pair.fromId
  return props.equipment.find((item) => item.id === partnerId)
})

const selectedPairDistanceText = computed(() => {
  const pair = selectedEquipmentPair.value
  if (!pair) return ''
  if (pair.radarDown || pair.distance == null) return `待确认（${pair.radarDown ? '雷达中断' : '无读数'}）`
  return `${pair.distance.toFixed(1)} m（${pair.risk}）`
})

const selectedPairMotionText = computed(() => {
  const pair = selectedEquipmentPair.value
  if (!pair) return ''
  if (pair.radarDown) return '雷达数据中断'
  const parts: string[] = []
  if (pair.direction) parts.push(pair.direction)
  if (pair.relSpeed != null) parts.push(`${Math.abs(pair.relSpeed).toFixed(1)} m/s`)
  if (pair.ttcSeconds != null && pair.state !== 'mitigated') parts.push(`预计碰撞 ${pair.ttcSeconds.toFixed(1)}s (TTC)`)
  return parts.length ? parts.join(' · ') : '实时监测中'
})

const selectedPairTtcTitle = computed(() => {
  const pair = selectedEquipmentPair.value
  if (!pair || pair.radarDown || pair.ttcSeconds == null || pair.state === 'mitigated') return undefined
  return 'TTC（预计碰撞时间）：按当前相对速度持续接近时预计接触的剩余秒数，越小越危险'
})

const selectedPairTrackText = computed(() => {
  const pair = selectedEquipmentPair.value
  if (!pair || pair.radarDown) return ''
  if (pair.collinear === false || pair.mitigationCode === 'PARALLEL_PASS' || (pair.lateralOffset != null && pair.lateralOffset > 2.5)) {
    return pair.lateralOffset != null ? `平行错车（偏距 ${pair.lateralOffset.toFixed(1)}m）` : '平行错车'
  }
  if (pair.lateralOffset != null) return `共线通道（偏距 ${pair.lateralOffset.toFixed(1)}m）`
  return ''
})

const selectedPairHeightText = computed(() => {
  const pair = selectedEquipmentPair.value
  if (!pair || pair.radarDown) return ''
  if (pair.verticalClearance != null) {
    if (pair.mitigationCode === 'HEIGHT_CLEAR' || pair.verticalClearance > 1.5) {
      return pair.hookHeight != null
        ? `高空错层（吊具 ${pair.hookHeight.toFixed(1)}m / 净空 ${pair.verticalClearance.toFixed(1)}m）`
        : `高空错层（净空 ${pair.verticalClearance.toFixed(1)}m）`
    }
    return pair.hookHeight != null
      ? `高度干涉（吊具 ${pair.hookHeight.toFixed(1)}m / 车高 ${(pair.vehicleHeight ?? 3.8).toFixed(1)}m）`
      : `同平面作业（净空 ${pair.verticalClearance.toFixed(1)}m）`
  }
  return ''
})

function clearSelection(): void {
  selectedId.value = undefined
  selectedEquipmentId.value = undefined
  selectedFenceId.value = undefined
}
function selectPerson(person: PersonnelPoint): void {
  selectedEquipmentId.value = undefined
  selectedFenceId.value = undefined
  selectedId.value = person.id
}
function selectEquipment(equipment: EquipmentPoint): void {
  selectedId.value = undefined
  selectedFenceId.value = undefined
  selectedEquipmentId.value = equipment.id
}
function selectPair(pair: MapCollisionPair): void {
  const target = props.equipment.find((item) => item.id === pair.fromId)
    ?? props.equipment.find((item) => item.id === pair.toId)
  if (target) selectEquipment(target)
}
function focusPair(pair: MapCollisionPair): void {
  const from = props.equipment.find((item) => item.id === pair.fromId)
  const to = props.equipment.find((item) => item.id === pair.toId)
  if (from && to) {
    mapCanvas.value?.focusPoints([from, to])
  }
  selectPair(pair)
}
function selectFence(fence: FenceRecord): void {
  selectedId.value = undefined
  selectedEquipmentId.value = undefined
  selectedFenceId.value = fence.id
}
function handleSelectArea(code: string): void {
  clearSelection()
  mapCanvas.value?.navigateArea(code)
}
function equipmentTypeLabel(type: EquipmentPoint['type']): string {
  switch (type) {
    case 'crane': return '龙门吊'
    case 'tipper': return '翻箱机'
    case 'vehicle': return '转运车辆'
    case 'camera': return '摄像头'
    default: return '设备'
  }
}
function equipmentStateLabel(state: EquipmentPoint['state']): string {
  if (state === 'danger') return '高风险'
  if (state === 'warning') return '需要关注'
  if (state === 'offline') return '离线'
  return '运行正常'
}
function isEquipmentIdle(status?: string): boolean {
  if (!status) return false
  return /待机|停机|已停止|停止|检修|离线|休眠/.test(status)
}
</script>

<template>
  <article class="dashboard-card safety-map-card">
    <header class="dashboard-card__header">
      <div><span>LIVE SITE SITUATION</span><h2>站场安全态势</h2>
        <p role="status">{{ locationMessage || (liveOverlay ? '人员、设备防碰撞与电子围栏实时概览（点击重点作业区或设备连线可下钻）' : '人员、设备与电子围栏运行概览') }}</p>
      </div>
      <div class="map-header-actions">
        <div class="map-legend"><span><i></i>正常</span><span><i></i>预警/异常</span><span><i></i>高风险</span></div>
      </div>
    </header>

    <MapAreaQuickBar
      :active-area-code="activeAreaCode"
      :equipment="equipment"
      :people="people"
      :collision-pairs="collisionPairs"
      @select-area="handleSelectArea"
      @focus-pair="focusPair"
    />

    <div class="safety-map" @click="clearSelection">
      <SafetyMapCanvas
        ref="mapCanvas"
        :people="people"
        :current-people="people"
        :data-available="dataAvailable"
        :equipment="equipment"
        :collision-pairs="collisionPairs"
        :fences="fences"
        :selected-person-id="selectedId"
        :selected-equipment-id="selectedEquipmentId"
        :selected-fence-id="selectedFenceId"
        :location="location"
        @select-person="selectPerson"
        @select-equipment="selectEquipment"
        @select-pair="selectPair"
        @select-fence="selectFence"
        @area-change="activeAreaCode = $event"
        @clear-selection="clearSelection"
      >
        <!-- 信息卡放进平面图视口里定位，人员/设备标记挪到哪它就跟到哪 -->
        <template #overlay="{ popupStyle }">
          <Transition name="map-popup">
            <div
              v-if="selectedPerson"
              class="person-popup"
              :class="{ 'is-danger': selectedPerson.state === 'danger' }"
              :style="popupStyle"
              @pointerdown.stop
              @wheel.stop
              @click.stop
            >
              <button type="button" aria-label="关闭人员信息" @click="clearSelection"><el-icon><Close /></el-icon></button>
              <div class="person-popup__title"><span><el-icon><LocationFilled /></el-icon></span><div><b>{{ selectedPerson.name }}</b><small>{{ selectedPerson.team }}</small></div></div>
              <dl>
                <div><dt>状态</dt><dd><i></i>{{ selectedPerson.status }}</dd></div>
                <div><dt>手环电量</dt><dd>{{ selectedPerson.battery }}%</dd></div>
                <div><dt>当前位置</dt><dd>{{ selectedPerson.area }}</dd></div>
                <div><dt>风险状态</dt><dd :data-risk="selectedPerson.state">{{ selectedPerson.zoneStatusLabel || selectedPerson.risk }}</dd></div>
                <div v-if="selectedPerson.zoneFence"><dt>关联围栏</dt><dd>{{ selectedPerson.zoneFence }}</dd></div>
              </dl>
              <button
                v-if="selectedPerson.zoneStatus === 'PENDING_REVIEW' || selectedPerson.zoneStatus === 'BUFFER_RECOVERING'"
                v-permission="{permission:'safety:person:detail:execute',menu:'SCS:people',action:'CONFIRM'}"
                type="button"
                class="popup-review-btn"
                :disabled="reviewingPersonId === selectedPerson.id"
                @click="emit('reviewPerson', selectedPerson.id)"
              >{{ reviewingPersonId === selectedPerson.id ? '复核中...' : '复核解除' }}</button>
              <p
                v-else-if="selectedPerson.zoneStatus === 'IN_DANGER' || selectedPerson.zoneStatus === 'IN_BUFFER'"
                class="popup-zone-hint"
              >需离开{{ selectedPerson.zoneStatus === 'IN_DANGER' ? '危险区' : '缓冲区' }}后才可复核解除</p>
              <div class="popup-links">
                <RouterLink :to="{ path: '/people', query: { person: selectedPerson.id } }" @click="clearSelection">人员定位</RouterLink>
                <RouterLink :to="{ path: '/alarms', query: { keyword: selectedPerson.id } }" @click="clearSelection">相关告警</RouterLink>
              </div>
            </div>
          </Transition>
          <Transition name="map-popup">
            <div
              v-if="!selectedPerson && selectedEquipment"
              class="person-popup equipment-popup"
              :class="{ 'is-danger': selectedEquipment.state === 'danger' }"
              :style="popupStyle"
              @pointerdown.stop
              @wheel.stop
              @click.stop
            >
              <button type="button" aria-label="关闭设备信息" @click="clearSelection"><el-icon><Close /></el-icon></button>
              <div class="person-popup__title"><span><el-icon><LocationFilled /></el-icon></span><div><b>{{ selectedEquipment.name }}</b><small>{{ selectedEquipment.id }} · {{ equipmentTypeLabel(selectedEquipment.type) }}</small></div></div>
              <dl>
                <div><dt>作业状态</dt><dd>{{ selectedEquipment.status || equipmentStateLabel(selectedEquipment.state) }}</dd></div>
                <div v-if="selectedEquipment.status"><dt>风险等级</dt><dd :data-risk="selectedEquipment.state">{{ equipmentStateLabel(selectedEquipment.state) }}</dd></div>
                <template v-if="selectedEquipmentPair">
                  <div><dt>配对设备</dt><dd>{{ pairedEquipment?.name ?? (selectedEquipmentPair.fromId === selectedEquipment.id ? selectedEquipmentPair.toId : selectedEquipmentPair.fromId) }}</dd></div>
                  <div><dt>实时间距</dt><dd :data-risk="selectedEquipmentPair.state === 'uncertain' ? 'warning' : selectedEquipmentPair.state === 'mitigated' ? 'normal' : selectedEquipmentPair.state">{{ selectedPairDistanceText }}</dd></div>
                  <div v-if="selectedPairTrackText"><dt>轨迹关系</dt><dd>{{ selectedPairTrackText }}</dd></div>
                  <div v-if="selectedPairHeightText"><dt>高度净空</dt><dd>{{ selectedPairHeightText }}</dd></div>
                  <div><dt>运动态势</dt><dd :title="selectedPairTtcTitle">{{ selectedPairMotionText }}</dd></div>
                </template>
                <div v-else><dt>风险来源</dt><dd>{{ selectedEquipment.liveOverlay ? '实时告警联动' : '当前无未关闭告警' }}</dd></div>
              </dl>
              <div
                v-if="simulatorEnabled"
                v-permission="{permission:'safety:module:collision:execute',menu:'SCS:devices',action:'CONFIRM'}"
                class="popup-sim-actions"
              >
                <button
                  type="button"
                  class="popup-review-btn popup-toggle-btn"
                  :class="{ 'is-idle': isEquipmentIdle(selectedEquipment.status) }"
                  :disabled="togglingEquipmentId === selectedEquipment.id"
                  @click="emit('toggleEquipmentStatus', selectedEquipment.id, isEquipmentIdle(selectedEquipment.status) ? '作业中' : '待机')"
                >{{ togglingEquipmentId === selectedEquipment.id ? '切换中...' : (isEquipmentIdle(selectedEquipment.status) ? '模拟状态标记：作业中（仅演示）' : '模拟状态标记：待机（仅演示）') }}</button>
                <button
                  type="button"
                  class="popup-review-btn popup-toggle-btn"
                  :disabled="togglingEquipmentId === selectedEquipment.id"
                  @click="emit('toggleEquipmentStatus', selectedEquipment.id, 'auto')"
                >恢复自动采信</button>
              </div>
              <div class="popup-links">
                <RouterLink :to="{ path: '/devices', query: { device: selectedEquipment.id } }" @click="clearSelection">设备防碰撞</RouterLink>
                <RouterLink :to="{ path: '/alarms', query: { keyword: selectedEquipment.id } }" @click="clearSelection">相关告警</RouterLink>
              </div>
            </div>
          </Transition>
          <Transition name="map-popup">
            <div
              v-if="!selectedPerson && !selectedEquipment && selectedFence"
              class="person-popup fence-popup"
              :style="popupStyle"
              @pointerdown.stop
              @wheel.stop
              @click.stop
            >
              <button type="button" aria-label="关闭围栏信息" @click="clearSelection"><el-icon><Close /></el-icon></button>
              <div class="person-popup__title"><span><el-icon><LocationFilled /></el-icon></span><div><b>{{ selectedFence.name }}</b><small>{{ selectedFence.id }} · {{ selectedFence.kind }}</small></div></div>
              <dl>
                <div><dt>状态</dt><dd>{{ selectedFence.status }}</dd></div>
                <div><dt>所属区域</dt><dd>{{ selectedFence.area }}</dd></div>
                <div><dt>外围隔离带</dt><dd>{{ selectedFence.bufferDistance == null ? '未设置' : `${selectedFence.bufferDistance} 米` }}</dd></div>
                <div><dt>告警联动</dt><dd>{{ selectedFence.status === '已生效' ? '生效中' : '未生效' }}</dd></div>
                <template v-if="selectedFence.kind === '设备区域'">
                  <div><dt>联动状态</dt><dd :data-risk="selectedFence.dynamicActive ? 'danger' : 'normal'">{{ selectedFence.dynamicActive ? '运行中 · 禁入' : '待机 · 允许进入' }}</dd></div>
                  <div v-if="selectedFence.activeReason"><dt>触发原因</dt><dd>{{ selectedFence.activeReason }}</dd></div>
                  <div><dt>关联设备</dt><dd>{{ selectedFence.linkedDeviceIds?.length ? selectedFence.linkedDeviceIds.join('、') : '未绑定（仅空间检测）' }}</dd></div>
                </template>
              </dl>
              <div class="popup-links">
                <RouterLink :to="{ path: '/fences', query: { fence: selectedFence.id } }" @click="clearSelection">电子围栏详情</RouterLink>
                <RouterLink :to="{ path: '/alarms', query: { keyword: selectedFence.id } }" @click="clearSelection">相关告警</RouterLink>
              </div>
            </div>
          </Transition>
        </template>
      </SafetyMapCanvas>
    </div>
  </article>
</template>
