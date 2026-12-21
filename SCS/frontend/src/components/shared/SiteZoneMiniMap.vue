<script setup lang="ts">
import { computed } from 'vue'
import { PLAN_RATIO, toPlanView } from '@/adapters/sitePlan'
import { CAD_ZONES } from '@/adapters/siteAreaMatch'
import { sitePlan } from '@/generated/sitePlan'
import SitePlanLayer from './SitePlanLayer.vue'

export type ZoneHeatTone = 'none' | 'low' | 'mid' | 'high' | 'focus'

export interface MiniMapZoneOverlay {
  code: string
  tone: ZoneHeatTone
  active?: boolean | undefined
  interactive?: boolean | undefined
  badge?: string | undefined
  tooltip?: string | undefined
}

export interface MiniMapPolygon {
  id: string
  points: Array<{ x: number; y: number }>
  tone?: 'danger' | 'warning' | 'normal' | undefined
}

export interface MiniMapMarker {
  id: string
  x: number
  y: number
  label?: string | undefined
  tone?: 'normal' | 'warning' | 'danger' | 'offline' | 'focus' | undefined
  kind?: 'pin' | 'camera' | 'radar' | 'station' | 'plc' | 'alarm' | undefined
  pulse?: boolean | undefined
  interactive?: boolean | undefined
  title?: string | undefined
}

const props = withDefaults(defineProps<{
  zones?: MiniMapZoneOverlay[]
  polygons?: MiniMapPolygon[]
  markers?: MiniMapMarker[]
  cropPoints?: Array<{ x: number; y: number }>
  showZoneLabels?: boolean
  compact?: boolean
}>(), {
  zones: () => [],
  polygons: () => [],
  markers: () => [],
  cropPoints: () => [],
  showZoneLabels: true,
  compact: false,
})

const emit = defineEmits<{
  selectZone: [code: string]
  selectMarker: [id: string]
}>()

const zoneOverlayMap = computed(() => new Map(props.zones.map((z) => [z.code, z])))

const renderedZones = computed(() =>
  CAD_ZONES.map((zone) => {
    const overlay = zoneOverlayMap.value.get(zone.code)
    const svgPolygons = zone.polygons.map((part) =>
      part.map(([x, y]) => toPlanView(x, y).join(',')).join(' '),
    )
    const [cx, cy] = toPlanView(zone.center.x, zone.center.y)
    return {
      zone,
      overlay,
      tone: overlay?.tone ?? 'none',
      active: Boolean(overlay?.active),
      interactive: Boolean(overlay?.interactive),
      svgPolygons,
      cx,
      cy,
    }
  }),
)

const renderedPolygons = computed(() =>
  props.polygons.map((poly) => ({
    ...poly,
    svgPoints: poly.points.map((pt) => toPlanView(pt.x, pt.y).join(',')).join(' '),
  })),
)

/** 若传入聚焦点，按站场等比视口平滑裁切到局部区域；否则显示全厂。 */
const cropTransform = computed(() => {
  if (!props.cropPoints.length) return undefined
  const xs = props.cropPoints.map((p) => p.x)
  const ys = props.cropPoints.map((p) => p.y)
  const minX = Math.max(0, Math.min(...xs))
  const maxX = Math.min(100, Math.max(...xs))
  const minY = Math.max(0, Math.min(...ys))
  const maxY = Math.min(100, Math.max(...ys))
  const spanX = Math.max(18, (maxX - minX) * 2.2)
  const spanY = Math.max(24, (maxY - minY) * 2.2)
  const zoom = Math.max(1, Math.min(3.4, Math.min(100 / spanX, 100 / spanY)))
  if (zoom <= 1.08) return undefined
  const cx = (minX + maxX) / 2
  const cy = (minY + maxY) / 2
  const half = 50 / zoom
  const clampedX = Math.max(half, Math.min(100 - half, cx))
  const clampedY = Math.max(half, Math.min(100 - half, cy))
  const tx = (50 - clampedX) * zoom
  const ty = (50 - clampedY) * zoom
  return {
    transform: `translate(${tx}%, ${ty}%) scale(${zoom})`,
    transformOrigin: 'center center',
  }
})
</script>

