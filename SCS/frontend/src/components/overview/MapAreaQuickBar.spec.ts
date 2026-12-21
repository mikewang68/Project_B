import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import MapAreaQuickBar from './MapAreaQuickBar.vue'
import type { EquipmentPoint, MapCollisionPair } from '@/types/overview'

const equipment: EquipmentPoint[] = [
  { id: 'CRANE-01', name: '龙门吊 01', type: 'crane', state: 'warning', x: 32.862, y: 57.608, liveOverlay: true },
  { id: 'TIP-02', name: '翻箱机 02', type: 'tipper', state: 'danger', x: 37.534, y: 86.5, liveOverlay: true },
  { id: 'VEH-08', name: '转运车辆 08', type: 'vehicle', state: 'warning', x: 33.642, y: 39.286, liveOverlay: true },
]

const pairs: MapCollisionPair[] = [
  { id: 'VEH-08:CRANE-01', fromId: 'VEH-08', toId: 'CRANE-01', distance: 8.2, risk: '预警', state: 'warning', radarDown: false, live: true },
  { id: 'VEH-07:TIP-02', fromId: 'VEH-07', toId: 'TIP-02', distance: 4.1, risk: '严重', state: 'danger', radarDown: false, live: true },
]

describe('MapAreaQuickBar', () => {
  it('renders key zones with live risk badges and emits selectArea / focusPair', async () => {
    const wrapper = mount(MapAreaQuickBar, {
      props: { activeAreaCode: '', equipment, people: [], collisionPairs: pairs },
    })

    const chips = wrapper.findAll('.map-zone-chip')
    expect(chips.map((c) => c.find('span').text())).toEqual([
      '全厂总览', '钢材门吊区', '钢筋仓库区', '翻箱卸料区', '筒仓装料区', '东门道口区',
    ])

    const craneZone = chips.find((c) => c.text().includes('钢材门吊区'))!
    const tipperZone = chips.find((c) => c.text().includes('翻箱卸料区'))!
    expect(craneZone.attributes('data-tone')).toBe('warning')
    expect(tipperZone.attributes('data-tone')).toBe('danger')

    await tipperZone.trigger('click')
    expect(wrapper.emitted('selectArea')).toEqual([['AREA-TIP-ROOM']])

    const alertBtn = wrapper.get('.map-zone-bar__alert')
    expect(alertBtn.text()).toContain('防碰撞关注 2 组')
    expect(alertBtn.text()).toContain('4.1m')
    await alertBtn.trigger('click')
    expect(wrapper.emitted('focusPair')?.[0]?.[0]).toMatchObject({ id: 'VEH-07:TIP-02' })
  })
})
