import { mount } from '@vue/test-utils'
import { effectScope, nextTick, shallowRef } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mapFences, mapPerson } from '@/adapters/overview'
import { positionSummary } from '@/adapters/positionSummary'
import { areaTotals } from '@/adapters/areaTotals'
import { resolveAlertLocation } from '@/adapters/alertLocation'
import { useMapPositions } from '@/composables/useMapPositions'
import SafetyMapCanvas from './SafetyMapCanvas.vue'

const at = '2026-12-14T10:00:00+08:00'
const person = mapPerson({ id: 'P-1', name: '巡检员', x: 32.25, y: 52.752, status: '在线', positionSource: 'live',
  positioningQuality: '较低', reportedAt: at, braceletStatus: '在线' })
const fences = mapFences({ fences: [{ id: 'F-1', name: '交接围栏', kind: '危险区域', tone: 'danger', status: '已生效', bufferDistance: 15,
  polygon: [{ x: 32.834, y: 54.037 }, { x: 35.097, y: 54.037 }, { x: 35.097, y: 51.467 }, { x: 32.834, y: 51.467 }] }] })
const close = new Set<() => void>()
function render(props: InstanceType<typeof SafetyMapCanvas>['$props'] = {}) {
  const wrapper = mount(SafetyMapCanvas, { props: { people: [person], fences, selectedPersonId: person.id, ...props },
    global: { stubs: { SitePlanLayer: true, ElIcon: true } } })
  close.add(() => wrapper.unmount())
  return wrapper
}

beforeEach(() => {
  vi.spyOn(Element.prototype, 'clientWidth', 'get').mockReturnValue(884)
  vi.spyOn(Element.prototype, 'clientHeight', 'get').mockReturnValue(480)
})
afterEach(() => {
  for (const dispose of close) dispose()
  close.clear()
  vi.useRealTimers()
  vi.restoreAllMocks()
})

