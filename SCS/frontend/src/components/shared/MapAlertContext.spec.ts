import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import { mapEquipment, mapFences, mapPerson } from '@/adapters/overview'
import MapAlertContext from './MapAlertContext.vue'

const fence = mapFences({ fences: [{
  id: 'F-01', name: '危险围栏', status: '已生效', kind: '危险区域', tone: 'danger',
  polygon: [{ x: 10, y: 10 }, { x: 40, y: 10 }, { x: 40, y: 40 }],
}] })[0]!
const people = [mapPerson({ id: 'P-1', x: 20, y: 15 })]
const nearby = [mapPerson({ id: 'P-2', x: 30, y: 20 })]
const equipment = [mapEquipment({ id: 'E-1', x: 60, y: 60 }), mapEquipment({ id: 'E-2', x: 0, y: 100 })]

describe('告警地图当前关联标注', () => {
  it('按实际轮廓和坐标分别标注当前人员、其他人员与设备，保留历史标注层的独立性', () => {
    const wrapper = mount(MapAlertContext, { props: { context: { fence, people, nearby, equipment } } })
    expect(wrapper.attributes('aria-hidden')).toBe('true')
    expect(wrapper.attributes()).toHaveProperty('inert')
    expect(wrapper.get('polygon').attributes('points')).toBe('10,10 40,10 40,40')
    expect(wrapper.get('[data-object-id="P-1"]').classes()).toContain('map-alert-context__person--current')
    expect(wrapper.get('[data-object-id="P-2"]').classes()).toContain('map-alert-context__person--nearby')
    expect(wrapper.findAll('.map-alert-context__equipment')).toHaveLength(2)
    expect(wrapper.get('[data-object-id="E-2"]').attributes('style')).toContain('left: 0%; top: 100%')
    expect(wrapper.find('.map-location-pin, button, [tabindex]').exists()).toBe(false)
  })

  it('切换到设备对时移除旧围栏和人员，两个设备独立显示', async () => {
    const wrapper = mount(MapAlertContext, { props: { context: { fence, people, nearby, equipment: [] } } })
    await wrapper.setProps({ context: { people: [], nearby: [], equipment } })
    expect(wrapper.find('polygon, line, polyline, path, .map-alert-context__person').exists()).toBe(false)
    expect(wrapper.findAll('[data-object-id]').map(node => node.attributes('data-object-id'))).toEqual(['E-1', 'E-2'])
  })
})
