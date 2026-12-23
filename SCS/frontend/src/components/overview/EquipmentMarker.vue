<script setup lang="ts">
import { computed } from 'vue'
import { sitePlan } from '@/generated/sitePlan'
import type { EquipmentPoint } from '@/types/overview'

const DEFAULT_FOOTPRINT_M: Record<EquipmentPoint['type'], readonly [number, number]> = {
  crane: [12, 30],
  tipper: [14, 11],
  vehicle: [12, 3],
  camera: [2, 2],
  device: [6, 6],
}

const MIN_MARKER_PX = 20
const MAX_MARKER_PX = 320
const SITE_WIDTH_M = sitePlan.window.x_max - sitePlan.window.x_min
const SITE_HEIGHT_M = sitePlan.window.y_max - sitePlan.window.y_min

const props = withDefaults(defineProps<{
  equipment: EquipmentPoint
  selected?: boolean
  highlighted?: boolean
  zoom?: number
  mapWidth?: number
  mapHeight?: number
  badgeText?: string
}>(), {
  selected: false,
  highlighted: false,
  zoom: 1,
  mapWidth: 0,
  mapHeight: 0,
  badgeText: '',
})

defineEmits<{ select: [] }>()

const stateLabel = computed(() => {
  if (props.equipment.state === 'danger') return '高风险'
  if (props.equipment.state === 'warning') return '需要关注'
  if (props.equipment.state === 'offline') return '离线'
  return '运行正常'
})

const footprintM = computed(() => {
  const [fallbackL, fallbackW] = DEFAULT_FOOTPRINT_M[props.equipment.type] ?? DEFAULT_FOOTPRINT_M.device
  return {
    lengthM: props.equipment.lengthM && props.equipment.lengthM > 0 ? props.equipment.lengthM : fallbackL,
    widthM: props.equipment.widthM && props.equipment.widthM > 0 ? props.equipment.widthM : fallbackW,
  }
})

const markerStyle = computed<Record<string, string>>(() => {
  const style: Record<string, string> = {
    left: `${props.equipment.x}%`,
    top: `${props.equipment.y}%`,
  }
  if (props.mapWidth > 0 && props.mapHeight > 0 && SITE_WIDTH_M > 0 && SITE_HEIGHT_M > 0) {
    const rawW = (footprintM.value.lengthM / SITE_WIDTH_M) * props.mapWidth
    const rawH = (footprintM.value.widthM / SITE_HEIGHT_M) * props.mapHeight
    const w = Math.max(MIN_MARKER_PX, Math.min(MAX_MARKER_PX, Math.round(rawW)))
    const h = Math.max(MIN_MARKER_PX, Math.min(MAX_MARKER_PX, Math.round(rawH)))
    style['--equip-w'] = `${w}px`
    style['--equip-h'] = `${h}px`
  }
  return style
})

const showZoomTag = computed(() => props.zoom >= 2.2 || props.highlighted || props.selected)
</script>

