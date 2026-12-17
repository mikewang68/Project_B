import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mapEquipment, mapFences, mapPerson } from '@/adapters/overview'
import { useAuthStore } from '@/stores/auth'
import SafetyMapCanvas from './SafetyMapCanvas.vue'

const person = mapPerson({ id: 'P-8', name: '巡检员甲', jobNo: 'JOB-183', bracelet: 'BAND-19', x: 32, y: 52 })
const device = mapEquipment({ id: 'E-318', name: '门吊甲', x: 40, y: 53 })
const polygon = [{ x: 32, y: 54 }, { x: 35, y: 54 }, { x: 35, y: 51 }]
const fence = mapFences({ fences: [{ id: 'FENCE-REBAR-HANDOVER', name: '交接围栏', polygon }] })[0]!
const user = { id: 'test-map', name: '测试', team: '巡检', role: 'operator', shift: 'day', online: true, permissions: ['safety:home:map:view'] }
const closeMaps = new Set<() => void>()
function render(props: InstanceType<typeof SafetyMapCanvas>['$props'] = {}) {
  const pinia = createPinia()
  const auth = useAuthStore(pinia)
  auth.user = { ...user }
  const map = mount(SafetyMapCanvas, {
    props: { people: [person], equipment: [device], fences: [fence], ...props },
    global: { plugins: [pinia], stubs: { ElIcon: true, SitePlanLayer: true } },
  })
  function close() { map.unmount(); closeMaps.delete(close) }
  closeMaps.add(close)
  const viewport = map.get<HTMLElement>('.shared-map__viewport').element
  const surface = map.get('.shared-map__surface')
  const view = () => viewport.style.cssText
  async function search(query: string, follow = false) {
    await map.get('.search-switch').trigger('click')
    await map.get('input[type=search]').setValue(query)
    await map.get(follow ? '.direct-follow' : '.map-result').trigger('click')
    await flushPromises()
  }
  return { map, auth, surface, search, view, close }
}

beforeEach(() => {
  vi.spyOn(Element.prototype, 'clientWidth', 'get').mockReturnValue(884)
  vi.spyOn(Element.prototype, 'clientHeight', 'get').mockReturnValue(480)
})
afterEach(() => {
  for (const close of closeMaps) close()
  localStorage.clear()
  setActivePinia(undefined)
  vi.restoreAllMocks()
})

