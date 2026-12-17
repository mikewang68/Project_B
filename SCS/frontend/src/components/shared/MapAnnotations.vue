<script setup lang="ts">
import { computed } from 'vue'
import type { FencePoint } from '@/types/fence'
import type { MapLocation } from '@/types/mapLocation'

const props = defineProps<{ marks: FencePoint[]; location: MapLocation | null }>()
const area = computed(() => props.location?.points.map(p => `${p.x},${p.y}`).join(' '))
const pins = computed(() => {
  const location = props.location
  if (!location) return []
  if (location.kind === 'track') return location.points.slice(-1)
  return location.kind === 'points' || location.points.length === 1 ? location.points : []
})
function place(p: FencePoint) { return { left: `${p.x}%`, top: `${p.y}%` } }
</script>

<template>
  <div class="map-annotations" aria-hidden="true">
    <svg viewBox="0 0 100 100" preserveAspectRatio="none">
      <polyline v-if="location?.kind === 'track'" :points="area" vector-effect="non-scaling-stroke" />
      <polygon v-else-if="area && !pins.length" :points="area" vector-effect="non-scaling-stroke" />
      <line v-if="marks[0] && marks[1]" :x1="marks[0].x" :y1="marks[0].y" :x2="marks[1].x" :y2="marks[1].y" vector-effect="non-scaling-stroke" />
    </svg>
    <i v-for="(pin, index) in pins" :key="`pin-${index}`" class="map-location-pin" :style="place(pin)"></i>
    <span v-for="(point, i) in marks" :key="i" :style="place(point)">{{ i ? 'B' : 'A' }}</span>
  </div>
</template>

<style scoped>
.map-annotations { position: absolute; inset: 0; z-index: 18; pointer-events: none; }
svg { display: block; width: 100%; height: 100%; }
polyline { stroke: #d63619; fill: none; stroke-width: 3; stroke-dasharray: 6 3; }
polygon { stroke: #d63619; fill: #fa5b1024; stroke-width: 3; stroke-linejoin: round; }
line { stroke: #06496b; stroke-width: 2.5; stroke-dasharray: 7 3; }
i, span { position: absolute; transform: translate(-50%, -50%); border-radius: 50%; }
i { width: 39px; height: 39px; border: 3px solid #dc391f; box-shadow: 0 0 0 2px white, 0 0 0 8px #dc391f2e; }
i::after { content: ''; position: absolute; top: -12px; left: 50%; transform: translateX(-50%); border: 6px solid transparent; border-top: 9px solid #dc391f; }
span { display: grid; place-items: center; color: white; background: #06496b; border: 2px solid white; width: 21px; height: 21px; font-size: 11px; font-weight: 700; }
</style>
