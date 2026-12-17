<script setup lang="ts">
import { computed, shallowRef, useTemplateRef, watch } from 'vue'
import { useMapViewport } from '@/composables/useMapViewport'
import MapControls from './MapControls.vue'
import EquipmentMarker from '@/components/overview/EquipmentMarker.vue'
import MapPeopleLayer from './MapPeopleLayer.vue'
import FenceVertexHandles from './FenceVertexHandles.vue'
import MapTools from './MapTools.vue'
import MapExportDialog from './MapExportDialog.vue'
import MapAlertContext from './MapAlertContext.vue'
import MapSafetyInfo from './MapSafetyInfo.vue'
import { positionSummary } from '@/adapters/positionSummary'
import { areaTotals } from '@/adapters/areaTotals'
import MapRiskLayer from './MapRiskLayer.vue'
import MapNavigator from './MapNavigator.vue'
import MapSearchHighlight from './MapSearchHighlight.vue'
import { useMapNavigation } from '@/composables/useMapNavigation'
import { useMapLabelLayout } from '@/composables/useMapLabelLayout'
import MapOverviewInset from './MapOverviewInset.vue'
import MapAnnotations from './MapAnnotations.vue'
import { useMapFullscreen } from '@/composables/useMapFullscreen'
import { useMapTools } from '@/composables/useMapTools'
import type { MapLayer, MapLocation } from '@/types/mapLocation'
import { PLAN_RATIO, toPlanView } from '@/adapters/sitePlan'
import { sitePlan } from '@/generated/sitePlan'
import type { EquipmentPoint, PersonnelPoint } from '@/types/overview'
import type { FencePoint, FenceRecord } from '@/types/fence'
import type { TrackPoint } from '@/types/personnel'
import { SNAP_RADIUS_PX, snapFencePoint } from '@/components/fence/fenceGeometry'
import type { SnapMode } from '@/components/fence/fenceGeometry'
import FencePolygon from './FencePolygon.vue'
import SitePlanLayer from './SitePlanLayer.vue'
import { fenceLabelAnchor, fenceMapLabel } from './fenceMapLabel'
import type { FenceLabelAnchor } from './fenceMapLabel'

/**
 * 站场二维地图：CAD 底图加围栏、轨迹、人员、设备。
 *
 * 底图是按《给大连大.dwg》生成的等比平面图，由 CSS 按站场窗口的宽高比放进画布（.shared-map__viewport）。
 * 进来的坐标都是接口口径的百分比（横纵各 0~100），画到 SVG 上之前要经 toPlanView 换成等比视图坐标；
 * HTML 标记按百分比定位，不用换。
 */
const props = withDefaults(defineProps<{
  people?: PersonnelPoint[]
  /** 回放期间只移动图标，人数仍按本次列表中的位置计算。 */
  currentPeople?: PersonnelPoint[]
  dataAvailable?: boolean
  theme?: 'light' | 'dark'
  equipment?: EquipmentPoint[]
  fences?: FenceRecord[]
  selectedPersonId?: string | undefined
  selectedFenceId?: string | undefined
  editPoints?: FencePoint[]
  /** 编辑预览的隔离带距离（米）。 */
  editBufferDistance?: number | undefined
  snapMode?: SnapMode
  snapThresholdPx?: number
  selectedVertexIndex?: number | null
  track?: TrackPoint[]
  trackIndex?: number
  editing?: boolean
  showEquipment?: boolean
  canUndo?: boolean | undefined
  location?: MapLocation | null | undefined
}>(), {
  dataAvailable: true, people: () => [], equipment: () => [], fences: () => [], selectedPersonId: '',
  selectedFenceId: '', editPoints: () => [], editBufferDistance: undefined,
  snapMode: 'auto', snapThresholdPx: SNAP_RADIUS_PX, selectedVertexIndex: null,
  track: () => [], trackIndex: 0, editing: false, showEquipment: true,
})

const emit = defineEmits<{
  selectPerson: [person: PersonnelPoint, mapOnly?: boolean]
  clearSelection: []
  selectFence: [fence: FenceRecord]
  mapPoint: [point: FencePoint]
  undoPoint: []
  movePoint: [points: FencePoint[]]
  selectVertex: [index: number]
  previewPoints: [points: FencePoint[] | null]
  invalidVertexMove: [message: string]
}>()

