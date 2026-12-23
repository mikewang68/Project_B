<script setup lang="ts">
import { computed } from 'vue'
import type { FencePoint } from '@/types/fence'
import type { MapLocation } from '@/types/mapLocation'

const props = defineProps<{ context: NonNullable<MapLocation['context']> }>()
const fencePoints = computed(() => props.context.fence?.polygon.map(p => `${p.x},${p.y}`).join(' '))
function place(p: FencePoint) { return { left: `${p.x}%`, top: `${p.y}%` } }
</script>

<template>
  <div class="map-alert-context" aria-hidden="true" inert>
    <svg v-if="fencePoints" class="map-alert-context__svg" viewBox="0 0 100 100" preserveAspectRatio="none">
      <polygon class="map-alert-context__fence" :data-fence-id="context.fence?.id"
        :points="fencePoints" vector-effect="non-scaling-stroke" />
    </svg>
    <span v-for="person in context.nearby" :key="`nearby-${person.id}`"
      class="map-alert-context__person map-alert-context__person--nearby"
      :data-object-id="person.id" :style="place(person)" />
    <span v-for="person in context.people" :key="`person-${person.id}`"
      class="map-alert-context__person map-alert-context__person--current"
      :data-object-id="person.id" :style="place(person)" />
    <span v-for="item in context.equipment" :key="`equipment-${item.id}`"
      class="map-alert-context__equipment" :data-object-id="item.id" :style="place(item)" />
  </div>
</template>

<style scoped>
.map-alert-context { position: absolute; inset: 0; z-index: 17; pointer-events: none; }
.map-alert-context__svg { display: block; width: 100%; height: 100%; }
.map-alert-context__fence {
  fill: #007c9118; stroke: #007c91; stroke-width: 3; stroke-dasharray: 8 4; stroke-linejoin: round;
}
/* 留出中央的原有图标和状态点，红色历史标记由上层 MapAnnotations 绘制。 */
.map-alert-context__person, .map-alert-context__equipment {
  position: absolute; transform: translate(-50%, -50%); box-sizing: border-box;
  width: 33px; height: 33px; border: 2px solid #007c91; border-radius: 50%;
  box-shadow: 0 0 0 1px white, inset 0 0 0 1px white;
}
.map-alert-context__person--nearby { border: 2px dashed #a76500; }
.map-alert-context__equipment { border-radius: 6px; border-color: #154fa3; }
</style>
