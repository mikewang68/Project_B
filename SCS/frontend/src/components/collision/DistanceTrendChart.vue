<script setup lang="ts">
import { computed } from 'vue'
import type { CollisionRisk, DistancePoint } from '@/types/collision'

const props = withDefaults(defineProps<{
  points: DistancePoint[]
  risk: CollisionRisk
  warningM?: number
  severeM?: number
  urgentM?: number
}>(), {
  warningM: 10,
  severeM: 6,
  urgentM: 3,
})
const width = 720, height = 178, stagePadTop = 22
const max = computed(() => Math.max(18, Math.ceil(Math.max(props.warningM * 1.8, 18))))
const yTicks = computed(() => [max.value, (max.value * 2) / 3, max.value / 3, 0].map((v) => ({
  value: v,
  label: fmt(Math.round(v * 10) / 10),
  y: height - (v / max.value) * height,
})))
const chartPoints = computed(() => props.points.map((point, index) => ({
  x: props.points.length <= 1 ? 0 : (index / (props.points.length - 1)) * width,
  y: height - (Math.min(max.value, point.value) / max.value) * height,
  ...point,
})))
const line = computed(() => chartPoints.value.map((point) => `${point.x},${point.y}`).join(' '))
const area = computed(() => `0,${height} ${line.value} ${width},${height}`)
const y = (value: number): number => height - (value / max.value) * height
const thresholdPositions = computed(() => {
  const minGap = 14
  const wTop = stagePadTop + y(props.warningM)
  const sTop = Math.max(wTop + minGap, stagePadTop + y(props.severeM))
  const uTop = Math.max(sTop + minGap, stagePadTop + y(props.urgentM))
  return {
    warning: `${Math.round(wTop)}px`,
    severe: `${Math.round(sTop)}px`,
    urgent: `${Math.round(uTop)}px`,
  }
})
function fmt(v: number): string { return Number.isInteger(v) ? `${v}m` : `${v.toFixed(1)}m` }
</script>

<template>
  <article class="dashboard-card distance-trend-card" :data-risk="risk">
    <header class="workspace-card-header"><h2>最近30秒距离趋势</h2><div v-if="points.length" class="trend-current"><small>最近记录</small><b>{{ points.at(-1)?.value.toFixed(1) }} m</b></div></header>
    <p v-if="!points.length" class="collision-panel-empty">暂无距离趋势记录</p>
    <div v-else class="collision-chart-stage">
      <div class="chart-y-labels"><span v-for="tick in yTicks" :key="tick.label">{{ tick.label }}</span></div>
      <svg viewBox="0 0 720 178" preserveAspectRatio="none" aria-label="最近30秒距离趋势图">
        <defs><linearGradient id="collisionTrendArea" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#409eff" stop-opacity=".16"/><stop offset="1" stop-color="#409eff" stop-opacity="0"/></linearGradient></defs>
        <line v-for="tick in yTicks" :key="'grid-' + tick.label" x1="0" x2="720" :y1="tick.y" :y2="tick.y" class="chart-grid-line" />
        <rect x="0" :y="y(warningM)" width="720" :height="y(severeM)-y(warningM)" class="threshold-zone warning" />
        <rect x="0" :y="y(severeM)" width="720" :height="y(urgentM)-y(severeM)" class="threshold-zone severe" />
        <rect x="0" :y="y(urgentM)" width="720" :height="y(0)-y(urgentM)" class="threshold-zone emergency" />
        <line x1="0" x2="720" :y1="y(warningM)" :y2="y(warningM)" class="threshold-line warning"/><line x1="0" x2="720" :y1="y(severeM)" :y2="y(severeM)" class="threshold-line severe"/><line x1="0" x2="720" :y1="y(urgentM)" :y2="y(urgentM)" class="threshold-line emergency"/>
        <polygon :points="area" class="collision-trend-area"/><polyline :points="line" class="collision-trend-line"/>
        <circle v-if="chartPoints.length" :cx="chartPoints.at(-1)!.x" :cy="chartPoints.at(-1)!.y" r="5" class="collision-trend-point"/>
      </svg>
      <div class="threshold-labels">
        <span class="threshold-label warning" :style="{ top: thresholdPositions.warning }">预警 {{ fmt(warningM) }}</span>
        <span class="threshold-label severe" :style="{ top: thresholdPositions.severe }">严重 {{ fmt(severeM) }}</span>
        <span class="threshold-label emergency" :style="{ top: thresholdPositions.urgent }">紧急 {{ fmt(urgentM) }}</span>
      </div>
      <div class="chart-x-labels"><span>-30s</span><span>-20s</span><span>-10s</span><span>现在</span></div>
    </div>
  </article>
</template>