describe('地图定位与视野恢复', () => {
  it('风险清单定位时恢复图层，关闭图层清除高亮，不改变围栏或人数', async () => {
    const { map } = render()
    const layer = map.findAll('.layer-list label').find(row => row.text().includes('风险参考'))!.get('input')
    const totals = map.get('.area-switch').text()
    await layer.setValue(false)
    expect(map.find('.map-risks').exists()).toBe(false)
    await map.get('.risk-switch').trigger('click')
    await map.get('input[type=search]').setValue('TIPPER-03')
    expect(map.findAll('.map-result')).toHaveLength(1)
    await map.get('.map-result').trigger('click')
    expect(map.get('.map-risks .is-picked').attributes('data-risk')).toBe('BULK-UNLOAD-03')
    expect(map.get('.risk-hint').text()).toContain('不参与报警')
    expect(map.find('.map-search-highlight').exists()).toBe(false)
    expect(map.findAll('.fence-polygon')).toHaveLength(1)
    expect(map.get('.area-switch').text()).toBe(totals)
    expect(map.get('.map-controls span').text()).not.toBe('100%')
    await layer.setValue(false)
    expect(map.find('.risk-hint').exists()).toBe(false)
    await layer.setValue(true)
    expect(map.find('.map-risks .is-picked').exists()).toBe(false)
  })

  it('关联状态来自当前列表，失联时不把上次的生效状态当成实时数据', async () => {
    const { map, search } = render({ fences: [{ ...fence, status: '草稿' }] })
    await search('REBAR-APRON-07')
    expect(map.get('.risk-hint').text()).toContain('关联围栏 · 草稿')
    await map.setProps({ fences: [{ ...fence, status: '已生效' }] })
    expect(map.get('.risk-hint').text()).toContain('关联围栏 · 已生效')
    await map.setProps({ dataAvailable: false })
    expect(map.get('.risk-hint').text()).toContain('待刷新')
    expect(map.get('.fence-label').text()).not.toContain('已生效')
  })

  it('逐块绘制分区，建筑闭合、股道不闭合，复位清除选区', async () => {
    const { map, search, surface } = render()
    await search('AREA-TIP-ROOM')
    expect(map.findAll('.map-search-highlight polygon')).toHaveLength(8)
    await search('司机之家')
    expect(map.findAll('.map-search-highlight polygon')).toHaveLength(1)
    await search('钢筋库门吊轨道')
    expect(map.findAll('.map-search-highlight polyline')).toHaveLength(2)
    await surface.trigger('keydown', { key: '0', ctrlKey: true })
    expect(map.find('.map-search-highlight').exists()).toBe(true)
    await surface.trigger('keydown', { key: 'Home' })
    expect(map.find('.map-search-highlight').exists()).toBe(false)
    expect(map.get('.map-controls span').text()).toBe('100%')
  })

  it.each([false, true])('人员搜索或跟随不替换上次分区视野和图层，跟随为 %s', async follow => {
    const { map, view, search, close } = render()
    await search('AREA-TIP-ROOM')
    await map.get('.layer-list input').setValue(false)
    const initial = view()
    await search('BAND-19', follow)
    expect(map.emitted('selectPerson')).toEqual([[person, true]])
    expect(view()).not.toBe(initial)
    expect(map.find('.map-search-pin').exists()).toBe(!follow)
    expect(map.text().includes('正在跟随')).toBe(follow)
    close()
    expect(localStorage.getItem(localStorage.key(0)!)).not.toMatch(/巡检员甲|P-8|JOB-183|BAND-19|test-map/)
    const restored = render()
    await flushPromises()
    expect(restored.view()).toBe(initial)
    expect(restored.map.get('.shared-map-canvas').classes()).toContain('hide-labels')
    expect(restored.map.get('.map-search-hint').text()).toContain('翻箱卸料')
  })

  it('搜索对象更新时只移动标记，手动平移后记忆新视野，首次载入围栏不抢视野', async () => {
    const { map, view, search, surface, close } = render()
    await search('JOB-183')
    const initial = view()
    await map.setProps({ people: [{ ...person, x: 65 }] })
    expect(map.get<HTMLElement>('.map-search-pin').element.style.left).toBe('65%')
    expect(view()).toBe(initial)
    await surface.trigger('keydown', { key: 'ArrowRight' })
    const manual = view()
    expect(manual).not.toBe(initial)
    close()
    const restored = render({ fences: [] })
    await restored.map.setProps({ fences: [fence], selectedFenceId: fence.id })
    expect(restored.view()).toBe(manual)
    expect(restored.map.find('.map-search-hint').exists()).toBe(false)
  })

  it('搜索恢复设备图层，目标消失后不再保留旧图钉', async () => {
    const { map, search } = render()
    const label = map.findAll('.layer-list label').find(node => node.text() === '设备')!
    await label.get('input').setValue(false)
    expect(map.find('.equipment-marker').exists()).toBe(false)
    await search(device.id)
    expect(map.find('.equipment-marker').exists()).toBe(true)
    expect(map.get('.map-search-hint').text()).toContain(device.name)
    await map.setProps({ equipment: [] })
    expect(map.find('.map-search-pin').exists()).toBe(false)
  })

  it('搜索围栏不会触发取消编辑或更改草稿', async () => {
    const { map, search } = render({ editing: true, editPoints: polygon })
    await search('07 跨交接区')
    expect(map.find('.map-search-highlight polygon').exists()).toBe(true)
    expect(map.findAll('.fence-vertex-handle')).toHaveLength(3)
    expect(map.emitted('selectFence')).toBeUndefined()
    expect(map.emitted('mapPoint')).toBeUndefined()
    expect(map.emitted('movePoint')).toBeUndefined()
  })

  it('告警优先于搜索，刷新恢复告警前的分区', async () => {
    const { map, search, view, close } = render()
    await search('AREA-WH-STEEL')
    const before = view()
    await map.setProps({ location: { key: 'A1', label: '记录点', points: [{ x: 82, y: 34 }] } })
    expect(map.find('.map-alert-hint').exists()).toBe(true)
    expect(map.find('.map-search-highlight').exists()).toBe(false)
    expect(view()).not.toBe(before)
    close()
    const restored = render()
    await flushPromises()
    expect(restored.view()).toBe(before)
    expect(restored.map.get('.map-search-hint').text()).toContain('钢筋仓库')
  })

  it('切换账号后停止跟随并清除上个账号的选择', async () => {
    const { map, auth, search } = render()
    await search(person.name, true)
    auth.user = { ...user, id: 'second-map' }
    await flushPromises()
    expect(map.emitted('clearSelection')).toHaveLength(1)
    expect(map.find('[aria-label*="跟随"]').exists()).toBe(false)
    expect(map.get('.map-controls span').text()).toBe('100%')
  })
})