<template>
  <div
    class="site-zone-minimap"
    :class="{ 'is-compact': compact }"
    :style="{ '--site-plan-ratio': PLAN_RATIO }"
  >
    <div class="site-zone-minimap__stage" :style="cropTransform">
      <SitePlanLayer />

      <svg
        class="site-zone-minimap__svg"
        :viewBox="`0 0 100 ${sitePlan.viewHeight}`"
        aria-label="站场分区示意底图"
      >
        <g
          v-for="item in renderedZones"
          :key="item.zone.code"
          class="minimap-zone"
          :class="{ 'is-active': item.active, 'is-interactive': item.interactive }"
          :data-tone="item.tone"
          :data-zone="item.zone.code"
          @click="item.interactive && emit('selectZone', item.zone.code)"
        >
          <title v-if="item.overlay?.tooltip">{{ item.overlay.tooltip }}</title>
          <polygon
            v-for="(pts, idx) in item.svgPolygons"
            :key="`${item.zone.code}-${idx}`"
            :points="pts"
            vector-effect="non-scaling-stroke"
          />
        </g>

        <polygon
          v-for="poly in renderedPolygons"
          :key="poly.id"
          class="minimap-fence-poly"
          :data-tone="poly.tone ?? 'danger'"
          :points="poly.svgPoints"
          vector-effect="non-scaling-stroke"
        />
      </svg>

      <template v-if="showZoneLabels">
        <button
          v-for="item in renderedZones.filter((z) => z.overlay && (z.overlay.badge || z.tone !== 'none'))"
          :key="`lbl-${item.zone.code}`"
          type="button"
          class="minimap-zone-badge"
          :class="{ 'is-active': item.active, 'is-interactive': item.interactive }"
          :data-tone="item.tone"
          :style="{ left: `${item.zone.center.x}%`, top: `${item.zone.center.y}%` }"
          :title="item.overlay?.tooltip || item.zone.name"
          @click="item.interactive && emit('selectZone', item.zone.code)"
        >
          <span>{{ item.zone.shortName }}</span>
          <b v-if="item.overlay?.badge">{{ item.overlay.badge }}</b>
        </button>
      </template>

      <button
        v-for="marker in markers"
        :key="marker.id"
        type="button"
        class="minimap-marker"
        :class="{ 'is-pulse': marker.pulse, 'is-interactive': marker.interactive }"
        :data-tone="marker.tone ?? 'focus'"
        :data-kind="marker.kind ?? 'pin'"
        :style="{ left: `${marker.x}%`, top: `${marker.y}%` }"
        :title="marker.title || marker.label || marker.id"
        :aria-label="marker.title || marker.label || marker.id"
        @click="marker.interactive && emit('selectMarker', marker.id)"
      >
        <i v-if="marker.kind === 'station'" class="minimap-marker__ring" aria-hidden="true"></i>
        <i v-if="marker.kind === 'camera'" class="minimap-marker__cone" aria-hidden="true"></i>
        <i v-if="marker.kind === 'radar'" class="minimap-marker__wave" aria-hidden="true"></i>
        <span class="minimap-marker__dot"></span>
        <em v-if="marker.label" class="minimap-marker__label">{{ marker.label }}</em>
      </button>
    </div>
  </div>
</template>

<style scoped>
.site-zone-minimap {
  position: relative;
  width: 100%;
  aspect-ratio: var(--site-plan-ratio, 3.16);
  background: #f5f8fb;
  border: 1px solid #dbe4ee;
  border-radius: 12px;
  overflow: hidden;
  container-type: inline-size;
  container-name: site-plan;
}

.site-zone-minimap.is-compact {
  border-radius: 10px;
}

.site-zone-minimap__stage {
  position: relative;
  width: 100%;
  height: 100%;
  transition: transform .28s ease;
}

.site-zone-minimap__stage :deep(.site-plan__labels) {
  display: none;
}

.site-zone-minimap__svg {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  z-index: 4;
}

.minimap-zone polygon {
  fill: transparent;
  stroke: transparent;
  stroke-width: 1.4;
  transition: fill .18s ease, stroke .18s ease;
}

.minimap-zone.is-interactive {
  cursor: pointer;
}

.minimap-zone[data-tone="low"] polygon {
  fill: rgb(64 158 255 / 16%);
  stroke: rgb(64 158 255 / 55%);
}

.minimap-zone[data-tone="mid"] polygon {
  fill: rgb(230 162 60 / 24%);
  stroke: rgb(230 162 60 / 78%);
}

.minimap-zone[data-tone="high"] polygon {
  fill: rgb(245 108 108 / 28%);
  stroke: rgb(245 108 108 / 86%);
  stroke-width: 1.8;
}

