import { mount } from '@vue/test-utils'
import { nextTick } from 'vue'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { sitePlan } from '@/generated/sitePlan'
import type { FencePoint, FenceRecord } from '@/types/fence'
import SafetyMapCanvas from './SafetyMapCanvas.vue'

/** 平面图视口在页面上的位置：宽 1330、高 420，正好是站场窗口的比例。 */
const viewportRect = {
  left: 100, top: 50, width: 1330, height: 420, right: 1430, bottom: 470, x: 100, y: 50,
  toJSON: () => ({}),
}

const rebarFence: FenceRecord = {
  id: 'FENCE-REBAR-HANDOVER', name: '钢筋库 07 跨交接区防撞电子围栏', kind: '危险区域', tone: 'danger',
  area: '龙门吊作业区', version: 'v1.1', status: '已生效', effectiveAt: '', expiresAt: '', teams: '', approver: '',
  edgeSynced: 4, edgeTotal: 4, polygon: [{ x: 32.6, y: 54.3 }, { x: 34.9, y: 54.3 }, { x: 34.9, y: 51.9 }, { x: 32.6, y: 51.9 }],
  nodes: [],
}

function render(props: InstanceType<typeof SafetyMapCanvas>['$props'] = {}, slots = {}) {
  const wrapper = mount(SafetyMapCanvas, { props: { editing: true, ...props }, slots, global: { stubs: { ElIcon: true } } })
  wrapper.get('.shared-map__viewport').element.getBoundingClientRect = () => viewportRect as DOMRect
  return wrapper
}

