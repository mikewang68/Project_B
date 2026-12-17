<script setup lang="ts">
import { computed, onBeforeUnmount, shallowRef, useTemplateRef, watch } from 'vue'
import type { FencePoint } from '@/types/fence'
import { SNAP_RADIUS_PX, snapFencePoint } from '@/components/fence/fenceGeometry'
import { validFenceBoundary } from '@/components/fence/fenceBoundary'
import type { SnapMode } from '@/components/fence/fenceGeometry'

const props = withDefaults(defineProps<{
  points: FencePoint[]
  snapMode?: SnapMode
  snapThresholdPx?: number
  selectedIndex?: number | null
}>(), { snapMode: 'auto', snapThresholdPx: SNAP_RADIUS_PX, selectedIndex: null })
const emit = defineEmits<{
  preview: [points: FencePoint[] | null]
  move: [points: FencePoint[]]
  select: [index: number]
  invalid: [message: string]
}>()

const layer = useTemplateRef<HTMLDivElement>('layer')
const drag = shallowRef<{
  id: number
  index: number
  offsetX: number
  offsetY: number
  clientX: number
  clientY: number
} | null>(null)
const preview = shallowRef<FencePoint[] | null>(null)
const visiblePoints = computed(() => preview.value ?? props.points)
const announcement = shallowRef('')

function planBounds() {
  const rect = layer.value?.parentElement?.getBoundingClientRect()
  return rect && rect.width > 0 && rect.height > 0 ? rect : null
}

function replacePoint(index: number, x: number, y: number): FencePoint[] {
  const point = { x: Math.max(0, Math.min(100, x)), y: Math.max(0, Math.min(100, y)) }
  return props.points.map((p, i) => i === index ? point : { ...p })
}

function snapPoint(point: FencePoint, rect: DOMRect): FencePoint {
  if (props.snapMode === 'free') return point
  return snapFencePoint(point, rect, props.snapMode, props.snapThresholdPx)?.point ?? point
}

function commit(index: number, next: FencePoint[]): void {
  const from = props.points[index], to = next[index]
  if (!from || !to || (from.x === to.x && from.y === to.y)) return
  if (next.length >= 3 && !validFenceBoundary(next)) {
    const message = '顶点移动未应用，围栏边界会自交、重合或越界'
    emit('invalid', message)
    announcement.value = message
    return
  }
  emit('move', next)
  announcement.value = `顶点 ${index + 1} 已调整，横向 ${to.x.toFixed(2)}%，纵向 ${to.y.toFixed(2)}%`
}

function startDrag(event: PointerEvent, index: number): void {
  if (event.button !== 0 || drag.value || event.isPrimary === false) return
  const rect = planBounds()
  if (!rect) return
  const x = event.clientX - rect.left, y = event.clientY - rect.top
  // 小围栏的点击区可能重叠，按屏幕距离取最近的顶点，等距时保留实际命中的按钮。
  const distance = (p: FencePoint) => Math.hypot(p.x * rect.width / 100 - x, p.y * rect.height / 100 - y)
  let nearest = index
  props.points.forEach((p, i) => {
    if (distance(p) < distance(props.points[nearest]!)) nearest = i
  })
  const point = props.points[nearest]!
  const target = event.currentTarget as HTMLButtonElement
  target.setPointerCapture?.(event.pointerId)
  layer.value?.querySelectorAll('button')[nearest]?.focus({ preventScroll: true })
  emit('select', nearest)
  drag.value = {
    id: event.pointerId, index: nearest, clientX: event.clientX, clientY: event.clientY,
    offsetX: x - point.x * rect.width / 100, offsetY: y - point.y * rect.height / 100,
  }
}

function dragPoints(event: PointerEvent): FencePoint[] | null {
  const active = drag.value
  if (!active || active.id !== event.pointerId) return null
  const rect = planBounds()
  if (!rect) return null
  const dx = event.clientX - active.clientX, dy = event.clientY - active.clientY
  if (Math.hypot(dx, dy) < 2) return props.points
  const point = snapPoint({
    x: (event.clientX - rect.left - active.offsetX) / rect.width * 100,
    y: (event.clientY - rect.top - active.offsetY) / rect.height * 100,
  }, rect)
  return replacePoint(active.index, point.x, point.y)
}

