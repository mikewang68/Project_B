import { watch, type Ref } from 'vue'

type Box = Pick<DOMRect, 'left' | 'top' | 'width' | 'height'>
const order = ['selected', 'danger', 'person', 'equipment', 'fence', 'key', 'major', 'minor'] as const
interface Label {
  box: Box
  kind: typeof order[number]
  anchor?: Box
}

const gap = 3
function overlaps(a: Box, b: Box, margin = 0) {
  return a.left < b.left + b.width + margin && b.left < a.left + a.width + margin
    && a.top < b.top + b.height + margin && b.top < a.top + a.height + margin
}

function positions({ box, anchor, kind }: Label): Box[] {
  const { left, top, width, height } = box
  const at = (x: number, y: number) => ({ left: x, top: y, width, height })
  if (anchor) {
    const x = anchor.left + (anchor.width - width) / 2
    const y = anchor.top + (anchor.height - height) / 2
    const below = anchor.top + anchor.height + gap, above = anchor.top - height - gap
    const right = anchor.left + anchor.width + gap, leftSide = anchor.left - width - gap
    return [at(x, below), at(x, above), at(right, y), at(leftSide, y),
      at(right, below), at(leftSide, below), at(right, above), at(leftSide, above)]
  }
  // 文字离开建筑太远会指向相邻建筑。只尝试原位和邻近一行，选中项多试一行。
  const step = height + gap, shift = Math.min(width / 2, 18)
  const choices = [box, at(left, top - step), at(left, top + step), at(left - shift, top), at(left + shift, top)]
  if (kind === 'selected') choices.push(at(left, top - 2 * step), at(left, top + 2 * step))
  return choices
}

/** 坐标统一为画布内 CSS 像素。图标、弹层和工具栏固定不动，返回结果与原文字顺序一致。 */
export function layoutMapLabels(bounds: Box, obstacles: Box[], labels: Label[]) {
  const occupied = obstacles.filter(box => overlaps(box, bounds, gap))
  const result = Array<Box | null>(labels.length).fill(null)
  const sorted = labels.map((label, index) => ({ label, index }))
    .sort((a, b) => order.indexOf(a.label.kind) - order.indexOf(b.label.kind))
  for (const { label, index } of sorted) {
    if (!overlaps(label.anchor ?? label.box, bounds)) continue
    const box = positions(label).find(b => b.left >= bounds.left && b.top >= bounds.top
      && b.left + b.width <= bounds.left + bounds.width && b.top + b.height <= bounds.top + bounds.height
      && !occupied.some(other => overlaps(b, other, gap)))
    if (box) {
      result[index] = box
      occupied.push(box)
    }
  }
  return result
}

const markerSelector = '.personnel-marker, .equipment-marker'
const obstacleSelector = [markerSelector, '.map-people__cluster', '.map-people__list', '.person-popup',
  '.map-annotations > span', '.fence-vertex-handle', '.map-distance-end', '.map-safety', '.map-safety-panel',
  '.map-alert-context__person', '.map-alert-context__equipment',
  '.map-navigator', '.map-find', '.map-controls', '.map-tools', '.layer-list', '.map-inset',
  '.map-cad-status', '.map-edit-hint', '.map-meta', '.map-gesture-hint', '.map-ruler'].join(', ')

function priority(node: HTMLElement): Label['kind'] {
  if (node.matches('.is-selected, .is-preview')) return 'selected'
  if (node.matches('.personnel-marker')) return node.dataset.state === 'danger' ? 'danger' : 'person'
  if (node.matches('.equipment-marker')) return 'equipment'
  if (node.matches('.fence-label')) return 'fence'
  if (node.matches('.site-plan__label--key')) return 'key'
  return node.matches('.site-plan__label--major') ? 'major' : 'minor'
}

function expanded(box: Box, by: number) {
  return { left: box.left - by, top: box.top - by, width: box.width + 2 * by, height: box.height + 2 * by }
}