describe('SafetyMapCanvas', () => {
  it('shows the CAD plan instead of the hand-drawn sketch', () => {
    const wrapper = render({ editing: false })
    expect(wrapper.find('.site-plan').exists()).toBe(true)
    expect(wrapper.text()).toContain(sitePlan.coordinateVersion)
    expect(wrapper.text()).toContain('待现场标定')
    expect(wrapper.text()).not.toMatch(/装卸区 [AB]|龙门吊作业区|翻箱机作业区|临时施工区/)
  })

  it('keeps the explicit map theme on the canvas and defaults to light', () => {
    const light = render({ editing: false })
    expect(light.get('.shared-map-canvas').attributes('data-theme')).toBe('light')
    light.unmount()

    const dark = render({ editing: false, theme: 'dark' })
    expect(dark.get('.shared-map-canvas').attributes('data-theme')).toBe('dark')
  })

  it('turns a click on the plan into percent coordinates of the site window', async () => {
    const wrapper = render()
    // 平面图的正中间
    await wrapper.get('.shared-map__viewport').trigger('click', { clientX: 100 + 665, clientY: 50 + 210 })
    await wrapper.get('.shared-map__viewport').trigger('click', { clientX: 100 + 133, clientY: 50 + 42 })
    expect(wrapper.emitted('mapPoint')).toEqual([[{ x: 50, y: 50 }], [{ x: 10, y: 10 }]])
  })

  it('keeps clicked points on the plan', async () => {
    const wrapper = render()
    await wrapper.get('.shared-map__viewport').trigger('click', { clientX: 5000, clientY: -5000 })
    await wrapper.get('.shared-map__viewport').trigger('click', { clientX: 106.65, clientY: 467.9 })
    expect(wrapper.emitted('mapPoint')).toEqual([[{ x: 100, y: 0 }], [{ x: expect.closeTo(0.5), y: expect.closeTo(99.5) }]])
  })

  it('does not take points when not editing', async () => {
    const wrapper = render({ editing: false })
    await wrapper.get('.shared-map__viewport').trigger('click', { clientX: 765, clientY: 260 })
    expect(wrapper.emitted('mapPoint')).toBeUndefined()
  })

  it('does not draw a line across a gap in the history', () => {
    const track = [1, 2, 8, 9].map(x => ({ x, y: 10, time: '10:00', breakBefore: x === 8 }))
    const wrapper = render({ editing: false, track })
    expect(wrapper.findAll('.track-path')).toHaveLength(2)
    expect(wrapper.findAll('.track-node')).toHaveLength(4)
    wrapper.unmount()
  })

  it('labels known fences with their short map name', () => {
    const wrapper = render({ editing: false, fences: [rebarFence] })
    const label = wrapper.get('.fence-label')
    expect(label.text()).toBe('07 跨交接区 · 已生效')
    // 名称是 HTML，按平面图的百分比定位在围栏下沿外，字号不跟着平面图缩放
    expect(label.classes()).toEqual(expect.arrayContaining(['is-below', 'is-start']))
    expect((label.element as HTMLElement).style.left).toBe('32.85%')
    expect((label.element as HTMLElement).style.top).toBe(`${rebarFence.polygon[0]?.y}%`)
  })

  it('names the fence being drawn once three points close the outline', () => {
    const triangle: FencePoint[] = [{ x: 40, y: 40 }, { x: 50, y: 40 }, { x: 45, y: 50 }]
    expect(render({ editPoints: triangle.slice(0, 2) }).find('.fence-label.is-preview').exists()).toBe(false)
    const preview = render({ editPoints: triangle }).get('.fence-label.is-preview')
    expect(preview.text()).toBe('围栏编辑预览')
    expect(preview.classes()).toContain('is-below')
  })

  describe('map navigation', () => {
    afterEach(() => vi.restoreAllMocks())

    function interactive(props: InstanceType<typeof SafetyMapCanvas>['$props'] = {}) {
      vi.spyOn(Element.prototype, 'clientWidth', 'get').mockReturnValue(665)
      vi.spyOn(Element.prototype, 'clientHeight', 'get').mockReturnValue(400)
      const wrapper = render(props)
      const surface = wrapper.get('.shared-map__surface')
      surface.element.getBoundingClientRect = () => new DOMRect(0, 0, 665, 400)
      const plan = wrapper.get('.shared-map__viewport').element as HTMLElement
      const pointer = async (type: string, x: number, y: number, id = 1) => {
        const event = new MouseEvent(type, { bubbles: true, clientX: x, clientY: y, button: 0, buttons: 1 })
        Object.defineProperty(event, 'pointerId', { value: id })
        surface.element.dispatchEvent(event)
        await nextTick()
      }
      return { wrapper, surface, plan, pointer }
    }

    it('zooms around the pointer, updates the scale and resets to the whole plan', async () => {
      const { wrapper, surface, plan } = interactive({ editing: false })
      await nextTick()
      expect(wrapper.get('.map-ruler').text()).toBe('100 米')
      const wheel = new WheelEvent('wheel', { clientX: 199.5, clientY: 200, deltaY: -320, cancelable: true })
      surface.element.dispatchEvent(wheel)
      await nextTick()
      expect(wheel.defaultPrevented).toBe(true)
      expect(wrapper.get('.map-controls span').text()).toBe('200%')
      expect(plan.style.transform).toBe('translate(-40%, -50%)')
      expect(wrapper.get('.map-ruler').text()).toBe('50 米')
      await wrapper.get('[aria-label="回到全图"]').trigger('click')
      expect(plan.style.transform).toBe('translate(-50%, -50%)')
      expect(wrapper.get('[aria-label="缩小地图"]').attributes('disabled')).toBeDefined()
    })

    it('distinguishes dragging from adding a point, including over an existing fence', async () => {
      const { wrapper, surface, plan, pointer } = interactive({ fences: [rebarFence], snapMode: 'free' })
      surface.element.dispatchEvent(new WheelEvent('wheel', { clientX: 332.5, clientY: 200, deltaY: -320 }))
      await pointer('pointerdown', 200, 200)
      await pointer('pointermove', 333, 242)
      await pointer('pointerup', 333, 242)
      // CAD 的 viewHeight 只保留了三位小数。
      const offsets = plan.style.transform.match(/-?[\d.]+/g)?.map(Number)
      expect(offsets?.[0]).toBeCloseTo(-40, 4)
      expect(offsets?.[1]).toBeCloseTo(-40, 4)
      const polygon = wrapper.get('.fence-polygon polygon')
      polygon.element.dispatchEvent(new MouseEvent('click', { detail: 1, bubbles: true }))
      expect(wrapper.emitted('mapPoint')).toBeUndefined()
      plan.getBoundingClientRect = () => new DOMRect(-199.5, 32, 1330, 420)
      await pointer('pointerdown', 333, 200)
      await pointer('pointermove', 334, 201)
      await pointer('pointerup', 334, 201)
      polygon.element.dispatchEvent(new MouseEvent('click', { detail: 1, clientX: 332.5, clientY: 200, bubbles: true }))
      expect(wrapper.emitted('mapPoint')).toEqual([[{ x: 40, y: 40 }]])
      expect(wrapper.emitted('selectFence')).toBeUndefined()
    })

    it('keeps a pinch centered and cancels both pointers without adding a point', async () => {
      const { wrapper, pointer, plan } = interactive()
      await pointer('pointerdown', 232.5, 200)
      await pointer('pointerdown', 432.5, 200, 2)
      await pointer('pointermove', 132.5, 200)
      await pointer('pointermove', 532.5, 200, 2)
      expect(wrapper.get('.map-controls span').text()).toBe('200%')
      expect(plan.style.transform).toBe('translate(-50%, -50%)')
      await pointer('pointercancel', 132.5, 200)
      await pointer('pointerup', 532.5, 200, 2)
      expect(wrapper.classes()).not.toContain('is-dragging')
      plan.dispatchEvent(new MouseEvent('click', { detail: 1, bubbles: true }))
      expect(wrapper.emitted('mapPoint')).toBeUndefined()
    })

    it('keeps the view on refresh and supports focus, keyboard movement and zoom limits', async () => {
      const { wrapper, surface, plan } = interactive({ editing: false, selectedFenceId: rebarFence.id, fences: [rebarFence] })
      await wrapper.get('[aria-label="聚焦选中围栏"]').trigger('click')
      expect(wrapper.get('.map-controls span').text()).toBe('1200%')
      await surface.trigger('keydown', { key: 'ArrowRight' })
      const moved = plan.style.transform
      await wrapper.setProps({ fences: [{ ...rebarFence }] })
      expect(plan.style.transform).toBe(moved)
      await surface.trigger('keydown', { key: '+' })
      expect(wrapper.get('[aria-label="放大地图"]').attributes('disabled')).toBeDefined()
      await surface.trigger('keydown', { key: '0' })
      expect(wrapper.get('.map-controls span').text()).toBe('100%')
      expect(plan.style.transform).toBe('translate(-50%, -50%)')
    })

    it('passes page scrolling through at full extent and preserves browser zoom shortcuts', () => {
      const { surface } = interactive()
      for (const options of [{ deltaY: 80 }, { deltaY: -120, ctrlKey: true }]) {
        const wheel = new WheelEvent('wheel', { ...options, cancelable: true })
        surface.element.dispatchEvent(wheel)
        expect(wheel.defaultPrevented).toBe(false)
      }
    })

    it('keeps a normal marker click but suppresses a click after dragging the marker', async () => {
      const person = { id: 'P-1', name: '巡检员', team: '一班', area: '钢筋库', x: 30, y: 50,
        battery: 90, status: '在线', state: 'normal', risk: '正常' } as const
      const { wrapper, pointer } = interactive({ editing: false, people: [person] })
      const marker = wrapper.get('.personnel-marker').element
      await pointer('pointerdown', 200, 200)
      await pointer('pointermove', 256, 260)
      await pointer('pointerup', 256, 260)
      marker.dispatchEvent(new MouseEvent('click', { detail: 1, bubbles: true }))
      expect(wrapper.emitted('selectPerson')).toBeUndefined()
      await pointer('pointerdown', 200, 200)
      await pointer('pointerup', 200, 200)
      marker.dispatchEvent(new MouseEvent('click', { detail: 1, bubbles: true }))
      expect(wrapper.emitted('selectPerson')).toEqual([[person]])
    })

    const person = { id: 'P-2', name: '测试员', team: '一班', area: '钢筋库', x: 30, y: 50,
      battery: 90, status: '在线', state: 'normal', risk: '正常' } as const

    it('switches layers independently and keeps draft geometry while hiding fences', async () => {
      const { wrapper } = interactive({ people: [person], fences: [rebarFence], editPoints: rebarFence.polygon,
        equipment: [{ id: 'C', name: '门吊', type: 'crane', state: 'normal', x: 70, y: 20 }],
        track: [{ x: 30, y: 50, time: '1' }, { x: 31, y: 51, time: '2' }] })
      await wrapper.get('summary').trigger('click')
      for (const [name, selector] of [['人员', '.personnel-marker'], ['设备', '.equipment-marker'],
        ['电子围栏', '.fence-polygon:not(.is-preview)'], ['人员轨迹', '.track-path']] as const) {
        const label = wrapper.findAll('.layer-list label').find(l => l.text() === name)!
        expect(wrapper.find(selector).exists()).toBe(true)
        await label.get('input').setValue(false)
        expect(wrapper.find(selector).exists()).toBe(false)
        expect(wrapper.find('.fence-polygon.is-preview').exists()).toBe(true)
        await label.get('input').setValue(true)
        expect(wrapper.find(selector).exists()).toBe(true)
      }
      await wrapper.findAll('.layer-list label').find(l => l.text() === '建筑名称')!.get('input').setValue(false)
      expect(wrapper.get('.shared-map-canvas').classes()).toContain('hide-labels')
    })

    it('measures CAD metres on both axes without touching the fence draft', async () => {
      const { wrapper } = interactive({ editPoints: rebarFence.polygon })
      await wrapper.get('[aria-label="测距"]').trigger('click')
      const plan = wrapper.get('.shared-map__viewport')
      await plan.trigger('click', { clientX: 100, clientY: 50 })
      await plan.trigger('click', { clientX: 130, clientY: 90 })
      expect(wrapper.get('output').text()).toContain('50.00 米')
      expect(wrapper.emitted('mapPoint')).toBeUndefined()
      expect(wrapper.find('.map-annotations line').exists()).toBe(true)
      await wrapper.get('[aria-label="放大地图"]').trigger('click')
      expect(wrapper.get('output').text()).toContain('50.00 米')
      await wrapper.get('.shared-map__surface').trigger('keydown', { key: 'Escape' })
      expect(wrapper.find('output').exists()).toBe(false)
      expect(wrapper.find('.fence-polygon.is-preview').exists()).toBe(true)
    })

    it('follows selected positions until a manual pan and displays the visible inset', async () => {
      const { wrapper, plan, pointer } = interactive({ editing: false, people: [person], selectedPersonId: person.id })
      await wrapper.get('[aria-label="跟随测试员"]').trigger('click')
      expect(wrapper.get('.map-controls span').text()).toBe('400%')
      expect(wrapper.get('.map-inset span').attributes('style')).toContain('width: 25%')
      await wrapper.setProps({ people: [{ ...person, x: 65 }] })
      expect(plan.style.transform).toBe('translate(-65%, -50%)')
      await pointer('pointerdown', 200, 200)
      await pointer('pointermove', 270, 220)
      await pointer('pointerup', 270, 220)
      const panned = plan.style.transform
      await wrapper.setProps({ people: [{ ...person, x: 40 }] })
      expect(plan.style.transform).toBe(panned)
      const inset = wrapper.get('.map-inset')
      inset.element.getBoundingClientRect = () => new DOMRect(0, 0, 100, 32)
      inset.element.dispatchEvent(new MouseEvent('click', { detail: 1, clientX: 25, clientY: 16 }))
      await nextTick()
      expect(plan.style.transform).toBe('translate(-25%, -50%)')
      await wrapper.get('[aria-label="回到全图"]').trigger('click')
      expect(wrapper.find('.map-inset').exists()).toBe(false)
    })

    it('focuses a requested alert once after layout and rejects out-of-window points', async () => {
      const location = { key: 'alarm-1', label: '告警对象当前位置', points: [{ x: 25, y: 50 }] }
      const { wrapper, plan } = interactive({ editing: false, location })
      await nextTick()
      expect(plan.style.transform).toBe('translate(-25%, -50%)')
      expect(wrapper.get('.map-alert-hint').text()).toContain(location.label)
      expect(wrapper.find('.map-location-pin').exists()).toBe(true)
      await wrapper.get('[aria-label="回到全图"]').trigger('click')
      const moved = { ...location, points: [{ x: 75, y: 50 }] }
      await wrapper.setProps({ location: moved })
      expect(wrapper.get('.map-location-pin').attributes('style')).toContain('left: 75%')
      expect(plan.style.transform).toBe('translate(-50%, -50%)')
      await wrapper.setProps({ location: { ...location, points: [{ x: NaN, y: 30 }] } })
      expect(wrapper.find('.map-location-pin').exists()).toBe(false)
      await wrapper.setProps({ location: moved })
      expect(wrapper.get('.map-controls span').text()).toBe('100%')
      await wrapper.get('[aria-label="取消告警定位"]').trigger('click')
      await wrapper.setProps({ location: null })
      await wrapper.setProps({ location })
      expect(wrapper.find('.map-alert-hint').exists()).toBe(false)
      expect(wrapper.get('.map-controls span').text()).toBe('100%')
      await wrapper.setProps({ location: { ...location, key: 'alarm-2', points: rebarFence.polygon } })
      expect(wrapper.find('.map-annotations polygon').exists()).toBe(true)
      await wrapper.setProps({ location: { ...location, key: 'alarm-3', points: [{ x: 150, y: 5 }] } })
      expect(wrapper.find('.map-annotations').exists()).toBe(false)
    })

    it('renders evidence tracks separately from multiple current object positions', async () => {
      const { wrapper } = interactive({ editing: false })
      const points = [{ x: 20, y: 50 }, { x: 40, y: 55 }]
      await wrapper.setProps({ location: { key: '1', kind: 'track', label: '记录轨迹', points } })
      expect(wrapper.get('.map-annotations polyline').attributes('points')).toBe('20,50 40,55')
      expect(wrapper.findAll('.map-location-pin')).toHaveLength(1)
      await wrapper.setProps({ location: { key: '2', kind: 'points', label: '设备当前地图位置', points } })
      expect(wrapper.find('.map-annotations polyline, .map-annotations polygon').exists()).toBe(false)
      expect(wrapper.findAll('.map-location-pin')).toHaveLength(2)
    })

    it('moves the same map into a dialog without losing selection or zoom when fullscreen is unavailable', async () => {
      const { wrapper, plan } = interactive({ editing: false, people: [person] })
      await wrapper.get('[aria-label="放大地图"]').trigger('click')
      const enter = wrapper.get('[aria-label="全屏地图"]').trigger('click')
      const dialog = document.querySelector<HTMLDialogElement>('.map-fullscreen-dialog')!
      // jsdom 缺少原生模态窗口方法，只在本次创建的窗口上模拟。
      dialog.showModal = () => { dialog.open = true }
      dialog.close = () => { dialog.open = false }
      await enter
      await nextTick()
      expect(dialog.open).toBe(true)
      expect(dialog.contains(plan)).toBe(true)
      dialog.querySelector<HTMLButtonElement>('.personnel-marker')!.click()
      await nextTick()
      expect(wrapper.emitted('selectPerson')).toEqual([[person, true]])
      dialog.querySelector<HTMLButtonElement>('[aria-label="退出全屏"]')!.click()
      await nextTick()
      expect(dialog.isConnected).toBe(false)
      expect(wrapper.get('.shared-map__viewport').element).toBe(plan)
      expect(wrapper.get('.map-controls span').text()).toBe('150%')
      expect(wrapper.find('[aria-label="跟随测试员"]').exists()).toBe(true)
      wrapper.unmount()
    })

    it('undoes a vertex without adding a point or selecting a fence', async () => {
      const { wrapper } = interactive({ editPoints: rebarFence.polygon })
      await wrapper.get('.map-edit-hint button').trigger('click')
      expect(wrapper.emitted('undoPoint')).toHaveLength(1)
      expect(wrapper.emitted('mapPoint')).toBeUndefined()
    })
  })

  it('renders overlay content inside the plan viewport so it follows the plan', () => {
    const wrapper = render({ editing: false }, { overlay: '<p data-test="overlay">人员信息</p>' })
    expect(wrapper.get('.shared-map__viewport [data-test="overlay"]').text()).toBe('人员信息')
  })
})