<template>
  <div
    class="equipment-marker"
    :class="{
      'is-selected': selected,
      'is-highlighted': highlighted,
      'is-zoomed': zoom >= 2.2,
    }"
    :data-state="equipment.state"
    :data-type="equipment.type"
    :style="markerStyle"
    role="button"
    tabindex="0"
    :aria-label="`${equipment.name}，${stateLabel}`"
    @click.stop="$emit('select')"
    @keydown.enter.stop="$emit('select')"
  >
    <em
      v-if="equipment.state === 'warning' || equipment.state === 'danger' || highlighted || selected"
      class="equipment-marker__envelope"
      aria-hidden="true"
    ></em>
    <span class="equipment-marker__body">
      <!-- 俯视工程轮廓 SVG，用 currentColor 自动适配浅色与深色态势大屏 -->
      <svg v-if="equipment.type === 'crane'" class="equipment-silhouette" viewBox="0 0 16 40" fill="none" aria-hidden="true">
        <!-- 龙门吊：南北两侧端梁跨轨 + 纵贯主梁 + 中央起重小车 -->
        <rect x="2" y="1.5" width="12" height="3.2" rx="1" stroke="currentColor" stroke-width="1.5" />
        <rect x="2" y="35.3" width="12" height="3.2" rx="1" stroke="currentColor" stroke-width="1.5" />
        <line x1="5.5" y1="4.7" x2="5.5" y2="35.3" stroke="currentColor" stroke-width="1.7" />
        <line x1="10.5" y1="4.7" x2="10.5" y2="35.3" stroke="currentColor" stroke-width="1.7" />
        <rect x="4" y="15.5" width="8" height="9" rx="1.2" fill="currentColor" fill-opacity="0.22" stroke="currentColor" stroke-width="1.4" />
        <circle cx="8" cy="20" r="1.4" fill="currentColor" />
      </svg>
      <svg v-else-if="equipment.type === 'tipper'" class="equipment-silhouette" viewBox="0 0 24 24" fill="none" aria-hidden="true">
        <!-- 翻箱机：卸料机架 + 夹紧臂 + 中央翻转轴 -->
        <rect x="3" y="4" width="18" height="16" rx="2" stroke="currentColor" stroke-width="1.7" />
        <path d="M6.5 8h11v8h-11z" fill="currentColor" fill-opacity="0.18" stroke="currentColor" stroke-width="1.5" />
        <line x1="12" y1="4" x2="12" y2="20" stroke="currentColor" stroke-width="1.4" stroke-dasharray="2.2 1.8" />
        <circle cx="8" cy="12" r="1.1" fill="currentColor" />
        <circle cx="16" cy="12" r="1.1" fill="currentColor" />
      </svg>
      <svg v-else-if="equipment.type === 'vehicle'" class="equipment-silhouette" viewBox="0 0 24 24" fill="none" aria-hidden="true">
        <!-- 转运车辆：俯视平板车厢 + 车头朝向 + 四轮轮廓 -->
        <rect x="3" y="6.5" width="12.5" height="11" rx="1.6" fill="currentColor" fill-opacity="0.16" stroke="currentColor" stroke-width="1.7" />
        <path d="M15.5 7.5h3.2a2.3 2.3 0 0 1 2.3 2.3v4.4a2.3 2.3 0 0 1-2.3 2.3h-3.2V7.5Z" fill="currentColor" fill-opacity="0.28" stroke="currentColor" stroke-width="1.7" />
        <line x1="5.5" y1="4.8" x2="9.5" y2="4.8" stroke="currentColor" stroke-width="2" stroke-linecap="round" />
        <line x1="5.5" y1="19.2" x2="9.5" y2="19.2" stroke="currentColor" stroke-width="2" stroke-linecap="round" />
        <line x1="16.2" y1="5.2" x2="19.2" y2="5.2" stroke="currentColor" stroke-width="2" stroke-linecap="round" />
        <line x1="16.2" y1="18.8" x2="19.2" y2="18.8" stroke="currentColor" stroke-width="2" stroke-linecap="round" />
      </svg>
      <svg v-else-if="equipment.type === 'camera'" class="equipment-silhouette" viewBox="0 0 24 24" fill="none" aria-hidden="true">
        <!-- 监控摄像头：机身 + 视场扇区 -->
        <path d="M12 12L21 6.5v11L12 12Z" fill="currentColor" fill-opacity="0.2" stroke="currentColor" stroke-width="1.4" stroke-linejoin="round" />
        <rect x="3" y="8" width="9.5" height="8" rx="2" fill="currentColor" fill-opacity="0.16" stroke="currentColor" stroke-width="1.7" />
        <circle cx="7.7" cy="12" r="1.4" fill="currentColor" />
      </svg>
      <svg v-else class="equipment-silhouette" viewBox="0 0 24 24" fill="none" aria-hidden="true">
        <rect x="4" y="4" width="16" height="16" rx="3" stroke="currentColor" stroke-width="1.7" />
        <circle cx="12" cy="12" r="3" fill="currentColor" fill-opacity="0.25" stroke="currentColor" stroke-width="1.6" />
      </svg>
    </span>
    <i></i>
    <b v-if="showZoomTag" class="equipment-marker__tag">{{ badgeText || equipment.id }}</b>
    <div class="marker-tooltip">
      <b>{{ equipment.name }}</b>
      <small>{{ equipment.id }} · {{ stateLabel }}</small>
    </div>
  </div>
</template>
