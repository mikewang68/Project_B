<script setup lang="ts">
import { Aim, FullScreen, Minus, Plus } from '@element-plus/icons-vue'

defineProps<{ zoom: number; maxZoom: number; target: string }>()
defineEmits<{ step: [factor: number]; reset: []; locate: [] }>()
</script>

<template>
  <div class="map-controls" role="group" aria-label="地图视图" @click.stop>
    <button type="button" aria-label="缩小地图" title="缩小（−）" :disabled="zoom <= 1" @click="$emit('step', 1 / 1.5)"><Minus /></button>
    <span>{{ Math.round(zoom * 100) }}%</span>
    <button type="button" aria-label="放大地图" title="放大（+）" :disabled="zoom >= maxZoom" @click="$emit('step', 1.5)"><Plus /></button>
    <button type="button" aria-label="回到全图" title="回到全图（0）" @click="$emit('reset')"><FullScreen /><b>全图</b></button>
    <button v-if="target" type="button" :aria-label="target" :title="target" @click="$emit('locate')"><Aim /></button>
  </div>
</template>

<style scoped>
.map-controls {
  position: absolute; z-index: 15; bottom: 10px; left: 10px; display: flex; align-items: center;
  padding: 2px; border: 1px solid #cfdae5; border-radius: 9px; background: #fff;
  box-shadow: 0 2px 8px #263c5514; color: #34516d; font-size: 12px; font-weight: 600;
}
span { min-width: 46px; text-align: center; font-variant-numeric: tabular-nums; }
button {
  display: flex; align-items: center; justify-content: center; gap: 4px; min-width: 32px; height: 32px;
  padding: 0 7px; border: 0; background: transparent; color: inherit; font: inherit; border-radius: 6px; cursor: pointer;
}
svg { width: 16px; height: 16px; }
button:hover:enabled, button:focus-visible { background: #eaf4fd; color: #065a82; }
button:disabled { color: #aab6c2; cursor: default; }
@media (pointer: coarse) { button { min-width: 38px; height: 38px; } }
@container site-map (max-width: 420px) { .map-controls { bottom: 5px; left: 5px; } }
@container site-map (max-width: 350px) { .map-controls b { display: none; } }
</style>