describe('地图定位来源与时效', () => {
  it('无后续推送时自动剔除过期上报，新上报续期，卸载清理定时器', () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date(at))
    const scope = effectScope()
    close.add(() => scope.stop())
    const list = shallowRef([person])
    const current = scope.run(() => useMapPositions(() => list.value))!
    vi.advanceTimersByTime(59_000)
    expect(areaTotals(current.value).live).toBe(1)
    list.value = [{ ...person, reportedAt: new Date().toISOString() }]
    vi.advanceTimersByTime(1000)
    expect(areaTotals(current.value).live).toBe(1)
    vi.advanceTimersByTime(59_000)
    expect(current.value[0]?.positionSource).toBe('expired')
    expect(areaTotals(current.value)).toMatchObject({ live: 0, excluded: 1 })
    expect(positionSummary(current.value[0]!, fences).distance).toBeUndefined()
    list.value = [{ ...person, reportedAt: new Date().toISOString() }]
    expect(current.value[0]?.positionSource).toBe('live')
    scope.stop()
    expect(vi.getTimerCount()).toBe(0)
  })

  it('缺失、异常和未来时间不充当实时位置，台账单列', () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date(at))
    const scope = effectScope()
    close.add(() => scope.stop())
    const list = [undefined, 'bad', '2030-01-01T00:00:00Z'].map((reportedAt, index) => ({ ...person, id: `T-${index}`, reportedAt }))
    const current = scope.run(() => useMapPositions(() => [...list, { ...person, positionSource: 'snapshot' as const }]))!
    expect(areaTotals(current.value)).toMatchObject({ live: 0, snapshot: 1, excluded: 3 })
    expect(vi.getTimerCount()).toBe(0)
  })

  it('按当前数据统计，回放中的轨迹位置不参与统计或显示实时距离', async () => {
    const current = { ...person, x: 33.965, y: 44.251 }
    const wrapper = render({ currentPeople: [current], track: [{ x: person.x, y: person.y, time: '10:00' }] })
    expect(wrapper.get('.map-safety').text()).toContain('回放历史轨迹')
    expect(wrapper.find('.map-distance').exists()).toBe(false)
    await wrapper.get('.area-switch').trigger('click')
    expect(wrapper.get('[aria-label*="AREA-WH-STEEL"]').text()).toContain('实时 1')
    expect(wrapper.get('[aria-label*="AREA-RAIL-STEEL"]').text()).toContain('实时 0')
    await wrapper.setProps({ currentPeople: [{ ...current, status: '离线' }] })
    expect(wrapper.get('.area-summary').text()).toContain('未计入 1')
  })

  it('区分空筛选和未提供人员列表的地图', async () => {
    const empty = render({ people: [], currentPeople: [] })
    await empty.get('.area-switch').trigger('click')
    expect(empty.findAll('.area-count')).toHaveLength(8)
    expect(empty.get('.area-summary').text()).toContain('近 60 秒 0 人')
    const withoutList = render({ people: [] })
    await withoutList.get('.area-switch').trigger('click')
    expect(withoutList.find('.area-summary').exists()).toBe(false)
    expect(withoutList.find('.area-count').exists()).toBe(false)
  })

  it('状态不明或过期的图标与详情同步提示，不能展示有效距离', async () => {
    const wrapper = render({ people: [{ ...person, status: '未知' }] })
    expect(wrapper.get('.map-safety').text()).toContain('在线状态未知')
    expect(wrapper.find('.map-distance').exists()).toBe(false)
    await wrapper.setProps({ people: [{ ...person, positionSource: 'expired' }] })
    expect(wrapper.get('.personnel-marker').attributes('aria-label')).toContain('上报已过期')
    expect(wrapper.get('.map-safety').text()).toContain('上报已过期')
    expect(wrapper.find('.map-distance').exists()).toBe(false)
  })

  it('边界与不足一分米的正距离分别显示', () => {
    expect(positionSummary({ ...person, x: 32.834 }, fences).reading).toBe('边界上 · 距边界 0.0 米')
    expect(positionSummary({ ...person, x: 32.833 }, fences).reading).toBe('隔离带内 · 距边界 不足 0.1 米')
  })

  it('定位数据刷新时同步更新边界与距离，刷新失败停止展示统计', async () => {
    const wrapper = render()
    const info = wrapper.get('.map-safety')
    expect(info.text()).toContain('隔离带内 · 距边界 7.8 米')
    expect(info.text()).toContain('较低')
    expect(info.text()).toContain('15 米')
    expect(info.text()).toContain('10:00:00')
    expect(wrapper.find('.map-distance').exists()).toBe(false)
    await wrapper.setProps({ people: [{ ...person, x: 34 }] })
    expect(info.text()).toContain('围栏内')
    await wrapper.setProps({ dataAvailable: false })
    expect(wrapper.find('.map-distance').exists()).toBe(false)
    expect(info.text()).toContain('刷新失败')
    await wrapper.get('.area-switch').trigger('click')
    expect(wrapper.text()).toContain('人数暂停统计')
    expect(wrapper.find('.area-count').exists()).toBe(false)
  })

  it('关闭围栏图层隐藏围栏，主动查看人员与围栏时恢复图层并避让信息卡', async () => {
    const wrapper = mount(SafetyMapCanvas, {
      props: { people: [person], fences, selectedPersonId: person.id },
      slots: { overlay: '<template #overlay="{ popupStyle }"><div class="popup" :style="popupStyle" /></template>' },
      global: { stubs: { SitePlanLayer: true, ElIcon: true } },
    })
    close.add(() => wrapper.unmount())
    await nextTick()
    const layer = wrapper.findAll('.layer-list label').find(row => row.text().includes('围栏'))!.get('input')
    await layer.setValue(false)
    expect(wrapper.findAll('.fence-polygon')).toHaveLength(0)
    await wrapper.get('.map-safety-panel button').trigger('click')
    expect(wrapper.findAll('.fence-polygon')).toHaveLength(1)
    expect(wrapper.find('.map-distance').exists()).toBe(false)
    const plan = wrapper.get<HTMLElement>('.shared-map__viewport').element
    const left = parseFloat(wrapper.get<HTMLElement>('.popup').element.style.left)
    expect(left + 222).toBeLessThan(person.x / Number(plan.style.getPropertyValue('--map-unit')))
  })

  it('告警保留原始证据，点选其他人员只移动视野，取消后清除关联', async () => {
    const other = { ...person, id: 'P-2', name: '作业员', x: 34 }
    const people = [person, other]
    const location = resolveAlertLocation({ id: 'A-1', target: person.id, decisionSourceType: 'FENCE', decisionSourceCode: 'F-1',
      evidence: { kind: 'personnel', currentPosition: '', fence: '', band: '', heartRate: '', bandState: '在线',
        track: [{ x: 24, y: 48 }] } }, { people, fences, equipment: [] }, 1)
    const wrapper = render({ location, people })
    await nextTick()
    expect(wrapper.findAll('.map-alert-context__person')).toHaveLength(2)
    expect(wrapper.get('.map-safety').text()).toContain('另匹配 1 人')
    const row = wrapper.findAll('.map-safety button').find(button => button.text().includes('作业员'))!
    await row.trigger('click')
    expect(wrapper.get('.shared-map__viewport').attributes('style')).toContain('translate(-34%')
    expect(wrapper.get('.map-location-pin').attributes('style')).toContain('left: 24%')
    await wrapper.get('[aria-label="取消告警定位"]').trigger('click')
    expect(wrapper.find('.map-alert-context').exists()).toBe(false)
    expect(wrapper.emitted('selectPerson')).toBeUndefined()
  })
})
