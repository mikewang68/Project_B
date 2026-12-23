<script setup lang="ts">
import { computed } from 'vue'
import type { MapTarget } from '@/adapters/mapSearch'

const props = defineProps<{ target: MapTarget }>()
// 每块 CAD 分区独立闭合，避免把不相连的区域用线连接起来。
const outlines = computed(() => (props.target.parts ?? [props.target.points])
  .filter(part => part.length > 1)
  .map(part => ({ line: part.length === 2, points: part.map(p => `${p.x},${p.y}`).join(' ') })))
const pin = computed(() => props.target.points.length === 1 ? props.target.points[0] : undefined)
</script>

<template>
  <div class="map-search-highlight" aria-hidden="true">
    <i v-if="pin" class="map-search-pin" :style="{ left: `${pin.x}%`, top: `${pin.y}%` }"></i>
    <svg v-else viewBox="0 0 100 100" preserveAspectRatio="none">
      <template v-for="({ points, line }, index) in outlines" :key="index">
        <polyline v-if="line" :points="points" vector-effect="non-scaling-stroke" />
        <polygon v-else :points="points" vector-effect="non-scaling-stroke" />
      </template>
    </svg>
  </div>
</template>

<style scoped>
.map-search-highlight { position: absolute; inset: 0; pointer-events: none; z-index: 9; }
svg { width: 100%; height: 100%; display: block; }
polygon, polyline { stroke: #007681; stroke-width: 2; stroke-linejoin: round; fill: #00a59b1a; }
.map-search-pin { position: absolute; width: 42px; height: 42px; transform: translate(-50%, -50%); border: 3px solid #007681;
  border-radius: 50%; box-shadow: 0 0 0 2px white, 0 0 0 8px #00869829; }
</style>