function arrange(root: HTMLElement, viewport: HTMLElement) {
  const rect = root.getBoundingClientRect()
  if (!rect.width || !rect.height) return
  const width = root.clientWidth || rect.width, height = root.clientHeight || rect.height
  const sx = width / rect.width, sy = height / rect.height
  const bounds = { left: 0, top: 0, width, height }
  const zoom = Number(viewport.style.getPropertyValue('--map-zoom'))
  const showNames = zoom >= 1.5 && width >= 520 && height >= 260
  function measure(node: HTMLElement): Box {
    const r = node.getBoundingClientRect()
    return { left: (r.left - rect.left) * sx, top: (r.top - rect.top) * sy, width: r.width * sx, height: r.height * sy }
  }

  const obstacles: Box[] = []
  const labels: Label[] = []
  const updates: Array<() => void> = []
  const searchName = root.querySelector('.map-search-hint button[title]')?.getAttribute('title')
  const pins: Box[] = []
  let pin: Box | undefined
  for (const node of root.querySelectorAll<HTMLElement>('.map-search-pin, .map-location-pin')) {
    const box = measure(node)
    if (!box.width || !box.height) continue
    const halo = expanded(box, 8)
    pins.push(halo)
    if (node.matches('.map-search-pin')) pin = halo
  }
  obstacles.push(...pins)
  let matchedMarker = false

  // 先批量测量再写入。visibility:hidden 保留尺寸，扣除上次的独立位移即可得到原始落点。
  function collect(node: HTMLElement, kind: Label['kind'], anchor?: Box, scaleX = 1, scaleY = 1) {
    const rect = measure(node)
    if (!rect.width || !rect.height) return
    const [dx = 0, dy = 0] = node.style.translate.split(' ').map(value => parseFloat(value) || 0)
    const box = { ...rect, left: rect.left - dx * scaleX, top: rect.top - dy * scaleY }
    const index = labels.push(anchor ? { box, kind, anchor } : { box, kind }) - 1
    updates.push(() => {
      const placed = result[index]
      const x = placed ? (placed.left - box.left) / scaleX : 0
      const y = placed ? (placed.top - box.top) / scaleY : 0
      if (Math.abs(x - dx) > 0.01 || Math.abs(y - dy) > 0.01) node.style.translate = `${x}px ${y}px`
      const state = placed ? 'shown' : 'hidden'
      if (node.dataset.mapLabel !== state) node.dataset.mapLabel = state
    })
  }

  for (const node of root.querySelectorAll<HTMLElement>(obstacleSelector)) {
    const box = measure(node)
    if (!box.width || !box.height) continue
    obstacles.push(node.matches('.map-search-pin, .map-location-pin') ? expanded(box, 8) : box)
    if (!node.matches(markerSelector)) continue
    const tip = node.querySelector<HTMLElement>('.marker-tooltip')
    if (!tip) continue
    const active = node.matches(':hover, :focus-visible')
    if (!active && !showNames) {
      if (tip.dataset.mapLabel) updates.push(() => { delete tip.dataset.mapLabel; tip.style.removeProperty('translate') })
      continue
    }
    const target = pin && overlaps(box, pin) && tip.querySelector('b')?.textContent === searchName ? pin : null
    if (target) matchedMarker = true
    // 选中及悬停时按钮自身还有 scale，子元素位移需再换算一次。
    collect(tip, active || target ? 'selected' : priority(node), target ?? box,
      box.width / (node.offsetWidth || box.width), box.height / (node.offsetHeight || box.height))
  }
  for (const node of viewport.querySelectorAll<HTMLElement>('.fence-label, .site-plan__label')) {
    const searched = !matchedMarker && node.matches('.site-plan__label') && node.textContent === searchName
    collect(node, searched ? 'selected' : priority(node), searched && pin ? pin : undefined)
  }
  const result = layoutMapLabels(bounds, obstacles, labels)
  for (const update of updates) update()
}

export function useMapLabelLayout(canvas: Readonly<Ref<HTMLElement | null>>) {
  watch(canvas, (root, _, cleanup) => {
    if (!root) return
    const viewport = root.querySelector<HTMLElement>('.shared-map__viewport')
    if (!viewport) return
    let frame: number | undefined
    function schedule() {
      if (frame === undefined && !root?.classList.contains('is-dragging')) frame = requestAnimationFrame(run)
    }
    function run() {
      frame = undefined
      if (!root || !viewport || root.classList.contains('is-dragging')) return
      arrange(root, viewport)
      // 仅丢弃本次同步写入 translate 产生的记录，外部位置、层级和内容变化照常调度。
      mutations.takeRecords()
    }
    root.dataset.mapLayout = ''
    const mutations = new MutationObserver(schedule)
    mutations.observe(root, { subtree: true, childList: true, characterData: true,
      attributeFilter: ['class', 'style', 'data-state', 'open', 'title'] })
    const resize = typeof ResizeObserver !== 'undefined' ? new ResizeObserver(schedule) : null
    resize?.observe(root)
    resize?.observe(viewport)
    const events = ['pointerover', 'pointerout', 'focusin', 'focusout', 'transitionend', 'toggle']
    for (const name of events) root.addEventListener(name, schedule, true)
    window.addEventListener('resize', schedule)
    document.addEventListener('fullscreenchange', schedule)
    document.fonts?.addEventListener('loadingdone', schedule)
    schedule()
    cleanup(() => {
      if (frame !== undefined) cancelAnimationFrame(frame)
      resize?.disconnect()
      mutations.disconnect()
      for (const name of events) root.removeEventListener(name, schedule, true)
      window.removeEventListener('resize', schedule)
      document.removeEventListener('fullscreenchange', schedule)
      document.fonts?.removeEventListener('loadingdone', schedule)
      delete root.dataset.mapLayout
      for (const node of root.querySelectorAll<HTMLElement>('[data-map-label]')) {
        node.style.removeProperty('translate')
        delete node.dataset.mapLabel
      }
    })
  }, { immediate: true, flush: 'post' })
}