const slots = defineSlots<{ overlay?: (props: { popupStyle: { left: string; top: string } }) => unknown }>()
const canvas = useTemplateRef<HTMLDivElement>('canvas')
const surface = useTemplateRef<HTMLDivElement>('surface')
const exporter = useTemplateRef<InstanceType<typeof MapExportDialog>>('exporter')
const { expanded, fallback, toggle: toggleFullscreen } = useMapFullscreen(canvas)
const viewport = useMapViewport(surface)
const { zoom, maxZoom, planStyle, dragging, ruler, size, width, height, view, step, focus,
  wheel, start, drag, end, guardClick, keydown } = viewport
const localId = shallowRef('')
const selectedPerson = computed(() => props.people.find(p => p.id === (localId.value || props.selectedPersonId)))
useMapLabelLayout(canvas)
const tools = useMapTools(viewport, selectedPerson, () => props.location)
const { layers, toggleLayer, measuring, marks, measureText, measure, toggleMeasure, following, toggleFollow,
  highlight, dismissLocation, jump, focusGroup } = tools
const { areaCode, destination, clearDestination, beginPan, navigate, resetMap } = useMapNavigation(props, viewport, tools, person => {
  if (!slots.overlay) localId.value = person.id
  emit('selectPerson', person, true)
}, () => {
  localId.value = ''
  exporter.value?.close()
  emit('clearSelection')
})
const totals = computed(() => {
  const list = props.currentPeople ?? props.people
  return props.dataAvailable && (props.currentPeople !== undefined || list.length > 0) ? areaTotals(list) : undefined
})
const areaCount = computed(() => totals.value?.counts.get(areaCode.value))
const position = computed(() => {
  if (!layers.people || !selectedPerson.value || highlight.value || measuring.value || props.editing) return
  if (destination.value && destination.value.kind !== 'person') return
  return positionSummary(selectedPerson.value, props.fences, props.dataAvailable)
})
const distance = computed(() => layers.fences && !props.track.length ? position.value?.distance : undefined)
const risk = computed(() => destination.value?.risk)
const linkedStatus = computed(() => {
  const id = risk.value?.fenceId
  if (!id) return ''
  if (!props.dataAvailable) return '关联围栏状态待刷新'
  const matches = props.fences.filter(f => f.id === id)
  return matches.length === 1 ? `关联围栏 · ${matches[0]!.status || '未知'}` : '关联围栏状态未知'
})
const snapshotCaption = computed(() => {
  const parts = ['SCS 站场地图']
  if (layers.risks) parts.push(`点线为 CAD 风险参考，不参与报警${risk.value ? ` · ${risk.value.name}` : ''}`)
  if (props.editing) parts.push('围栏编辑预览')
  if (props.track.length) parts.push(`历史回放 ${props.track[props.trackIndex]?.time ?? ''}`)
  if (highlight.value) parts.push(highlight.value.label.startsWith('告警记录') ? '告警记录位置（约）' : '告警关联地图位置')
  if (measuring.value && marks.value.length === 2) parts.push(`测距 ${measureText.value}`)
  if (!props.dataAvailable) parts.push('刷新失败，保留上次位置')
  else if (!props.track.length && position.value && distance.value) parts.push(position.value.source, position.value.reading)
  return parts.join(' · ')
})
const available = computed(() => {
  const list: MapLayer[] = ['labels', 'fences', 'risks']
  if (props.people.length) list.push('people')
  if (props.showEquipment && props.equipment.length) list.push('equipment')
  if (props.track.length) list.push('track')
  list.push('minimap')
  return list
})
const vertexPreview = shallowRef<FencePoint[] | null>(null)
const draftPoints = computed(() => vertexPreview.value ?? props.editPoints)
const showInset = computed(() => layers.minimap && zoom.value > 1 && width.value > 0 && size.value.width >= 300)
function selectPerson(person: PersonnelPoint) {
  if (measuring.value) return
  dismissLocation()
  clearDestination()
  if (!slots.overlay) localId.value = person.id
  // 全屏选择也要同步页面并停止上一人的轨迹回放，详情抽屉留在普通视图中打开。
  if (expanded.value) emit('selectPerson', person, true)
  else emit('selectPerson', person)
}
watch(() => props.selectedPersonId, () => { localId.value = '' })
watch(() => props.editing, () => {
  vertexPreview.value = null
  if (measuring.value) toggleMeasure()
})
function handleKey(event: KeyboardEvent) {
  if (event.altKey || event.metaKey || event.ctrlKey) return
  if (event.key.startsWith('Arrow')) beginPan()
  if (event.key === '0' || event.key === 'Home') {
    event.preventDefault()
    return resetMap()
  }
  keydown(event)
}
function escape(event: KeyboardEvent) {
  if (!measuring.value) return
  event.preventDefault()
  toggleMeasure()
}
const targetPoints = computed(() => {
  if (props.editing && props.editPoints.length) return props.editPoints
  if (selectedPerson.value) return [selectedPerson.value]
  return props.fences.find(f => f.id === props.selectedFenceId)?.polygon ?? []
})
const targetLabel = computed(() => {
  if (!targetPoints.value.length) return ''
  if (props.editing) return '聚焦编辑区域'
  return selectedPerson.value ? '定位选中人员' : '聚焦选中围栏'
})
function locate() {
  clearDestination()
  if (props.track.length) {
    layers.track = true
    layers.fences = true
  }
  if (selectedPerson.value) layers.people = true
  else layers.fences = true
  focus(targetPoints.value)
}
function focusSafety(points: FencePoint[]) {
  if (position.value?.distance) layers.fences = true
  focusGroup(points)
}
defineExpose({ locate })
// 只响应选择变化，实时上报和轨迹回放不抢回用户手动平移的视野。
watch(() => props.selectedFenceId, (id, previous) => {
  if (previous && id && zoom.value > 1 && !highlight.value) locate()
})

