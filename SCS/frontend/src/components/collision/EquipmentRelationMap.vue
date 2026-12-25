<script setup lang="ts">
import { computed, nextTick, onMounted, useTemplateRef, watch } from 'vue'
import { Aim, WarningFilled } from '@element-plus/icons-vue'
import SafetyMapCanvas from '@/components/shared/SafetyMapCanvas.vue'
import DistanceIndicator from './DistanceIndicator.vue'
import type { CollisionEquipment, CollisionRisk } from '@/types/collision'
import type { FencePoint, FenceRecord } from '@/types/fence'
import type { CollisionPairState, EquipmentPoint, MapCollisionPair, MarkerState, PersonnelPoint } from '@/types/overview'

const props = withDefaults(defineProps<{
  current: CollisionEquipment
  related: CollisionEquipment
  allDevices?: CollisionEquipment[]
  fences?: FenceRecord[]
  people?: PersonnelPoint[]
  distance: number | undefined
  relSpeed?: number | undefined
  direction: string | undefined
  risk: CollisionRisk
  radarDown: boolean
  mitigationCode?: string | undefined
  mitigationLabel?: string | undefined
  warningM?: number
  severeM?: number
  urgentM?: number
}>(), {
  allDevices: () => [],
  fences: () => [],
  people: () => [],
  relSpeed: undefined,
  mitigationCode: undefined,
  mitigationLabel: undefined,
  warningM: 10,
  severeM: 6,
  urgentM: 3,
})

const emit = defineEmits<{ selectEquipment: [equipment: CollisionEquipment] }>()

const mapCanvas = useTemplateRef<InstanceType<typeof SafetyMapCanvas>>('mapCanvas')

function mapDeviceType(type: CollisionEquipment['type']): EquipmentPoint['type'] {
  if (type === '龙门吊') return 'crane'
  if (type === '翻箱机') return 'tipper'
  return 'vehicle'
}

function pairRiskToMarkerState(risk: CollisionRisk, radarDown: boolean): MarkerState {
  if (radarDown || risk === '待确认' || risk === '预警') return 'warning'
  if (risk === '严重' || risk === '紧急') return 'danger'
  return 'normal'
}

function pairRiskToPairState(risk: CollisionRisk, radarDown: boolean, mitigationCode?: string): CollisionPairState {
  if (radarDown || risk === '待确认') return 'uncertain'
  if (mitigationCode === 'HEIGHT_CLEAR' || mitigationCode === 'PARALLEL_PASS') return 'mitigated'
  if (risk === '严重' || risk === '紧急') return 'danger'
  if (risk === '预警') return 'warning'
  return 'normal'
}

const sourceDevices = computed<CollisionEquipment[]>(() => {
  const byId = new Map<string, CollisionEquipment>()
  for (const item of props.allDevices) byId.set(item.id, item)
  byId.set(props.current.id, props.current)
  byId.set(props.related.id, props.related)
  return [...byId.values()]
})

const mapEquipment = computed<EquipmentPoint[]>(() => {
  const activeState = pairRiskToMarkerState(props.risk, props.radarDown)
  return sourceDevices.value
    .filter((item) => typeof item.x === 'number' && Number.isFinite(item.x) && typeof item.y === 'number' && Number.isFinite(item.y))
    .map((item) => {
      const isPairMember = item.id === props.current.id || item.id === props.related.id
      const state: MarkerState = isPairMember
        ? activeState
        : pairRiskToMarkerState(item.risk, item.radarStatus !== '正常')
      return {
        id: item.id,
        name: item.name,
        type: mapDeviceType(item.type),
        state,
        x: item.x!,
        y: item.y!,
        liveOverlay: state !== 'normal',
      }
    })
})

const activePairs = computed<MapCollisionPair[]>(() => [{
  id: `${props.current.id}:${props.related.id}`,
  fromId: props.current.id,
  toId: props.related.id,
  distance: props.radarDown ? undefined : props.distance,
  relSpeed: props.radarDown ? undefined : props.relSpeed,
  direction: props.direction,
  risk: props.radarDown ? '待确认' : (props.mitigationLabel ?? props.risk),
  state: pairRiskToPairState(props.risk, props.radarDown, props.mitigationCode),
  radarDown: props.radarDown,
  mitigationCode: props.mitigationCode,
  mitigationLabel: props.mitigationLabel,
  live: true,
}])

