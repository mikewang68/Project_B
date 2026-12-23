import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import { mapRisks, searchRisks } from '@/adapters/mapSearch'
import { mapFences } from '@/adapters/overview'
import { toPlanView } from '@/adapters/sitePlan'
import { sitePlan } from '@/generated/sitePlan'
import type { PlanPoint } from '@/types/sitePlan'
import { validFenceBoundary } from '@/components/fence/fenceBoundary'
import MapRiskLayer from './MapRiskLayer.vue'

function expectAligned(ring: PlanPoint[], view: PlanPoint[]) {
  expect(ring).toHaveLength(view.length)
  ring.forEach(([x, y], i) => {
    const [px, py] = toPlanView(x, y)
    expect(Math.abs(px - view[i]![0])).toBeLessThanOrEqual(.0011)
    expect(Math.abs(py - view[i]![1])).toBeLessThanOrEqual(.0011)
  })
}

const get = (id: string) => sitePlan.risks.find(zone => zone.id === id)!

describe('CAD 风险参考几何', () => {
  it('keeps 37 valid outlines, 4 track axes and exactly 4 coordinate package links', () => {
    expect(mapRisks).toHaveLength(41)
    expect(new Set(mapRisks.map(zone => zone.key)).size).toBe(41)
    expect(mapRisks.filter(zone => zone.risk?.fenceId)).toHaveLength(4)
    expect(mapRisks.filter(zone => zone.points.length === 2)).toHaveLength(4)
    for (const zone of mapRisks) {
      expect(zone.kind).toBe('risk')
      if (zone.points.length > 2) expect(validFenceBoundary(zone.points), zone.id).toBe(true)
      else expectAligned(zone.risk!.partsPct[0]!, sitePlan.rails.find(rail => rail.id === zone.id)!.points)
    }
    for (const b of sitePlan.buildings.filter(item => item.planned)) expect(get(b.id)).toBeUndefined()
    expect(searchRisks('BC-07').map(target => target.id)).toEqual(['REBAR-BAY-07'])
    expect(searchRisks('翻箱')).toHaveLength(4)
    expect(searchRisks('电气')).toHaveLength(5)
  })

  it('preserves the original footprints, exclusions and all four tipper rail extensions', () => {
    for (const scale of sitePlan.weighbridges) expectAligned(get(scale.id).partsPct[0]!, scale.polygon)
    for (const b of sitePlan.buildings) {
      const zone = get(b.id)
      if (zone) expectAligned(zone.partsPct[0]!, b.polygon)
    }
    for (const [area, excluded] of [['ZONE-TIRE-CRANE', 'BLDG-PUBLIC-RESTROOM'], ['ZONE-OPEN-STORAGE', 'BLDG-MAINT-SHOP']] as const) {
      expectAligned(get(area).holesPct[0]!, sitePlan.buildings.find(b => b.id === excluded)!.polygon)
    }
    for (const room of sitePlan.tipperRooms) {
      const [w, n, e, s] = room.rect
      const [, top, end, bottom] = room.rail
      const ring = get(room.id).partsPct[0]!
      expectAligned(ring, [[w, s], [e, s], [e, bottom], [end, bottom], [end, top], [e, top], [e, n], [w, n]])
      expect(get('ASH-RUNWAY').holesPct).toContainEqual(ring)
    }
  })

  it('retains holes when selected and suppresses only an identical visible fence', async () => {
    const zone = get('EAST-GATE')
    const polygon = zone.partsPct[0]!.map(([x, y]) => ({ x, y }))
    expect(polygon).toHaveLength(58)
    const fence = mapFences({ fences: [{ id: zone.fenceId, name: '东门', polygon }] })[0]!
    const wrapper = mount(MapRiskLayer, { props: { visibleFences: [fence], selected: 'ASH-RUNWAY' } })
    expect(wrapper.get('.is-picked').attributes('d')!.match(/M/g)).toHaveLength(5)
    expect(wrapper.find('[data-risk="EAST-GATE"]').exists()).toBe(false)
    await wrapper.setProps({ visibleFences: [{ ...fence, polygon: polygon.slice(1) }] })
    expect(wrapper.find('[data-risk="EAST-GATE"]').exists()).toBe(true)
    wrapper.unmount()
  })
})