const popupStyle = computed(() => {
  const person = selectedPerson.value
  if (!person) return { left: '0px', top: '0px' }
  const x = width.value * person.x / 100, y = height.value * person.y / 100
  const left = width.value * view.value.x - size.value.width / 2
  const top = height.value * view.value.y - size.value.height / 2
  // 优先把信息卡放在距离线的另一侧，靠近画布边缘时以卡片可见为先。
  const lineToRight = distance.value && distance.value.nearest.x > person.x
  const useLeft = x + 250 > left + size.value.width || (lineToRight && x - 250 >= left)
  const preferred = useLeft ? x - 244 : x + 22
  return {
    left: `${Math.max(left + 6, Math.min(preferred, left + size.value.width - 228))}px`,
    top: `${Math.max(top + 8, Math.min(y - 48, top + size.value.height - 248))}px`,
  }
})

/** 围栏名称用 HTML 写，字号不跟着平面图缩放；落点见 fenceMapLabel.ts。 */
const visibleFences = computed(() => layers.fences
  ? props.fences.filter(fence => !props.editing || fence.id !== props.selectedFenceId)
  : [])
const fenceLabels = computed(() => visibleFences.value
  .map((fence) => ({ fence, anchor: fenceLabelAnchor(fence) }))
  .filter((item): item is { fence: FenceRecord; anchor: FenceLabelAnchor } => item.anchor !== null))
/** 编辑预览的名称：不足三个点时围栏还没闭合，不写。 */
const previewAnchor = computed(() => (draftPoints.value.length >= 3
  ? fenceLabelAnchor({ id: '', polygon: draftPoints.value })
  : null))
const trackPaths = computed(() => {
  const paths: string[][] = []
  for (const point of props.track) {
    if (!paths.length || point.breakBefore) paths.push([])
    paths.at(-1)!.push(toPlanView(point.x, point.y).join(','))
  }
  return paths.filter(path => path.length > 1).map(path => path.join(' '))
})
const trackNodes = computed(() => props.track.map((point) => toPlanView(point.x, point.y)))

function selectFence(event: MouseEvent, fence: FenceRecord) {
  if (props.editing || measuring.value) return
  event.stopPropagation()
  clearDestination()
  emit('selectFence', fence)
}

function addPoint(event: MouseEvent): void {
  if (!props.editing && !measuring.value) return
  event.stopPropagation()
  const bounds = (event.currentTarget as HTMLElement).getBoundingClientRect()
  if (!bounds.width || !bounds.height) return
  const x = (event.clientX - bounds.left) / bounds.width * 100
  const y = (event.clientY - bounds.top) / bounds.height * 100
  if (measuring.value) {
    if (x >= 0 && x <= 100 && y >= 0 && y <= 100) measure({ x, y })
    return
  }
  // 加点和拖动顶点共用同一套 CAD 屏幕像素吸附，缩放后仍保持同一视觉阈值。
  const point = { x: Math.max(0, Math.min(100, x)), y: Math.max(0, Math.min(100, y)) }
  emit('mapPoint', snapFencePoint(point, bounds, props.snapMode, props.snapThresholdPx)?.point ?? point)
}
</script>

