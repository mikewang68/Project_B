<script setup lang="ts">
import { computed } from 'vue'
import { sitePlan } from '@/generated/sitePlan'
import { toPlanView } from '@/adapters/sitePlan'
import type { PlanPoint } from '@/types/sitePlan'
import type { FenceRecord } from '@/types/fence'

const props = defineProps<{ selected?: string | undefined; visibleFences: FenceRecord[] }>()

function trace(ring: PlanPoint[]) {
  return `M${ring.map(([x, y]) => toPlanView(x, y).join(',')).join(' ')}${ring.length > 2 ? 'Z' : ''}`
}

// 放大后在跨内、卸料室内显示编号。用现有的地图文字避让规则给人员和围栏留位。
const stations = sitePlan.risks.flatMap(zone => {
  const code = zone.aliases[0]
  if (!code) return []
  const ring = zone.partsPct[0]!
  return [{ id: zone.id, code, left: `${(ring[0]![0] + ring[1]![0]) / 2}%`, top: `${(ring[0]![1] + ring.at(-1)![1]) / 2}%` }]
})
const outlines = sitePlan.risks.map(zone => ({
  zone,
  path: [...zone.partsPct, ...zone.holesPct].map(trace).join(' '),
}))
// 线上围栏可能已改过边界，不能只凭相同编号隐藏 CAD 参考。
const visible = computed(() => outlines.filter(({ zone }) => {
  if (!zone.fenceId || zone.id === props.selected) return true
  const ring = zone.partsPct[0]!
  return !props.visibleFences.some(f => f.id === zone.fenceId && f.polygon.length === ring.length
    && f.polygon.every(({ x, y }, i) => x === ring[i]![0] && y === ring[i]![1]))
}))
</script>

<template>
  <svg class="map-risks" :viewBox="`0 0 100 ${sitePlan.viewHeight}`" aria-label="CAD 风险参考，不参与报警">
    <path v-for="{ zone, path } in visible" :key="zone.id" :data-risk="zone.id" :d="path"
      :class="{ 'is-picked': zone.id === selected, 'is-muted': selected && zone.id !== selected }">
      <title>{{ zone.name }} · {{ zone.note }}</title>
    </path>
  </svg>
  <div class="site-plan__labels risk-labels" aria-hidden="true">
    <span v-for="station in stations" :key="station.id" class="site-plan__label site-plan__label--major"
      :style="{ left: station.left, top: station.top }">{{ station.code }}</span>
  </div>
</template>

<style scoped>
.map-risks { position: absolute; inset: 0; width: 100%; height: 100%; z-index: 3; pointer-events: none; }
path {
  fill-rule: evenodd; fill: var(--risk-ink); fill-opacity: .075; stroke: var(--risk-ink);
  stroke-width: 1.3; stroke-linejoin: round; stroke-dasharray: 1.5 3; vector-effect: non-scaling-stroke;
}
.is-picked { stroke-width: 3; stroke-dasharray: 7 3 2 3; fill-opacity: .24; }
.is-muted { opacity: .22; }
.risk-labels .site-plan__label { color: var(--risk-ink); font-variant-numeric: tabular-nums; }
@container site-plan (max-width: 3400px) { .risk-labels { display: none; } }
@media (forced-colors: active) {
  path { stroke: CanvasText; fill: none; }
  .is-picked { stroke: Highlight; }
}
</style>
