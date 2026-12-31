import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import MapCollisionLayer from './MapCollisionLayer.vue'
import type { EquipmentPoint, MapCollisionPair } from '@/types/overview'

const equipment: EquipmentPoint[] = [
  { id: 'VEH-08', name: '转运车辆 08', type: 'vehicle', state: 'normal', x: 33.6, y: 39.3 },
  { id: 'CRANE-01', name: '龙门吊 01', type: 'crane', state: 'normal', x: 32.9, y: 57.6 },
  { id: 'VEH-07', name: '转运车辆 07', type: 'vehicle', state: 'danger', x: 43.7, y: 65.1 },
  { id: 'TIP-02', name: '翻箱机 02', type: 'tipper', state: 'danger', x: 37.5, y: 86.5 },
]

const safePair: MapCollisionPair = {
  id: 'VEH-08:CRANE-01',
  fromId: 'VEH-08',
  toId: 'CRANE-01',
  distance: 12.4,
  relSpeed: 0.8,
  direction: '远离',
  risk: '安全',
  state: 'normal',
  radarDown: false,
  live: true,
}

const dangerPair: MapCollisionPair = {
  id: 'VEH-07:TIP-02',
  fromId: 'VEH-07',
  toId: 'TIP-02',
  distance: 4.3,
  relSpeed: 1.5,
  direction: '接近',
  risk: '严重',
  state: 'danger',
  radarDown: false,
  live: true,
}

describe('MapCollisionLayer', () => {
  it('hides safe pairs at full-site overview while highlighting risky pairs', () => {
    const wrapper = mount(MapCollisionLayer, {
      props: { pairs: [safePair, dangerPair], equipment, zoom: 1, activeAreaCode: '' },
    })
    const pills = wrapper.findAll('.collision-distance-pill')
    expect(pills).toHaveLength(1)
    expect(pills[0]!.attributes('data-state')).toBe('danger')
    expect(pills[0]!.attributes('data-emphasis')).toBe('high')
    expect(pills[0]!.text()).toContain('4.3m · 严重')
  })

  it('shows safe pairs subtly when focused on an area or zoomed in, and highlights when selected', async () => {
    const wrapper = mount(MapCollisionLayer, {
      props: { pairs: [safePair], equipment, zoom: 1, activeAreaCode: 'AREA-RAIL-STEEL' },
    })
    expect(wrapper.get('.collision-distance-pill').attributes('data-emphasis')).toBe('subtle')
    expect(wrapper.get('.collision-distance-pill').text()).toBe('12.4m')

    await wrapper.setProps({ activeAreaCode: '', selectedEquipmentId: 'VEH-08' })
    expect(wrapper.get('.collision-distance-pill').attributes('data-emphasis')).toBe('high')
    expect(wrapper.get('.collision-distance-pill').text()).toContain('12.4m · 安全')
  })

  it('renders mitigated height-clear / parallel-pass pairs at overview as light-blue dashed labels without warning halos', () => {
    const mitigatedPair: MapCollisionPair = {
      id: 'VEH-08:CRANE-01',
      fromId: 'VEH-08',
      toId: 'CRANE-01',
      distance: 6.2,
      risk: '高空错层',
      state: 'mitigated',
      radarDown: false,
      mitigationCode: 'HEIGHT_CLEAR',
      mitigationLabel: '高空错层',
      live: true,
    }
    const wrapper = mount(MapCollisionLayer, {
      props: { pairs: [mitigatedPair], equipment, zoom: 1, activeAreaCode: '' },
    })
    const pill = wrapper.get('.collision-distance-pill')
    expect(pill.attributes('data-state')).toBe('mitigated')
    expect(pill.text()).toContain('6.2m · 高空错层')
    expect(wrapper.findAll('.collision-pair-halo')).toHaveLength(0)
  })

  it('emits selectPair when distance pill is clicked', async () => {
    const wrapper = mount(MapCollisionLayer, {
      props: { pairs: [dangerPair], equipment, zoom: 1 },
    })
    await wrapper.get('.collision-distance-pill').trigger('click')
    expect(wrapper.emitted('selectPair')).toEqual([[dangerPair]])
  })

  it('marks distance pills and elevation badges translate="no" with a single m unit', () => {
    const elevPair: MapCollisionPair = {
      id: 'VEH-08:CRANE-01',
      fromId: 'VEH-08',
      toId: 'CRANE-01',
      distance: 12.6,
      risk: '高空错层',
      state: 'mitigated',
      radarDown: false,
      hookHeight: 9.2,
      vehicleHeight: 3.6,
      verticalClearance: 5.6,
      mitigationCode: 'HEIGHT_CLEAR',
      mitigationLabel: '高空错层',
      live: true,
    }
    const wrapper = mount(MapCollisionLayer, {
      props: { pairs: [elevPair], equipment, zoom: 1, is25d: true },
    })
    const pill = wrapper.get('.collision-distance-pill')
    expect(pill.attributes('translate')).toBe('no')
    expect(pill.classes()).toContain('notranslate')
    expect(pill.text()).toContain('12.6m')
    expect(pill.text()).not.toContain('米')
    expect(pill.text().match(/12\.6m/g)).toHaveLength(1)

    const elevBadge = wrapper.get('.collision-elev-badge')
    expect(elevBadge.attributes('translate')).toBe('no')
    expect(elevBadge.classes()).toContain('notranslate')
    expect(elevBadge.text()).not.toContain('米')
  })
})
