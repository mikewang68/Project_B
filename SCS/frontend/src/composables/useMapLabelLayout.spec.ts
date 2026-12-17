import { mount } from '@vue/test-utils'
import { h, shallowRef } from 'vue'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { layoutMapLabels, useMapLabelLayout } from './useMapLabelLayout'

const box = (left: number, top: number, width: number, height: number) => ({ left, top, width, height })

describe('layoutMapLabels', () => {
  it('按优先级竞争同一处空位，同级保留渲染顺序', () => {
    const bounds = box(0, 0, 80, 20)
    const kinds = ['selected', 'danger', 'person', 'equipment', 'fence', 'key', 'major', 'minor'] as const
    for (const [i, kind] of kinds.entries()) {
      const labels = kinds.slice(i).reverse().map(kind => ({ kind, box: bounds }))
      const placed = layoutMapLabels(bounds, [], [...labels, { kind, box: bounds }])
      expect(placed.filter(Boolean)).toEqual([bounds])
      expect(placed[labels.length - 1]).toEqual(bounds)
    }
  })

  it('先换行避让，空间不足时只收起文字，腾出空间后恢复原落点', () => {
    const bounds = box(0, 0, 80, 42)
    const label = { kind: 'key' as const, box: box(0, 0, 80, 18) }
    const labels = [label, { kind: 'fence' as const, box: label.box }]
    expect(layoutMapLabels(bounds, [], labels)).toEqual([box(0, 21, 80, 18), label.box])
    expect(layoutMapLabels(bounds, [bounds], labels)).toEqual([null, null])
    expect(layoutMapLabels(bounds, [], [label])).toEqual([box(0, 0, 80, 18)])
  })

  it('优先保留实际图标和工具栏，屏外图标不向画布内投放文字', () => {
    const bounds = box(0, 0, 200, 120), marker = box(80, 40, 40, 40)
    const label = { kind: 'selected' as const, box: box(120, 40, 60, 20), anchor: marker }
    const obstacles = [marker, box(60, 80, 80, 40), box(60, 0, 80, 40)]
    expect(layoutMapLabels(bounds, obstacles, [label])).toEqual([box(123, 50, 60, 20)])
    expect(layoutMapLabels(bounds, obstacles, [{ ...label, anchor: box(-50, 40, 40, 40) }])).toEqual([null])
  })
})

