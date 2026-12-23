import { computed, onBeforeUnmount, onMounted, shallowRef, type Ref } from 'vue'
import { PLAN_METRES_PER_UNIT, PLAN_RATIO } from '@/adapters/sitePlan'

interface Point { x: number; y: number }
interface View extends Point { zoom: number }
const overview: View = { zoom: 1, x: 0.5, y: 0.5 }
const maxZoom = 16
const clamp = (n: number, min: number, max: number) => Math.min(max, Math.max(min, n))
const distance = (a: Point, b: Point) => Math.hypot(a.x - b.x, a.y - b.y)

/** 中心点用平面图宽高的比例表示。缩放后至少覆盖原来的全图区域，保留原始留白供上下拖动。 */
function bounded(zoom: number, x: number, y: number): View {
  const edge = 0.5 / zoom
  return { zoom, x: clamp(x, edge, 1 - edge), y: clamp(y, edge, 1 - edge) }
}

export function useMapViewport(surface: Readonly<Ref<HTMLElement | null>>) {
  const view = shallowRef(overview)
  const dragging = shallowRef(false)
  const size = shallowRef({ width: 0, height: 0 })
  const zoom = computed(() => view.value.zoom)
  const width = computed(() => Math.min(size.value.width, size.value.height * PLAN_RATIO) * zoom.value)
  const height = computed(() => width.value / PLAN_RATIO)
  const planStyle = computed(() => ({
    '--map-zoom': zoom.value,
    '--map-unit': width.value ? 100 / width.value : 0.1,
    transform: `translate(${-100 * view.value.x}%, ${-100 * view.value.y}%)`,
  }))
  const ruler = computed(() => {
    const pxPerMetre = width.value / (100 * PLAN_METRES_PER_UNIT)
    if (!pxPerMetre) return null
    const metres = [500, 200, 100, 50, 20, 10, 5, 2, 1].find(n => n * pxPerMetre <= 88) ?? 1
    return { metres, pixels: metres * pxPerMetre }
  })

  let observer: ResizeObserver | undefined
  onMounted(() => {
    if (!surface.value) return
    size.value = { width: surface.value.clientWidth, height: surface.value.clientHeight }
    if (typeof ResizeObserver === 'undefined') return
    observer = new ResizeObserver(([entry]) => {
      if (entry) size.value = entry.contentRect
    })
    observer.observe(surface.value)
  })
  onBeforeUnmount(() => {
    observer?.disconnect()
    clearTimeout(suppressTimer)
  })

  // 以画布中心为原点，使用屏幕实际像素，兼容安全大屏外层的 scale()。
  function position(event: MouseEvent, rect: DOMRect): Point {
    return { x: event.clientX - rect.left - rect.width / 2, y: event.clientY - rect.top - rect.height / 2 }
  }

  function move(from: Point, to: Point, factor: number, rect: DOMRect) {
    const base = Math.min(rect.width, rect.height * PLAN_RATIO)
    if (!base) return
    const current = view.value
    const next = clamp(current.zoom * factor, 1, maxZoom)
    // 让 from 下的同一个 CAD 点落在 to 下；单指拖动时倍率为 1。
    view.value = bounded(next,
      current.x + (from.x / current.zoom - to.x / next) / base,
      current.y + (from.y / current.zoom - to.y / next) * PLAN_RATIO / base)
  }

  function center(point: Point) {
    view.value = bounded(zoom.value, point.x / 100, point.y / 100)
  }
  function reset() { view.value = overview }
  function restore(saved: View) {
    if (![saved.zoom, saved.x, saved.y].every(Number.isFinite)) return reset()
    view.value = bounded(clamp(saved.zoom, 1, maxZoom), saved.x, saved.y)
  }
  function step(factor: number) {
    view.value = bounded(clamp(zoom.value * factor, 1, maxZoom), view.value.x, view.value.y)
  }
  function focus(points: Point[]) {
    if (!points.length || !width.value) return
    const xs = points.map(p => p.x / 100), ys = points.map(p => p.y / 100)
    const left = Math.min(...xs), right = Math.max(...xs), top = Math.min(...ys), bottom = Math.max(...ys)
    const fit = Math.min(size.value.width / ((right - left) * width.value), size.value.height / ((bottom - top) * height.value))
    const target = points.length === 1
      ? Math.max(4, Math.min(8, zoom.value))
      : clamp(fit * zoom.value * 0.65, 1, 12)
    view.value = bounded(target, (left + right) / 2, (top + bottom) / 2)
  }

  function wheel(event: WheelEvent) {
    if (event.ctrlKey || event.metaKey || !event.deltaY || !surface.value) return
    if (zoom.value === 1 && event.deltaY > 0) return
    event.preventDefault()
    const rect = surface.value.getBoundingClientRect()
    const anchor = position(event, rect)
    const unit = event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? rect.height : 1
    move(anchor, anchor, 2 ** clamp(-event.deltaY * unit / 320, -1, 1), rect)
  }

  const pointers = new Map<number, Point>()
  let suppressClick = false
  let suppressTimer: ReturnType<typeof setTimeout> | undefined
  function start(event: PointerEvent) {
    if (event.button !== 0 || !surface.value || pointers.size >= 2) return
    if (!pointers.size) {
      clearTimeout(suppressTimer)
      suppressClick = false
    }
    pointers.set(event.pointerId, position(event, surface.value.getBoundingClientRect()))
    // 单击仍要由原来的人员按钮或围栏接收，越过拖动阈值后才捕获。
    if (pointers.size === 2) capture()
  }
  function capture() {
    clearTimeout(suppressTimer)
    dragging.value = true
    suppressClick = true
    for (const id of pointers.keys()) surface.value?.setPointerCapture?.(id)
  }
  function drag(event: PointerEvent) {
    const previous = pointers.get(event.pointerId)
    if (!previous || !surface.value) return
    if (!event.buttons && event.pointerType === 'mouse') return end(event)
    const rect = surface.value.getBoundingClientRect()
    const next = position(event, rect)
    if (!dragging.value) {
      if (distance(previous, next) < 4) return
      capture()
    }
    const other = [...pointers.values()].find(p => p !== previous)
    if (other) {
      const mid = (p: Point) => ({ x: (other.x + p.x) / 2, y: (other.y + p.y) / 2 })
      move(mid(previous), mid(next), Math.max(1, distance(next, other)) / Math.max(1, distance(previous, other)), rect)
    } else {
      move(previous, next, 1, rect)
    }
    pointers.set(event.pointerId, next)
  }
  function end(event: PointerEvent) {
    if (event.type === 'lostpointercapture' && event.target !== surface.value) return
    if (event.type === 'pointerleave' && dragging.value) return
    pointers.delete(event.pointerId)
    if (!pointers.size) {
      dragging.value = false
      if (suppressClick) {
        clearTimeout(suppressTimer)
        suppressTimer = setTimeout(() => { suppressClick = false }, 0)
      }
    }
  }
  function guardClick(event: MouseEvent) {
    if (!suppressClick || event.detail === 0) return
    if ((event.target as Element | null)?.closest?.('.person-popup')) {
      suppressClick = false
      return
    }
    suppressClick = false
    event.preventDefault()
    event.stopPropagation()
  }
  function keydown(event: KeyboardEvent) {
    if (event.altKey || event.metaKey || event.ctrlKey) return
    const dx = 48 / width.value, dy = 48 / height.value
    const { x, y, zoom } = view.value
    switch (event.key) {
      case '+': case '=': step(1.5); break
      case '-': step(1 / 1.5); break
      case 'Home': case '0': reset(); break
      case 'ArrowLeft': view.value = bounded(zoom, x - dx, y); break
      case 'ArrowRight': view.value = bounded(zoom, x + dx, y); break
      case 'ArrowUp': view.value = bounded(zoom, x, y - dy); break
      case 'ArrowDown': view.value = bounded(zoom, x, y + dy); break
      default: return
    }
    event.preventDefault()
  }
  return { zoom, maxZoom, planStyle, dragging, ruler, size, width, height, view, reset, restore, step, focus, center,
    wheel, start, drag, end, guardClick, keydown }
}
