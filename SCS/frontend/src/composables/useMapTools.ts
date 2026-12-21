import { computed, reactive, shallowRef, watch, type ComputedRef } from 'vue'
import { sitePlan } from '@/generated/sitePlan'
import { isMapPoint } from '@/adapters/overview'
import type { FencePoint } from '@/types/fence'
import type { PersonnelPoint } from '@/types/overview'
import type { MapLayer, MapLayers, MapLocation } from '@/types/mapLocation'
import type { useMapViewport } from './useMapViewport'

const { x_min, x_max, y_min, y_max } = sitePlan.window
export function planDistance(a: FencePoint, b: FencePoint) {
  return Math.hypot((a.x - b.x) * (x_max - x_min), (a.y - b.y) * (y_max - y_min)) / 100
}

export function useMapTools(
  viewport: ReturnType<typeof useMapViewport>,
  selected: ComputedRef<PersonnelPoint | undefined>,
  location: () => MapLocation | null | undefined,
) {
  const { zoom, center, focus, dragging, width } = viewport
  const layers = reactive<MapLayers>({ people: true, equipment: true, collision: true, fences: true, railTracks: false, risks: true, labels: true, track: true, minimap: true })
  function toggleLayer(key: MapLayer) { layers[key] = !layers[key] }
  const measuring = shallowRef(false)
  const marks = shallowRef<FencePoint[]>([])
  const following = shallowRef(false)
  const dismissedKey = shallowRef<string>()
  const highlight = computed(() => {
    const target = location()
    if (!target || target.key === dismissedKey.value || !target.points.length || !target.points.every(isMapPoint)) return null
    return target
  })
  function dismissLocation() { dismissedKey.value = location()?.key }
  const measureText = computed(() => {
    const [a, b] = marks.value
    if (!a) return '点击起点'
    if (!b) return '点击终点'
    return `${planDistance(a, b).toFixed(2)} 米`
  })
  function measure(point: FencePoint) {
    marks.value = marks.value.length === 1 ? [...marks.value, point] : [point]
  }
  function toggleMeasure() {
    measuring.value = !measuring.value
    marks.value = []
    following.value = false
  }
  function toggleFollow() {
    if (following.value) { following.value = false; return }
    if (!selected.value) return
    if (measuring.value) toggleMeasure()
    dismissLocation()
    layers.people = true
    following.value = true
    focus([selected.value])
  }
  watch(() => selected.value?.id, () => { following.value = false })
  watch([() => layers.people, dragging, zoom], ([visible, panning, scale]) => {
    if (!visible || panning || scale <= 1) following.value = false
  })
  watch([() => selected.value?.x, () => selected.value?.y, zoom], () => {
    if (following.value && selected.value) center(selected.value)
  })
  function jump(point: FencePoint) {
    following.value = false
    center(point)
  }
  function focusGroup(points: FencePoint[]) {
    following.value = false
    focus(points)
  }
  // 同一请求只在首次有有效坐标且画布可见时聚焦。之后高亮随数据更新，视野由用户控制。
  let focusedKey: string | undefined
  watch([() => highlight.value?.key, () => width.value > 0], ([, ready]) => {
    const target = highlight.value
    if (!ready || !target || target.key === focusedKey) return
    focusedKey = target.key
    if (measuring.value) toggleMeasure()
    focusGroup(target.points)
  }, { immediate: true })
  return { layers, toggleLayer, measuring, marks, measureText, measure, toggleMeasure, following, toggleFollow,
    highlight, dismissLocation, jump, focusGroup }
}
