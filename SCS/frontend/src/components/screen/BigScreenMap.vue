<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useMapPositions } from '@/composables/useMapPositions'
import SafetyMapCanvas from '@/components/shared/SafetyMapCanvas.vue'
import type { EquipmentPoint, PersonnelPoint, OverviewMapDto } from '@/types/overview'
import type { FenceRecord } from '@/types/fence'
import type { MobileIncident } from '@/types/incident'
import { overviewApi } from '@/api/overview'
import { mapFences } from '@/adapters/overview'
import { isLiveEvent, sharedLiveSocket } from '@/api/live'
import { missingAlertLocation, resolveAlertLocation } from '@/adapters/alertLocation'
import { createLatestGuard } from '@/composables/useLatestGuard'

const props = defineProps<{ incidents: MobileIncident[]; breachActive: boolean; locateId: string; locateRequest: number }>()
const mapGuard = createLatestGuard()
const mapAvailable = ref(false)

// 基础坐标来自后端 /overview/map（Personnel/Fence/Collision Repository 投影，风险由未关闭 Alert 覆盖）
const mapData = ref<OverviewMapDto>({ baseDemo: true, liveOverlay: true, people: [], equipment: [], fences: [] })

async function loadMap(): Promise<void> {
  const token = mapGuard.next()
  try {
    const data = await overviewApi.getMap()
    if (!mapGuard.isLatest(token)) return
    mapData.value = data
    mapAvailable.value = true
    syncRecoverTimer(data.people ?? [])
  } catch {
    if (mapGuard.isLatest(token)) mapAvailable.value = false
    // 保留上一次数据，避免 WS/网络抖动导致大屏地图空白
  }
}

// 大屏排除 SIM-* 测试人员/设备（回归 fixture），业务台账人员全量显示（用户要求正常人员可见）
const NON_TEST = (id: string) => !id.startsWith('SIM-')
const people = useMapPositions<PersonnelPoint>(
  () => (mapData.value.people ?? []).filter((p) => NON_TEST(p.id)),
)
const onDutyTotal = computed(
  () => (mapData.value.people ?? []).filter((p) => NON_TEST(p.id)).length,
)
const equipment = computed<EquipmentPoint[]>(
  () => (mapData.value.equipment ?? []).filter((e) => NON_TEST(e.id)),
)
const collisionPairs = computed(
  () => (mapData.value.collisionPairs ?? []).filter((pair) => NON_TEST(pair.fromId) && NON_TEST(pair.toId)),
)
const fences = computed<FenceRecord[]>(() => mapFences(mapData.value))
const location = computed(() => {
  const alert = props.incidents.find(i => i.id === props.locateId)
  if (!alert || !props.locateRequest) return null
  return resolveAlertLocation(alert, mapAvailable.value
    ? { people: people.value, equipment: equipment.value, fences: fences.value }
    : { people: [], equipment: [], fences: [] }, props.locateRequest)
})
const activeRisk = computed(() => props.incidents.filter((i) => i.status !== '已关闭' && (i.risk === '严重' || i.risk === '紧急')).length)

let dispose: (() => void) | undefined
let reloadTimer: ReturnType<typeof setTimeout> | undefined
let recoverTimer: ReturnType<typeof setTimeout> | undefined
function syncRecoverTimer(list: PersonnelPoint[]): void {
  if (recoverTimer) {
    clearTimeout(recoverTimer)
    recoverTimer = undefined
  }
  if (list.some((p) => p.zoneStatus === 'BUFFER_RECOVERING')) {
    recoverTimer = setTimeout(() => { recoverTimer = undefined; void loadMap() }, 2000)
  }
}
onMounted(() => {
  void loadMap()
  sharedLiveSocket.connect()
  dispose = sharedLiveSocket.onMessage((raw) => {
    // 人员移动 / 设备变化 / 围栏变更 / 告警变化后，刷新地图投影（轻量防抖）
    if (!isLiveEvent(raw)) return
    if (reloadTimer) return
    reloadTimer = setTimeout(() => { reloadTimer = undefined; void loadMap() }, 260)
  })
})
onBeforeUnmount(() => { dispose?.(); if (reloadTimer) clearTimeout(reloadTimer); if (recoverTimer) clearTimeout(recoverTimer) })
watch(() => props.breachActive, loadMap)
</script>

<template>
  <section class="bs-panel bs-map">
    <div class="bs-panel__head">
      <div><span>SITE SITUATION</span><h2>站场安全态势</h2></div>
      <div class="bs-map__legend">
        <span role="status" v-if="locateRequest && !location">{{ mapAvailable ? missingAlertLocation : '地图数据暂不可用，无法定位该告警。' }}</span>
        <span v-else><i data-tone="normal"></i>{{ mapAvailable ? `地图人员 ${onDutyTotal} 人` : '地图数据暂不可用' }}</span>
        <span><i data-tone="warning"></i>关注</span>
        <span><i data-tone="danger"></i>高风险（脉冲提示）</span>
        <b>活动风险点 {{ activeRisk }}</b>
      </div>
    </div>
    <div class="bs-map__canvas">
      <SafetyMapCanvas theme="dark" :data-available="mapAvailable" :people="people" :current-people="people" :equipment="equipment" :collision-pairs="collisionPairs" :fences="fences" :location="location" />
    </div>
  </section>
</template>

<style lang="scss">
@use '@/styles/map-dark.scss';
</style>