.minimap-zone[data-tone="focus"] polygon {
  fill: rgb(64 158 255 / 22%);
  stroke: var(--color-primary, #409eff);
  stroke-width: 1.8;
}

.minimap-zone.is-interactive:hover polygon {
  filter: brightness(.95);
  stroke-width: 2.2;
}

.minimap-zone.is-active polygon {
  stroke: #1d5b96;
  stroke-width: 2.4;
}

.minimap-fence-poly {
  fill: rgb(245 108 108 / 22%);
  stroke: #f56c6c;
  stroke-width: 2;
  stroke-dasharray: 4 3;
}

.minimap-fence-poly[data-tone="warning"] {
  fill: rgb(230 162 60 / 22%);
  stroke: #e6a23c;
}

.minimap-zone-badge {
  position: absolute;
  z-index: 8;
  transform: translate(-50%, -50%);
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 6px;
  border: 1px solid #cfe0f2;
  border-radius: 999px;
  background: rgb(255 255 255 / 92%);
  color: #294561;
  font-size: 12px;
  font-weight: 700;
  line-height: 1.25;
  white-space: nowrap;
  box-shadow: 0 2px 6px rgb(31 45 61 / 10%);
  pointer-events: none;
}

.minimap-zone-badge.is-interactive {
  pointer-events: auto;
  cursor: pointer;
}

.minimap-zone-badge.is-interactive:hover {
  transform: translate(-50%, -50%) scale(1.06);
}

.minimap-zone-badge[data-tone="mid"] {
  border-color: #f3d19e;
  color: #9c6614;
  background: rgb(253 246 236 / 95%);
}

.minimap-zone-badge[data-tone="high"] {
  border-color: #fbc4c4;
  color: #c43636;
  background: rgb(254 240 240 / 96%);
}

.minimap-zone-badge.is-active {
  background: #1d5b96;
  border-color: #1d5b96;
  color: #fff;
}

.minimap-zone-badge b {
  font-variant-numeric: tabular-nums;
}

.minimap-marker {
  position: absolute;
  z-index: 10;
  transform: translate(-50%, -50%);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 0;
  border: 0;
  background: transparent;
  pointer-events: none;
}

.minimap-marker.is-interactive {
  pointer-events: auto;
  cursor: pointer;
}

.minimap-marker__dot {
  width: 11px;
  height: 11px;
  border-radius: 50%;
  border: 2px solid #fff;
  background: var(--color-primary, #409eff);
  box-shadow: 0 2px 8px rgb(31 45 61 / 25%);
  position: relative;
  z-index: 2;
}

.minimap-marker[data-tone="normal"] .minimap-marker__dot { background: #67c23a; }
.minimap-marker[data-tone="warning"] .minimap-marker__dot { background: #e6a23c; }
.minimap-marker[data-tone="danger"] .minimap-marker__dot { background: #f56c6c; }
.minimap-marker[data-tone="offline"] .minimap-marker__dot { background: #909399; }

.minimap-marker.is-pulse::before {
  content: "";
  position: absolute;
  width: 24px;
  height: 24px;
  border-radius: 50%;
  border: 2px solid rgb(245 108 108 / 65%);
  background: rgb(245 108 108 / 16%);
  animation: minimap-pulse 1.6s ease-out infinite;
}

.minimap-marker[data-tone="warning"].is-pulse::before {
  border-color: rgb(230 162 60 / 65%);
  background: rgb(230 162 60 / 16%);
}

@keyframes minimap-pulse {
  0% { opacity: .9; transform: scale(.6); }
  100% { opacity: 0; transform: scale(1.7); }
}

.minimap-marker__ring {
  position: absolute;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  border: 1px dashed rgb(64 158 255 / 55%);
  background: rgb(64 158 255 / 8%);
}

.minimap-marker[data-tone="danger"] .minimap-marker__ring,
.minimap-marker[data-tone="offline"] .minimap-marker__ring {
  border-color: rgb(245 108 108 / 55%);
  background: rgb(245 108 108 / 10%);
}

.minimap-marker__cone {
  position: absolute;
  width: 20px;
  height: 14px;
  left: 50%;
  top: 50%;
  transform: translate(0, -50%);
  clip-path: polygon(0 50%, 100% 0, 100% 100%);
  background: rgb(64 158 255 / 26%);
}

.minimap-marker[data-tone="warning"] .minimap-marker__cone { background: rgb(230 162 60 / 34%); }
.minimap-marker[data-tone="danger"] .minimap-marker__cone { background: rgb(245 108 108 / 34%); }

.minimap-marker__wave {
  position: absolute;
  width: 20px;
  height: 20px;
  border-radius: 50%;
  border: 1.5px solid rgb(103 194 58 / 45%);
}

.minimap-marker__label {
  position: absolute;
  top: calc(100% + 2px);
  left: 50%;
  transform: translateX(-50%);
  padding: 1px 5px;
  border: 1px solid #dbe4ee;
  border-radius: 5px;
  background: rgb(255 255 255 / 94%);
  color: #1f2d3d;
  font-size: 12px;
  font-style: normal;
  font-weight: 700;
  white-space: nowrap;
  box-shadow: 0 2px 6px rgb(31 45 61 / 10%);
}

.minimap-marker[data-tone="danger"] .minimap-marker__label {
  color: #c43636;
  border-color: #fbc4c4;
  background: rgb(254 240 240 / 96%);
}

.minimap-marker[data-tone="warning"] .minimap-marker__label {
  color: #9c6614;
  border-color: #f3d19e;
  background: rgb(253 246 236 / 96%);
}
</style>
