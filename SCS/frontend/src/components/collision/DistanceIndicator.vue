<script setup lang="ts">
import { computed } from 'vue'
import type { CollisionRisk } from '@/types/collision'

const props = defineProps<{ distance: number | undefined; risk: CollisionRisk; radarDown: boolean }>()
const position = computed(() => props.distance === undefined ? undefined : Math.max(2, Math.min(98, (props.distance / 16) * 100)) + '%')
</script>

<template>
  <div class="distance-indicator" :data-risk="risk">
    <div class="distance-indicator__head"><div><small>距离阈值</small><b>{{ distance === undefined ? '距离待确认' : distance.toFixed(1) + ' m' }}</b></div><span>{{ radarDown ? '传感器降级' : risk }}</span></div>
    <div class="distance-scale">
      <div class="distance-scale__bar"><i class="emergency"></i><i class="severe"></i><i class="warning"></i><i class="safe"></i><span v-if="distance !== undefined" :style="{ left: position }"><b>{{ distance.toFixed(1) }}m</b></span></div>
      <div class="distance-scale__labels"><span>紧急<br><b>&lt; 3m</b></span><span>严重<br><b>3–&lt;6m</b></span><span>预警<br><b>6–&lt;10m</b></span><span>安全<br><b>≥ 10m</b></span></div>
    </div>
  </div>
</template>