let unmount: (() => void) | undefined
afterEach(() => {
  unmount?.()
  unmount = undefined
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

function setup(scale = 1) {
  const root = document.createElement('div')
  root.className = 'shared-map-canvas'
  const frame = vi.fn<(callback: FrameRequestCallback) => number>().mockReturnValue(7)
  const cancel = vi.fn(), disconnect = vi.fn(), observe = vi.fn()
  let resize = () => {}
  vi.stubGlobal('requestAnimationFrame', frame)
  vi.stubGlobal('cancelAnimationFrame', cancel)
  vi.stubGlobal('ResizeObserver', class {
    constructor(cb: () => void) { resize = cb }
    observe = observe
    disconnect = disconnect
  })
  function place(node: HTMLElement, rect: ReturnType<typeof box>, localScale = 1) {
    return vi.spyOn(node, 'getBoundingClientRect').mockImplementation(() => {
      const [x = 0, y = 0] = node.style.translate.split(' ').map(value => parseFloat(value) || 0)
      return new DOMRect(75 + (rect.left + x * localScale) * scale, 30 + (rect.top + y * localScale) * scale,
        rect.width * scale, rect.height * scale)
    })
  }
  function add(parent: HTMLElement, classes: string, rect: ReturnType<typeof box>, localScale = 1) {
    const node = document.createElement('div')
    node.className = classes
    parent.append(node)
    place(node, rect, localScale)
    return node
  }
  const size = box(0, 0, 800, 400)
  place(root, size)
  Object.defineProperties(root, { clientWidth: { get: () => size.width }, clientHeight: { get: () => size.height } })
  const viewport = add(root, 'shared-map__viewport', size)
  const wrapper = mount({ setup() {
    useMapLabelLayout(shallowRef(root))
    return () => h('div')
  } })
  unmount = () => wrapper.unmount()
  async function flush() {
    await Promise.resolve()
    expect(frame).toHaveBeenCalledTimes(1)
    const callback = frame.mock.calls[0]?.[0]
    frame.mockClear()
    callback?.(0)
    await Promise.resolve()
    expect(frame).not.toHaveBeenCalled()
  }
  return { root, viewport, size, add, flush, frame, cancel, observe, disconnect, resize: () => resize() }
}

describe('useMapLabelLayout', () => {
  it('合并同帧更新，拖动中不测量，结束后恢复，卸载时取消待处理帧并断开观察', async () => {
    const { root, viewport, add, flush, frame, cancel, observe, disconnect, resize } = setup()
    const building = add(viewport, 'site-plan__label', box(20, 10, 52, 14))
    const menu = add(root, 'map-find', box(0, 0, 300, 280))
    resize()
    window.dispatchEvent(new Event('resize'))
    await flush()
    expect(observe).toHaveBeenCalledWith(root)
    expect(observe).toHaveBeenCalledWith(viewport)
    expect(building.dataset.mapLabel).toBe('hidden')
    root.classList.add('is-dragging')
    viewport.style.transform = 'translate(-40%, -50%)'
    menu.remove()
    resize()
    await Promise.resolve()
    expect(frame).not.toHaveBeenCalled()
    root.classList.remove('is-dragging')
    await flush()
    expect(building.dataset.mapLabel).toBe('shown')
    document.dispatchEvent(new Event('fullscreenchange'))
    unmount?.()
    unmount = undefined
    expect(cancel).toHaveBeenCalledWith(7)
    expect(disconnect).toHaveBeenCalledOnce()
    expect(building.dataset.mapLabel).toBeUndefined()
    expect(building.style.translate).toBe('')
    frame.mockClear()
    window.dispatchEvent(new Event('resize'))
    viewport.style.left = '40%'
    await Promise.resolve()
    expect(frame).not.toHaveBeenCalled()
  })

  it('外层缩放和选中按钮放大时仍与图标对齐，重复重排不累加偏移，缩回全图或小屏收起短名', async () => {
    const { root, viewport, add, flush, resize, size } = setup(0.5)
    const marker = add(viewport, 'personnel-marker is-selected', box(200, 150, 40, 40))
    Object.defineProperties(marker, { offsetWidth: { value: 32 }, offsetHeight: { value: 32 } })
    const tip = add(marker, 'marker-tooltip', box(245, 145, 50, 20), 1.25)
    const fence = add(viewport, 'fence-label', box(195, 193, 50, 20))
    await flush()
    expect(tip.dataset.mapLabel).toBeUndefined()
    viewport.style.setProperty('--map-zoom', '2')
    await flush()
    const first = tip.getBoundingClientRect()
    expect(first.left).toBe(75 + 195 / 2)
    expect(first.top).toBe(30 + 193 / 2)
    expect(fence.getBoundingClientRect().top).toBeGreaterThan(first.bottom)
    resize()
    await flush()
    expect(tip.getBoundingClientRect().toJSON()).toEqual(first.toJSON())
    expect(marker.style.translate).toBe('')
    expect(marker.dataset.mapLabel).toBeUndefined()
    size.width = 380
    resize()
    await flush()
    expect(tip.dataset.mapLabel).toBeUndefined()
    expect(tip.style.translate).toBe('')
    size.width = 800
    viewport.style.setProperty('--map-zoom', '1')
    await flush()
    expect(tip.dataset.mapLabel).toBeUndefined()
    expect(root.hasAttribute('data-map-layout')).toBe(true)
  })

  it('搜索高亮名称优先挪到搜索圈外，取消定位后恢复原位', async () => {
    const { root, viewport, add, flush } = setup()
    const pin = add(viewport, 'map-search-pin', box(200, 150, 42, 42))
    const hint = add(root, 'map-edit-hint map-search-hint', box(550, 0, 200, 40))
    const button = document.createElement('button')
    button.title = '汽车衡'
    hint.append(button)
    const building = add(viewport, 'site-plan__label site-plan__label--minor', box(196, 164, 50, 14))
    building.textContent = '汽车衡'
    const fence = add(viewport, 'fence-label', box(196, 203, 50, 14))
    await flush()
    expect(building.getBoundingClientRect().top).toBe(pin.getBoundingClientRect().bottom + 11)
    expect(fence.getBoundingClientRect().top).toBeGreaterThan(building.getBoundingClientRect().bottom)
    pin.remove()
    hint.remove()
    await flush()
    expect(building.getBoundingClientRect().top).toBe(30 + 164)
    expect(fence.getBoundingClientRect().top).toBe(30 + 203)
  })

  it('危险人员优先于普通人员，选中围栏立即让同位置的短名换到上方', async () => {
    const { viewport, add, flush } = setup()
    viewport.style.setProperty('--map-zoom', '2')
    const person = add(viewport, 'personnel-marker', box(200, 150, 32, 32))
    const other = add(person, 'marker-tooltip', box(236, 145, 50, 16))
    const danger = add(viewport, 'personnel-marker', box(200, 150, 32, 32))
    danger.dataset.state = 'danger'
    const name = add(danger, 'marker-tooltip', box(236, 145, 50, 16))
    const fence = add(viewport, 'fence-label', box(191, 185, 50, 16))
    await flush()
    expect(name.getBoundingClientRect().top).toBe(30 + 185)
    expect(other.getBoundingClientRect().bottom).toBeLessThan(person.getBoundingClientRect().top)
    fence.classList.add('is-selected')
    await flush()
    expect(fence.getBoundingClientRect().top).toBe(30 + 185)
    expect(name.getBoundingClientRect().bottom).toBeLessThan(danger.getBoundingClientRect().top)
    expect(other.getBoundingClientRect().left).toBeGreaterThan(danger.getBoundingClientRect().right)
  })

  it.each(['personnel-marker', 'equipment-marker', 'map-people__cluster', 'map-location-pin', 'map-controls',
    'map-inset', 'map-tools', 'map-navigator', 'map-cad-status', 'map-people__list', 'person-popup'])('保留 %s 的占位及交互', async classes => {
    const { root, viewport, add, flush } = setup()
    const item = add(root, classes, box(100, 100, 100, 100))
    const label = add(viewport, 'site-plan__label site-plan__label--key', box(120, 140, 50, 12))
    await flush()
    expect(label.dataset.mapLabel).toBe('hidden')
    expect(item.dataset.mapLabel).toBeUndefined()
    expect(item.style.cssText).toBe('')
    item.remove()
    await flush()
    expect(label.dataset.mapLabel).toBe('shown')
  })
})
