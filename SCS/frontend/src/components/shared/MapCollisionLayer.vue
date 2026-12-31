<script setup lang="ts">
import { computed } from 'vue'
import { toPlanView } from '@/adapters/sitePlan'
import { sitePlan } from '@/generated/sitePlan'
import type { EquipmentPoint, MapCollisionPair } from '@/types/overview'

const props = withDefaults(defineProps<{
  pairs: MapCollisionPair[]
  equipment: EquipmentPoint[]
  selectedEquipmentId?: string
  activeAreaCode?: string
  zoom?: number
  is25d?: boolean
  alwaysShowSafe?: boolean
}>(), {
  selectedEquipmentId: '',
  activeAreaCode: '',
  zoom: 1,
  is25d: false,
  alwaysShowSafe: false,
})

const emit = defineEmits<{ selectPair: [pair: MapCollisionPair] }>()

interface RenderedPair {
  pair: MapCollisionPair
  from: EquipmentPoint
  to: EquipmentPoint
  x1: number
  y1: number
  x2: number
  y2: number
  midX: number
  midY: number
  emphasis: 'high' | 'subtle'
  label: string
  ariaLabel: string
}

const equipmentById = computed(() => new Map(props.equipment.map((item) => [item.id, item])))

const focused = computed(() => props.alwaysShowSafe || !!props.activeAreaCode || props.zoom > 1.25)

const renderedPairs = computed<RenderedPair[]>(() => {
  const result: RenderedPair[] = []
  for (const pair of props.pairs) {
    const from = equipmentById.value.get(pair.fromId)
    const to = equipmentById.value.get(pair.toId)
    if (!from || !to) continue

    const isMitigated = pair.state === 'mitigated'
    const isRisky = !isMitigated && (pair.state !== 'normal' || pair.radarDown)
    const isSelected = props.selectedEquipmentId === pair.fromId || props.selectedEquipmentId === pair.toId

    // 安全状态：全厂总览下默认隐藏；高空错层/平行错车常显淡蓝色虚线；风险状态始终高亮。
    if (!isRisky && !isMitigated && !isSelected && !focused.value) continue

    const [x1, y1] = toPlanView(from.x, from.y)
    const [x2, y2] = toPlanView(to.x, to.y)
    const distanceText = pair.radarDown || pair.distance == null ? '待确认' : `${pair.distance.toFixed(1)}m`
    const emphasis: 'high' | 'subtle' = (isRisky || isSelected || props.alwaysShowSafe) ? 'high' : 'subtle'
    const label = isMitigated
      ? `${distanceText} · ${pair.mitigationLabel || pair.risk}`
      : isRisky
        ? `${distanceText} · ${pair.risk}`
        : isSelected || props.alwaysShowSafe
          ? `${distanceText} · 安全`
          : distanceText
    result.push({
      pair,
      from,
      to,
      x1,
      y1,
      x2,
      y2,
      midX: (from.x + to.x) / 2,
      midY: (from.y + to.y) / 2,
      emphasis,
      label,
      ariaLabel: `${from.name} 与 ${to.name} 防碰撞间距 ${distanceText}，状态 ${pair.mitigationLabel || pair.risk}`,
    })
  }
  return result
})
interface ElevationPair {
  id: string
  craneX: number
  craneY: number
  hookTopY: number
  hookPctX: number
  hookPctY: number
  vehX: number
  vehY: number
  vehTopY: number
  hookHeight: number
  vehicleHeight: number
  clearance?: number | undefined
  state: 'clear' | 'risk'
  badge: string
}

const ELEV_M_TO_DZ = 0.24

const elevationPairs = computed<ElevationPair[]>(() => {
  if (!props.is25d) return []
  const list: ElevationPair[] = []
  for (const item of renderedPairs.value) {
    const { pair, from, to } = item
    if (pair.radarDown || pair.hookHeight == null) continue
    const crane = from.type === 'crane' ? from : (to.type === 'crane' ? to : undefined)
    const veh = crane === from ? to : from
    if (!crane || !veh) continue
    const [craneX, craneY] = toPlanView(crane.x, crane.y)
    const [vehX, vehY] = toPlanView(veh.x, veh.y)
    const hookZ = pair.hookHeight * ELEV_M_TO_DZ
    const vehH = pair.vehicleHeight ?? 3.8
    const vehZ = vehH * ELEV_M_TO_DZ
    const hookTopY = craneY - hookZ
    const vehTopY = vehY - vehZ
    const isClear = pair.mitigationCode === 'HEIGHT_CLEAR' || (pair.verticalClearance != null && pair.verticalClearance > 1.5)
    const clearanceText = pair.verticalClearance != null
      ? (isClear ? `净空 +${pair.verticalClearance.toFixed(1)}m` : `净空 ${pair.verticalClearance.toFixed(1)}m`)
      : ''
    list.push({
      id: pair.id,
      craneX,
      craneY,
      hookTopY,
      hookPctX: crane.x,
      hookPctY: Math.max(2, crane.y - (hookZ / sitePlan.viewHeight) * 100),
      vehX,
      vehY,
      vehTopY,
      hookHeight: pair.hookHeight,
      vehicleHeight: vehH,
      clearance: pair.verticalClearance,
      state: isClear ? 'clear' : 'risk',
      badge: clearanceText ? `吊具 ${pair.hookHeight.toFixed(1)}m · ${clearanceText}` : `吊具 ${pair.hookHeight.toFixed(1)}m`,
    })
  }
  return list
})
</script>

