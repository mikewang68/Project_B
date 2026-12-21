import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import EquipmentRelationMap from './EquipmentRelationMap.vue'
import type { CollisionEquipment } from '@/types/collision'

const current: CollisionEquipment = {
  id: 'VEH-07',
  name: '转运车辆 07',
  type: '转运车辆',
  area: '车辆通道',
  status: '运行中',
  speed: 1.8,
  direction: '接近',
  controlStatus: '正常',
  communication: '在线',
  radarStatus: '正常',
  lastUpdated: '实时',
  risk: '严重',
  relatedEquipment: '翻箱机 02',
  relatedEquipmentId: 'TIP-02',
  latestAlert: '无',
  x: 43.7,
  y: 65.1,
}

const related: CollisionEquipment = {
  ...current,
  id: 'TIP-02',
  name: '翻箱机 02',
  type: '翻箱机',
  area: '翻箱机区',
  speed: 0,
  relatedEquipment: '转运车辆 07',
  relatedEquipmentId: 'VEH-07',
  x: 37.5,
  y: 86.5,
}

const mapStub = {
  name: 'SafetyMapCanvas',
  props: ['equipment', 'collisionPairs', 'alwaysShowSafePairs', 'highlightedEquipmentIds'],
  emits: ['selectEquipment', 'selectPair'],
  template: '<div data-test="cad-relation-map" />',
  methods: { focusPoints: () => undefined },
}

describe('EquipmentRelationMap (CAD spatial view)', () => {
  it('renders focused CAD map with live pair data and emits selectEquipment from HUD chips', async () => {
    const wrapper = mount(EquipmentRelationMap, {
      props: {
        current,
        related,
        allDevices: [current, related],
        distance: 4.5,
        direction: '接近',
        risk: '严重',
        radarDown: false,
      },
      global: {
        stubs: { SafetyMapCanvas: mapStub, ElIcon: true },
      },
    })

    const map = wrapper.getComponent(mapStub)
    expect(map.props('alwaysShowSafePairs')).toBe(true)
    expect(map.props('highlightedEquipmentIds')).toEqual(['VEH-07', 'TIP-02'])
    expect(map.props('collisionPairs')?.[0]).toMatchObject({
      fromId: 'VEH-07',
      toId: 'TIP-02',
      distance: 4.5,
      state: 'danger',
    })

    const chips = wrapper.findAll('.relation-hud-chip')
    expect(chips).toHaveLength(2)
    await chips[1]!.trigger('click')
    expect(wrapper.emitted('selectEquipment')).toEqual([[related]])
  })

  it('shows sensor degradation banner when radarDown is true', () => {
    const wrapper = mount(EquipmentRelationMap, {
      props: {
        current,
        related,
        distance: undefined,
        direction: '接近',
        risk: '待确认',
        radarDown: true,
      },
      global: {
        stubs: { SafetyMapCanvas: mapStub, ElIcon: true },
      },
    })

    expect(wrapper.find('.relation-sensor-mask').exists()).toBe(true)
    expect(wrapper.get('.relation-hud-distance').text()).toContain('雷达中断')
  })
})
