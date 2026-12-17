<script setup lang="ts">
import { computed } from 'vue'
import { sitePlan } from '@/generated/sitePlan'
import type { FencePoint } from '@/types/fence'

const props = defineProps<{
  view: { x: number; y: number }
  size: { width: number; height: number }
  width: number
  height: number
}>()
const emit = defineEmits<{ center: [point: FencePoint] }>()
const shell = sitePlan.shell.join(' ')
const rails = sitePlan.rails.map(rail => rail.points.join(' '))
const [x1, y1, x2, y2] = sitePlan.warehouse.rect
function visibleRange(mid: number, span: number) {
  const start = Math.max(0, mid - span / 2)
  return [start, Math.min(1, mid + span / 2) - start] as const
}
const frame = computed(() => {
  const [left, w] = visibleRange(props.view.x, props.size.width / props.width)
  const [top, h] = visibleRange(props.view.y, props.size.height / props.height)
  return { left: `${left * 100}%`, top: `${top * 100}%`, width: `${w * 100}%`, height: `${h * 100}%` }
})
function jump(event: MouseEvent) {
  const bounds = (event.currentTarget as HTMLElement).getBoundingClientRect()
  emit('center', event.detail ? {
    x: (event.clientX - bounds.left) * 100 / bounds.width,
    y: (event.clientY - bounds.top) * 100 / bounds.height,
  } : { x: 50, y: 50 })
}
</script>

<template>
  <button class="map-inset" type="button" aria-label="鹰眼小地图，点击切换位置，回车返回站场中心" @click.stop="jump">
    <svg :viewBox="`0 0 100 ${sitePlan.viewHeight}`" aria-hidden="true">
      <polygon :points="shell" fill="#ecf2f7" stroke="#7993aa" stroke-width="0.65" />
      <rect :x="x1" :y="y1" :width="x2 - x1" :height="y2 - y1" fill="#97b1c9" />
      <polyline v-for="(line, i) in rails" :key="i" :points="line" fill="none" stroke="#7d91a7" stroke-width="0.55" />
      <circle v-for="(s, i) in sitePlan.silos" :key="i" :cx="s.x" :cy="s.y" :r="s.r" fill="#8099b0" />
    </svg>
    <span :style="frame"></span>
  </button>
</template>

<style scoped>
.map-inset {
  position: absolute; right: 12px; bottom: 12px; z-index: 14; width: clamp(118px, 23cqw, 196px); aspect-ratio: var(--site-plan-ratio);
  padding: 0; border: 0; border-radius: 4px; background: white; cursor: crosshair;
  box-shadow: 0 0 0 4px white, 0 0 0 5px #cfdce7, 0 3px 12px #203b562b;
}
svg { display: block; width: 100%; height: 100%; }
span { position: absolute; box-sizing: border-box; border: 2px solid #00679c; background: #009bf02b; }
@container site-map (max-width: 450px) or (max-height: 250px) {
  .map-inset { width: 82px; bottom: 15px; }
}
@container site-map (max-width: 330px) { .map-inset { width: 65px; } }
</style>