<template>
  <svg
    v-if="renderedPairs.length"
    class="map-collision-vector"
    :viewBox="`0 0 100 ${sitePlan.viewHeight}`"
    aria-hidden="true"
  >
    <g
      v-for="item in renderedPairs"
      :key="item.pair.id"
      class="collision-pair-group"
      :data-state="item.pair.state"
      :data-emphasis="item.emphasis"
    >
      <!-- 预警/严重或局部聚焦时，在设备中心绘制半透明防护包络圈（高空错层/平行错车不绘制警示圈） -->
      <template v-if="item.emphasis === 'high' && item.pair.state !== 'mitigated'">
        <circle class="collision-pair-halo" :cx="item.x1" :cy="item.y1" :r="zoom >= 2 ? 1.15 : 1.55" vector-effect="non-scaling-stroke" />
        <circle class="collision-pair-halo" :cx="item.x2" :cy="item.y2" :r="zoom >= 2 ? 1.15 : 1.55" vector-effect="non-scaling-stroke" />
      </template>
      <line
        v-if="item.pair.state === 'danger'"
        class="collision-pair-glow"
        :x1="item.x1"
        :y1="item.y1"
        :x2="item.x2"
        :y2="item.y2"
        vector-effect="non-scaling-stroke"
      />
      <line
        class="collision-pair-line"
        :x1="item.x1"
        :y1="item.y1"
        :x2="item.x2"
        :y2="item.y2"
        vector-effect="non-scaling-stroke"
      />
    </g>

    <!-- 2.5D 高度差立体标尺：把龙门吊吊具与车辆顶部抬升到对应高度，直观展示高空错层 vs 高度干涉 -->
    <g
      v-for="ev in elevationPairs"
      :key="`elev-${ev.id}`"
      class="collision-elev-group"
      :data-elev-state="ev.state"
    >
      <line class="collision-elev-pole" :x1="ev.craneX" :y1="ev.craneY" :x2="ev.craneX" :y2="ev.hookTopY" vector-effect="non-scaling-stroke" />
      <line class="collision-elev-pole is-veh" :x1="ev.vehX" :y1="ev.vehY" :x2="ev.vehX" :y2="ev.vehTopY" vector-effect="non-scaling-stroke" />
      <line class="collision-elev-beam" :x1="ev.craneX" :y1="ev.hookTopY" :x2="ev.vehX" :y2="ev.vehTopY" vector-effect="non-scaling-stroke" />
      <rect class="collision-elev-hook" :x="ev.craneX - 0.34" :y="ev.hookTopY - 0.24" width="0.68" height="0.48" rx="0.1" />
      <circle class="collision-elev-veh-cap" :cx="ev.vehX" :cy="ev.vehTopY" r="0.22" />
    </g>
  </svg>

  <span
    v-for="ev in elevationPairs"
    :key="`elev-badge-${ev.id}`"
    class="collision-elev-badge notranslate"
    translate="no"
    :data-elev-state="ev.state"
    :style="{ left: `${ev.hookPctX}%`, top: `${ev.hookPctY}%` }"
  >{{ ev.badge }}</span>

  <button
    v-for="item in renderedPairs"
    :key="`pill-${item.pair.id}`"
    type="button"
    class="collision-distance-pill notranslate"
    translate="no"
    :data-state="item.pair.state"
    :data-emphasis="item.emphasis"
    :style="{ left: `${item.midX}%`, top: `${item.midY}%` }"
    :aria-label="item.ariaLabel"
    @click.stop="emit('selectPair', item.pair)"
  >
    <i aria-hidden="true"></i>
    <span translate="no">{{ item.label }}</span>
  </button>
</template>