const focusBounds = computed<FencePoint[]>(() => {
  const cur = mapEquipment.value.find((item) => item.id === props.current.id)
  const rel = mapEquipment.value.find((item) => item.id === props.related.id)
  if (!cur || !rel) return []
  const padX = Math.max(4, Math.abs(cur.x - rel.x) * 0.25)
  const padY = Math.max(5, Math.abs(cur.y - rel.y) * 0.25)
  return [
    { x: Math.max(0, Math.min(cur.x, rel.x) - padX), y: Math.max(0, Math.min(cur.y, rel.y) - padY) },
    { x: Math.min(100, Math.max(cur.x, rel.x) + padX), y: Math.min(100, Math.max(cur.y, rel.y) + padY) },
  ]
})

function focusPair(): void {
  if (!focusBounds.value.length) return
  mapCanvas.value?.focusPoints(focusBounds.value)
}

function handleMapEquipmentSelect(point: EquipmentPoint): void {
  const matched = sourceDevices.value.find((item) => item.id === point.id)
  if (matched) emit('selectEquipment', matched)
}

function handlePairClick(): void {
  emit('selectEquipment', props.current)
}

watch(
  () => `${props.current.id}:${props.related.id}`,
  async () => {
    await nextTick()
    focusPair()
  },
)

onMounted(async () => {
  await nextTick()
  setTimeout(focusPair, 60)
})
</script>

<template>
  <article class="dashboard-card collision-relation-card" :data-risk="risk">
    <header class="workspace-card-header">
      <div>
        <h2>设备空间关系 · CAD 实时平面</h2>
      </div>
      <div class="relation-header-actions">
        <button type="button" class="relation-focus-btn" @click="focusPair">
          <el-icon><Aim /></el-icon>
          <span>聚焦配对</span>
        </button>
        <span class="relation-live" :data-available="distance !== undefined">
          {{ radarDown ? '雷达数据中断' : distance === undefined ? '距离待确认' : '实时测距' }}
        </span>
      </div>
    </header>

    <div class="relation-pair-hud">
      <button
        type="button"
        class="relation-hud-chip is-primary"
        :data-risk="risk"
        @click="emit('selectEquipment', current)"
      >
        <small>当前设备</small>
        <b>{{ current.name }}</b>
        <span>{{ current.id }} · {{ current.speed.toFixed(1) }} m/s · {{ current.status }}</span>
      </button>
      <div class="relation-hud-distance" :data-risk="mitigationLabel ? '缓解' : risk">
        <strong>{{ distance === undefined ? '—' : distance.toFixed(1) }}<small v-if="distance !== undefined">m</small></strong>
        <span>{{ radarDown ? '雷达中断' : (mitigationLabel ?? direction ?? '实时监测') }}</span>
      </div>
      <button
        type="button"
        class="relation-hud-chip"
        :data-risk="risk"
        @click="emit('selectEquipment', related)"
      >
        <small>配对设备</small>
        <b>{{ related.name }}</b>
        <span>{{ related.id }} · {{ related.area }} · {{ related.status }}</span>
      </button>
    </div>

    <div class="equipment-relation-stage equipment-relation-stage--cad" :class="{ 'sensor-degraded': radarDown }">
      <SafetyMapCanvas
        ref="mapCanvas"
        :people="people"
        :current-people="people"
        :equipment="mapEquipment"
        :collision-pairs="activePairs"
        :always-show-safe-pairs="true"
        :highlighted-equipment-ids="[current.id, related.id]"
        :selected-equipment-id="current.id"
        :fences="fences"
        :hide-navigator="true"
        @select-equipment="handleMapEquipmentSelect"
        @select-pair="handlePairClick"
      />

      <div v-if="radarDown" class="relation-sensor-mask">
        <el-icon><WarningFilled /></el-icon>
        <div><b>传感器降级</b><span>无法确认设备间安全距离</span></div>
      </div>
    </div>

    <DistanceIndicator :distance="distance" :risk="risk" :radar-down="radarDown" :warning-m="warningM" :severe-m="severeM" :urgent-m="urgentM" />
  </article>
</template>