<template>
  <Teleport :to="fallback ?? 'body'" :disabled="!fallback">
    <div ref="canvas" class="shared-map-canvas" :data-theme="theme ?? 'light'"
      :class="{ 'is-editing': editing, 'is-dragging': dragging, 'is-measuring': measuring, 'hide-labels': !layers.labels, 'has-inset': showInset }"
      :style="{ '--site-plan-ratio': PLAN_RATIO }" @keydown.esc="escape"
    >
      <div
        ref="surface" class="shared-map__surface" role="group" tabindex="0" aria-label="站场地图"
        aria-description="滚轮或加减键缩放，左键拖动或方向键平移，按 0 回到全图"
        @wheel="wheel" @keydown.self="handleKey" @click.capture="guardClick"
        @pointerdown="start" @pointermove="drag" @pointerup="end" @pointercancel="end"
        @pointerleave="end" @lostpointercapture="end"
      >
        <div class="shared-map__viewport" :style="planStyle" @click="addPoint">
          <SitePlanLayer />
          <MapRiskLayer v-if="layers.risks" :visible-fences="visibleFences" :selected="risk?.id" />

          <svg class="map-vector-layer" :viewBox="`0 0 100 ${sitePlan.viewHeight}`" aria-label="站场电子围栏">
            <FencePolygon
              v-for="fence in visibleFences"
              :key="fence.id"
              :points="fence.polygon"
              :buffer-distance="fence.bufferDistance"
              :view-height="sitePlan.viewHeight"
              :tone="fence.tone"
              :data-active="dataAvailable && fence.status === '已生效'"
              :selected="(destination?.kind === 'fence' ? destination.id : selectedFenceId) === fence.id"
              @click="selectFence($event, fence)"
            />
            <polyline v-for="(path, index) in (layers.track ? trackPaths : [])" :key="index" class="track-path" :points="path" />
            <circle
              v-for="(point, index) in (layers.track ? trackNodes : [])"
              :key="`track-${index}`"
              class="track-node"
              :class="{ 'is-passed': index <= trackIndex }"
              :cx="point[0]"
              :cy="point[1]"
              r="0.26"
            />
            <FencePolygon
              v-if="draftPoints.length"
              :points="draftPoints"
              :buffer-distance="editBufferDistance"
              :view-height="sitePlan.viewHeight"
              tone="temporary"
              preview
            />
          </svg>

          <span
            v-for="{ fence, anchor } in fenceLabels"
            :key="`fence-label-${fence.id}`"
            class="fence-label"
            :class="[`is-${anchor.side}`, `is-${anchor.align}`, { 'is-selected': (destination?.kind === 'fence' ? destination.id : selectedFenceId) === fence.id }]"
            :style="{ left: `${anchor.x}%`, top: `${anchor.y}%` }"
          >{{ fenceMapLabel(fence) }}<small class="fence-status"> · {{ dataAvailable ? fence.status || '未知' : '待刷新' }}</small></span>
          <span
            v-if="previewAnchor"
            class="fence-label is-preview"
            :class="[`is-${previewAnchor.side}`, `is-${previewAnchor.align}`]"
            :style="{ left: `${previewAnchor.x}%`, top: `${previewAnchor.y}%` }"
          >围栏编辑预览</span>

          <svg v-if="distance && position" class="map-distance" viewBox="0 0 100 100" preserveAspectRatio="none" aria-hidden="true">
            <line :x1="position.person.x" :y1="position.person.y" :x2="distance.nearest.x" :y2="distance.nearest.y" vector-effect="non-scaling-stroke" />
          </svg>
          <i v-if="distance" class="map-distance-end" :style="{ left: `${distance.nearest.x}%`, top: `${distance.nearest.y}%` }" aria-hidden="true"></i>
          <MapPeopleLayer v-if="layers.people && people.length" :inert="measuring" :people="people" :selected-id="selectedPerson?.id"
            :data-available="dataAvailable" :playback="!!track.length"
            :width="width" :height="height" @select="selectPerson" @focus="focusGroup" />
          <template v-if="showEquipment && layers.equipment">
            <EquipmentMarker v-for="item in equipment" :key="item.id" :equipment="item" />
          </template>
          <FenceVertexHandles
            v-if="editing && !measuring"
            :points="editPoints"
            :snap-mode="snapMode"
            :snap-threshold-px="snapThresholdPx"
            :selected-index="selectedVertexIndex"
            @preview="vertexPreview = $event; emit('previewPoints', $event)"
            @move="emit('movePoint', $event)"
            @select="emit('selectVertex', $event)"
            @invalid="emit('invalidVertexMove', $event)"
          />
          <MapSearchHighlight v-if="destination && !risk" :target="destination" />
          <MapAlertContext v-if="highlight?.context" :context="highlight.context" />
          <MapAnnotations v-if="marks.length || highlight" :marks="marks" :location="highlight" />
          <slot v-if="layers.people && !measuring && !highlight && !following && !destination" name="overlay" :popup-style="popupStyle" />
        </div>
      </div>

      <MapControls :zoom="zoom" :max-zoom="maxZoom" :target="targetLabel" @step="step" @reset="resetMap" @locate="locate" />
      <MapNavigator :risks-visible="layers.risks" :totals="totals" :data-available="dataAvailable" :people="people" :equipment="showEquipment ? equipment : []" :fences="fences" :area-code="areaCode"
        @choose="navigate" @reset="resetMap" />
      <MapTools :layers="layers" :available="available" :expanded="expanded" :measuring="measuring"
        :follow-name="layers.people ? selectedPerson?.name ?? '' : ''" :following="following"
        @toggle-layer="toggleLayer" @measure="toggleMeasure" @fullscreen="toggleFullscreen" @follow="toggleFollow" @capture="exporter?.open()" />
      <MapExportDialog ref="exporter" :surface="surface" :caption="snapshotCaption" :ruler="ruler" :has-people="layers.people && !!people.length" />
      <MapOverviewInset v-if="showInset" :view="view" :size="size" :width="width" :height="height" @center="beginPan(); jump($event)" />
      <div v-if="measuring" class="map-edit-hint" @click.stop>
        <output>测距 · {{ measureText }}</output>
        <button v-if="marks.length" type="button" @click="marks = []">重测</button>
        <button type="button" @click="toggleMeasure">结束测距</button>
      </div>
      <div v-else-if="editing" class="map-edit-hint" @click.stop>
        单击加点 · 拖动顶点调整 · {{ editPoints.length }} 点 · {{ snapMode === 'free' ? '自由' : snapMode === 'auto' ? 'CAD 顶点/边吸附' : `CAD ${snapMode === 'vertex' ? '顶点' : '边'}吸附` }}
        <button v-if="canUndo || editPoints.length" type="button" @click="emit('undoPoint')">撤销上一步</button>
      </div>
      <div v-else-if="highlight" class="map-edit-hint map-alert-hint" @click.stop>
        <button type="button" @click="focusGroup(highlight.points)">{{ highlight.label }}</button>
        <button type="button" aria-label="取消告警定位" @click="dismissLocation">×</button>
      </div>
      <div v-else-if="risk && destination" class="map-edit-hint map-search-hint risk-hint" @click.stop>
        <button type="button" @click="focusGroup(destination.points)">
          <b>风险参考 · {{ risk.name }}</b>
          <span>{{ risk.note }}</span>
          <span>参考线不参与报警{{ linkedStatus ? ` · ${linkedStatus}` : '' }}</span>
        </button>
        <button type="button" aria-label="清除地图定位" @click="clearDestination">×</button>
      </div>
      <div v-else-if="destination" class="map-edit-hint map-search-hint" :class="{ 'is-person': destination.kind === 'person' }" @click.stop>
        <button type="button" :title="destination.name" @click="focusGroup(destination.points)">{{ destination.name }}<template v-if="areaCount"> · {{ areaCount.label }}</template></button>
        <button type="button" aria-label="清除地图定位" @click="clearDestination">×</button>
      </div>
      <div v-else-if="zoom === 1" class="map-gesture-hint">滚轮缩放 · 左键拖动</div>
      <MapSafetyInfo v-if="!measuring && (position || highlight?.context)" :position="position" :alert="highlight"
        :following="following" :playback="!!track.length" @focus="focusSafety" />
      <div v-if="ruler" class="map-ruler" :style="{ width: `${ruler.pixels}px` }">{{ ruler.metres }} 米</div>
      <div class="map-cad-status"><b>{{ sitePlan.coordinateVersion }}</b><span>按图生成 · 待现场标定</span></div>
      <div v-if="!showInset && (people.length || !dataAvailable)" class="map-meta"><span v-if="dataAvailable"><i></i>地图数据</span><span v-else>刷新失败 · 保留上次位置</span><b>人员 {{ people.length }} · 围栏 {{ fences.length }}</b></div>
    </div>
  </Teleport>
</template>