function moveDrag(event: PointerEvent): void {
  const next = dragPoints(event)
  if (!next) return
  preview.value = next === props.points ? null : next
  emit('preview', preview.value)
}

function cancelDrag(event?: PointerEvent): void {
  if (!drag.value || (event && event.pointerId !== drag.value.id)) return
  drag.value = null
  preview.value = null
  emit('preview', null)
}

function finishDrag(event: PointerEvent): void {
  const next = dragPoints(event)
  if (next && drag.value) commit(drag.value.index, next)
  cancelDrag(event)
}

function keyboardMove(event: KeyboardEvent, index: number): void {
  if (event.key === 'Escape' && drag.value) {
    event.preventDefault()
    event.stopPropagation()
    cancelDrag()
    return
  }
  const point = props.points[index]
  const step = event.shiftKey ? 0.5 : 0.1
  const delta = {
    ArrowLeft: { x: -step, y: 0 }, ArrowRight: { x: step, y: 0 },
    ArrowUp: { x: 0, y: -step }, ArrowDown: { x: 0, y: step },
  }[event.key]
  if (!point || !delta || event.ctrlKey || event.altKey || event.metaKey) return
  event.preventDefault()
  event.stopPropagation()
  emit('select', index)
  if (!drag.value) commit(index, replacePoint(index, point.x + delta.x, point.y + delta.y))
}

watch(() => props.points, () => cancelDrag())
onBeforeUnmount(() => cancelDrag())
</script>

<template>
  <div ref="layer" class="fence-vertex-handles" role="group" aria-label="围栏顶点">
    <button
      v-for="(point, index) in visiblePoints"
      :key="index"
      type="button"
      class="fence-vertex-handle"
      :class="{ 'is-active': drag?.index === index, 'is-selected': props.selectedIndex === index }"
      :style="{ left: `${point.x}%`, top: `${point.y}%` }"
      :aria-label="`围栏顶点 ${index + 1}，方向键移动`"
      aria-description="按住 Shift 加大步长，拖动时按 Escape 取消；吸附已按屏幕距离计算"
      @focus="emit('select', index)"
      @pointerdown.stop.prevent="startDrag($event, index)"
      @pointermove.stop="moveDrag"
      @pointerup.stop="finishDrag"
      @pointercancel.stop="cancelDrag"
      @lostpointercapture.stop="cancelDrag"
      @keydown="keyboardMove($event, index)"
      @click.stop
    />
    <span class="vertex-announcement" aria-live="polite">{{ announcement }}</span>
  </div>
</template>

<style scoped>
.fence-vertex-handles {
  position: absolute;
  inset: 0;
  z-index: 12;
  pointer-events: none;
}

.fence-vertex-handle {
  position: absolute;
  min-width: 24px;
  min-height: 24px;
  padding: 0;
  border: 0;
  border-radius: 50%;
  background: transparent;
  transform: translate(-50%, -50%);
  pointer-events: auto;
  cursor: grab;
  touch-action: none;
  -webkit-user-select: none;
  user-select: none;
}

.fence-vertex-handle::before {
  content: '';
  display: block;
  width: 6px;
  height: 6px;
  margin: auto;
  border: 2px solid var(--color-primary);
  border-radius: 50%;
  background: white;
  box-shadow: 0 1px 3px rgb(17 24 39 / 35%);
}

.fence-vertex-handle:focus-visible,
.fence-vertex-handle.is-active,
.fence-vertex-handle.is-selected {
  z-index: 1;
  outline: 2px solid #065a82;
  outline-offset: -3px;
}

.fence-vertex-handle.is-active { cursor: grabbing; }
.fence-vertex-handle.is-active::before,
.fence-vertex-handle.is-selected::before { background: var(--color-primary); }
.vertex-announcement { position: absolute; clip-path: inset(50%); width: 1px; height: 1px; overflow: hidden; }

@media (pointer: coarse) {
  .fence-vertex-handle { min-width: 32px; min-height: 32px; }
}
</style>
