<script setup lang="ts">
import { onBeforeUnmount, onMounted, useTemplateRef } from 'vue'
import { Camera, Close, FullScreen, Operation, Position } from '@element-plus/icons-vue'
import { layerNames, type MapLayers, type MapLayer } from '@/types/mapLocation'

defineProps<{
  layers: MapLayers
  available: MapLayer[]
  expanded: boolean
  measuring: boolean
  is25d?: boolean
  canToggle25d?: boolean
  followName: string
  following: boolean
}>()
defineEmits<{ toggleLayer: [layer: MapLayer]; toggle25d: []; measure: []; fullscreen: []; follow: []; capture: [] }>()
const panel = useTemplateRef<HTMLDetailsElement>('panel')
function dismiss(event: Event) {
  if (panel.value?.open && !event.composedPath().includes(panel.value)) panel.value.open = false
}
function escape(event: KeyboardEvent) {
  if (!panel.value?.open) return
  event.preventDefault()
  event.stopPropagation()
  panel.value.open = false
  panel.value.querySelector('summary')?.focus()
}
onMounted(() => document.addEventListener('pointerdown', dismiss, true))
onBeforeUnmount(() => document.removeEventListener('pointerdown', dismiss, true))
</script>

<template>
  <div class="map-tools" role="group" aria-label="地图工具" @click.stop @keydown.esc="escape">
    <details ref="panel">
      <summary aria-label="地图图层"><Operation aria-hidden="true" /><span>图层</span></summary>
      <div class="layer-list">
        <label v-for="key in available" :key="key">
          <input type="checkbox" :checked="layers[key]" @change="$emit('toggleLayer', key)" />
          {{ layerNames[key] }}
        </label>
      </div>
    </details>
    <button
      type="button"
      class="map-tools__25d"
      :aria-label="is25d ? '切换回 2D 俯视图' : '切换至 2.5D 立体视图'"
      :title="canToggle25d === false ? '编辑或测距模式下自动保持 2D 俯视' : (is25d ? '切换回 2D 俯视图' : '切换至 2.5D 立体视图（查看建筑、光幕围墙与吊具高度差）')"
      :aria-pressed="!!is25d"
      :disabled="canToggle25d === false"
      @click="$emit('toggle25d')"
    >
      <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round" aria-hidden="true">
        <path d="M10 2.5 17 6.3v7.4L10 17.5 3 13.7V6.3L10 2.5Z" />
        <path d="M10 10 17 6.3M10 10 3 6.3M10 10v7.5" />
      </svg><span>2.5D</span>
    </button>
    <button type="button" aria-label="测距" :aria-pressed="measuring" @click="$emit('measure')">
      <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.5" aria-hidden="true">
        <path d="m2 13 11-11 5 5L7 18zM5 10l3 3m0-6 2 2m1-5 3 3" />
      </svg><span>测距</span>
    </button>
    <button v-if="followName" type="button" :aria-label="`${following ? '停止跟随' : '跟随'}${followName}`"
      :aria-pressed="following" @click="$emit('follow')">
      <Position aria-hidden="true" /><span>{{ following ? '停止跟随' : '跟随' }}</span>
    </button>
    <button type="button" class="map-export" aria-label="地图截图与导出" title="地图截图与导出" aria-haspopup="dialog"
      @click="$emit('capture')">
      <Camera aria-hidden="true" /><span>截图</span>
    </button>
    <button type="button" :aria-label="expanded ? '退出全屏' : '全屏地图'" @click="$emit('fullscreen')">
      <Close v-if="expanded" aria-hidden="true" /><FullScreen v-else aria-hidden="true" />
      <span>{{ expanded ? '退出全屏' : '全屏' }}</span>
    </button>
  </div>
</template>

<style scoped>
.map-tools, .layer-list {
  position: absolute; padding: 3px; border: 1px solid #cfdae5; border-radius: 9px; background: #fff;
  box-shadow: 0 2px 8px #263c5514; color: #34516d; font-size: 12px; font-weight: 600;
}
.map-tools { top: 10px; right: 10px; z-index: 32; display: flex; gap: 2px; }
button, .map-tools summary {
  display: flex; align-items: center; justify-content: center; gap: 5px; min-width: 34px; height: 32px;
  border: none; background: transparent; color: inherit; font: inherit; cursor: pointer; padding: 0 9px; border-radius: 6px;
}
summary::-webkit-details-marker { display: none; }
summary::after { content: ''; width: 5px; height: 5px; margin: -2px 1px 0 2px; border: solid currentColor; border-width: 0 1.5px 1.5px 0; transform: rotate(45deg); }
details[open] summary::after { transform: rotate(225deg); margin-top: 2px; }
svg { width: 16px; height: 16px; flex: none; }
button:hover:enabled, summary:hover, label:hover, details[open] summary { background: #edf6ff; color: #065a82; }
button:disabled { opacity: .45; cursor: not-allowed; }
button[aria-pressed=true] { background: #065a82; color: white; }
.layer-list { top: calc(100% + 5px); left: 0; width: 168px; max-height: calc(100cqh - 72px); overflow: auto; overscroll-behavior: contain; padding: 5px; }
label { display: flex; align-items: center; gap: 9px; min-height: 32px; padding: 0 8px; border-radius: 5px; cursor: pointer; }
input { margin: 0; accent-color: #065a82; width: 15px; height: 15px; }
@container site-map (max-width: 620px) {
  .map-tools { top: 6px; right: 6px; }
  button, .map-tools summary { padding: 0 7px; }
  .layer-list { left: auto; right: 0; }
}
@container site-map (max-width: 1090px) {
  .map-tools .map-export span { display: none; }
}
@container site-map (max-width: 660px) {
  .map-tools button span { display: none; }
}
@container site-map (max-width: 390px) {
  .map-tools summary span { display: none; }
}
@container site-map (max-width: 310px) {
  .map-tools { gap: 0; }
  .map-tools button, .map-tools summary { padding: 0 4px; min-width: 30px; }
}
@media (pointer: coarse) { button, .map-tools summary { min-height: 36px; min-width: 36px; } }
</style>
