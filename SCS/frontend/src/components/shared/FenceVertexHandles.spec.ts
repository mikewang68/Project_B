import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import type { FencePoint } from '@/types/fence'
import FenceVertexHandles from './FenceVertexHandles.vue'

const points: FencePoint[] = [
  { x: 10, y: 20 },
  { x: 80, y: 20 },
  { x: 80, y: 70 },
]
const bounds = { left: 100, top: 50, width: 400, height: 200, right: 500, bottom: 250 }

function render(initial = points) {
  const wrapper = mount(FenceVertexHandles, { props: { points: initial } })
  wrapper.element.parentElement!.getBoundingClientRect = () => bounds as DOMRect
  return wrapper
}

describe('FenceVertexHandles', () => {
  it('converts a drag into percent coordinates and commits one copied point array', async () => {
    const original = points.map((point) => ({ ...point }))
    const wrapper = render(original)
    await wrapper.setProps({ snapMode: 'free' })
    const handle = wrapper.findAll('.fence-vertex-handle')[1]!

    await handle.trigger('pointerdown', { button: 0, pointerId: 4, clientX: 420, clientY: 90 })
    await handle.trigger('pointermove', { pointerId: 4, clientX: 300, clientY: 150 })
    await handle.trigger('pointerup', { pointerId: 4, clientX: 300, clientY: 150 })

    expect(wrapper.emitted('preview')).toEqual([
      [[{ x: 10, y: 20 }, { x: 50, y: 50 }, { x: 80, y: 70 }]],
      [null],
    ])
    const moved = wrapper.emitted('move')?.[0]?.[0] as FencePoint[]
    expect(moved).toEqual([{ x: 10, y: 20 }, { x: 50, y: 50 }, { x: 80, y: 70 }])
    expect(moved).not.toBe(original)
    expect(original[1]).toEqual({ x: 80, y: 20 })
  })

  it('cancels a touch drag without committing and clears the preview', async () => {
    const wrapper = render()
    const handle = wrapper.find('.fence-vertex-handle')

    await handle.trigger('pointerdown', { button: 0, pointerId: 5, clientX: 140, clientY: 90 })
    await handle.trigger('pointermove', { pointerId: 5, clientX: 200, clientY: 130 })
    await handle.trigger('pointercancel', { pointerId: 5, clientX: 200, clientY: 130 })

    expect(wrapper.emitted('move')).toBeUndefined()
    expect(wrapper.emitted('preview')?.at(-1)).toEqual([null])
  })

  it('picks the closest of overlapping handles and preserves the grab offset after zoom', async () => {
    const wrapper = render([{ x: 10, y: 20 }, { x: 12, y: 20 }])
    const handle = wrapper.findAll('button')[1]!
    await handle.trigger('pointerdown', { pointerId: 3, button: 0, clientX: 141, clientY: 90 })
    wrapper.element.parentElement!.getBoundingClientRect = () => new DOMRect(-100, -50, 800, 400)
    await handle.trigger('pointerup', { pointerId: 3, clientX: 301, clientY: 350 })
    expect(wrapper.emitted('move')).toEqual([[[{ x: 50, y: 100 }, { x: 12, y: 20 }]]])
  })

  it('does not pass clicks or drags to the map and leaves Tab available', async () => {
    const wrapper = render()
    const handle = wrapper.get('button')
    const bubbled: string[] = []
    for (const type of ['pointerdown', 'pointermove', 'pointerup', 'click']) {
      wrapper.element.parentElement!.addEventListener(type, () => bubbled.push(type))
      await handle.trigger(type, { button: 0, pointerId: 2, clientX: 144, clientY: 93 })
    }
    expect(bubbled).toEqual([])
    expect(wrapper.emitted('move')).toBeUndefined()
    const tab = new KeyboardEvent('keydown', { key: 'Tab', cancelable: true })
    handle.element.dispatchEvent(tab)
    expect(tab.defaultPrevented).toBe(false)
  })

  it.each(['Escape', 'lostpointercapture', 'unmount'])('discards the preview on %s', async reason => {
    const wrapper = render()
    const handle = wrapper.get('button')
    await handle.trigger('pointerdown', { button: 0, pointerId: 5, clientX: 140, clientY: 90 })
    await handle.trigger('pointermove', { pointerId: 5, clientX: 200, clientY: 130 })
    if (reason === 'unmount') wrapper.unmount()
    else {
      if (reason === 'Escape') await handle.trigger('keydown', { key: 'Escape' })
      else await handle.trigger(reason, { pointerId: 5 })
      await handle.trigger('pointerup', { pointerId: 5, clientX: 200, clientY: 130 })
    }
    expect(wrapper.emitted('move')).toBeUndefined()
    expect(wrapper.emitted('preview')?.at(-1)).toEqual([null])
  })

  it('moves a focused vertex with arrow keys without mutating props', async () => {
    const original = points.map((point) => ({ ...point }))
    const wrapper = render(original)
    await wrapper.find('.fence-vertex-handle').trigger('keydown', { key: 'ArrowRight' })

    expect(wrapper.emitted('move')?.[0]?.[0]).toEqual([
      { x: 10.1, y: 20 },
      { x: 80, y: 20 },
      { x: 80, y: 70 },
    ])
    expect(original).toEqual(points)
  })
})
