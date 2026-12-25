<script setup lang="ts">
import { computed } from 'vue'
import type { CollisionRisk } from '@/types/collision'

const props = withDefaults(defineProps<{
  distance: number | undefined
  risk: CollisionRisk
  radarDown: boolean
  warningM?: number
  severeM?: number
  urgentM?: number
}>(), {
  warningM: 10,
  severeM: 6,
  urgentM: 3,
})
const maxScaleM = computed(() => Math.max(16, Math.ceil(props.warningM * 1.6)))
const position = computed(() => props.distance === undefined ? undefined : Math.max(2, Math.min(98, (props.distance / maxScaleM.value) * 100)) + '%')
const segments = computed(() => {
  const scale = maxScaleM.value
  const emergencyPct = Math.max(0, Math.min(100, (props.urgentM / scale) * 100))
  const severePct = Math.max(0, Math.min(100 - emergencyPct, ((props.severeM - props.urgentM) / scale) * 100))
  const warningPct = Math.max(0, Math.min(100 - emergencyPct - severePct, ((props.warningM - props.severeM) / scale) * 100))
  const emergency = `${emergencyPct.toFixed(2)}%`
  const severe = `${severePct.toFixed(2)}%`
  const warning = `${warningPct.toFixed(2)}%`
  return {
    emergency,
    severe,
    warning,
    gridTemplateColumns: `${emergency} ${severe} ${warning} 1fr`,
  }
})
function fmt(v: number): string { return Number.isInteger(v) ? `${v}m` : `${v.toFixed(1)}m` }
</script>

<template>
  <div class="distance-indicator" :data-risk="risk">
    <div class="distance-indicator__head"><div><small>距离阈值</small><b>{{ distance === undefined ? '距离待确认' : distance.toFixed(1) + ' m' }}</b></div><span>{{ radarDown ? '传感器降级' : risk }}</span></div>
    <div class="distance-scale">
      <div class="distance-scale__bar"><i class="emergency" :style="{ width: segments.emergency }"></i><i class="severe" :style="{ width: segments.severe }"></i><i class="warning" :style="{ width: segments.warning }"></i><i class="safe"></i><span v-if="distance !== undefined" :style="{ left: position }"><b>{{ distance.toFixed(1) }}m</b></span></div>
      <div class="distance-scale__labels" :style="{ gridTemplateColumns: segments.gridTemplateColumns }"><span>紧急<br><b>&lt; {{ fmt(urgentM) }}</b></span><span>严重<br><b>{{ fmt(urgentM) }}–&lt;{{ fmt(severeM) }}</b></span><span>预警<br><b>{{ fmt(severeM) }}–&lt;{{ fmt(warningM) }}</b></span><span>安全<br><b>≥ {{ fmt(warningM) }}</b></span></div>
    </div>
  </div>
</template>
