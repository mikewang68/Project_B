<script setup lang="ts">
import { computed } from 'vue'
import { Aim, FullScreen, Minus, Plus } from '@element-plus/icons-vue'

const props = withDefaults(defineProps<{
  zoom: number
  maxZoom: number
  target: string
  is25d?: boolean
  zoom3dPct?: number
  canZoomIn3d?: boolean
  canZoomOut3d?: boolean
}>(), {
  is25d: false,
  zoom3dPct: 100,
  canZoomIn3d: true,
  canZoomOut3d: true,
})

defineEmits<{ step: [factor: number]; reset: []; locate: [] }>()

const displayPct = computed(() => (props.is25d ? `${props.zoom3dPct}%` : `${Math.round(props.zoom * 100)}%`))
const disableOut = computed(() => (props.is25d ? !props.canZoomOut3d : props.zoom <= 1))
const disableIn = computed(() => (props.is25d ? !props.canZoomIn3d : props.zoom >= props.maxZoom))
</script>

<template>
  <div class="map-controls" :class="{ 'is-25d': is25d }" role="group" aria-label="地图视图" @click.stop>
    <button type="button" aria-label="缩小地图" title="缩小（−）" :disabled="disableOut" @click="$emit('step', 1 / 1.5)"><Minus /></button>
    <span :title="is25d ? '3D 视距比例' : '地图缩放比例'">{{ displayPct }}</span>
    <button type="button" aria-label="放大地图" title="放大（+）" :disabled="disableIn" @click="$emit('step', 1.5)"><Plus /></button>
    <button type="button" aria-label="回到全图" :title="is25d ? '复位 2.5D 视角（0）' : '回到全图（0）'" @click="$emit('reset')"><FullScreen /><b>{{ is25d ? '复位' : '全图' }}</b></button>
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
