import { describe, expect, it } from 'vitest'
import { sitePlan } from '@/generated/sitePlan'
import { isMapPoint, mapEquipment, mapFences, mapOverviewMap, mapPerson } from './overview'
import { mapAreas, searchMap } from './mapSearch'
import { toPlanView } from './sitePlan'

const person = mapPerson({ id: 'P-ZHAO', name: '赵磊', team: '检修组', area: '装卸区 A', x: 0, y: 100 })
const device = mapEquipment({ id: 'E-100', name: '桥式起重机', x: 42, y: 11 })
const polygon = [{ x: 0, y: 0 }, { x: 23, y: 10 }, { x: 32, y: 94 }]
const fence = mapFences({ fences: [{ id: 'FENCE-REBAR-HANDOVER', name: '钢筋仓库交接围栏', polygon }] })[0]!
const cad = (query: string) => searchMap(query, [], [], [])

describe('CAD 分区与设施检索', () => {
  it('空查询只返回八个分区，各块轮廓保持生成时的百分比坐标', () => {
    expect(searchMap(' 　', [person], [device], [fence])).toEqual(mapAreas)
    expect(new Set(mapAreas.map(area => area.id)).size).toBe(8)
    expect(mapAreas.map(area => area.parts?.length)).toEqual([1, 1, 5, 8, 21, 1, 1, 1])
    for (const area of mapAreas) {
      const source = sitePlan.areas.find(item => item.code === area.id)!
      expect(area.parts?.map(part => part.map(p => [p.x, p.y]))).toEqual(source.partsPct)
      expect(area.points).toEqual(area.parts?.flat())
      expect(area.points.every(isMapPoint)).toBe(true)
      expect(cad(area.id)[0]).toEqual(area)
      expect(cad(area.name)[0]).toEqual(area)
    }
  })

  it.each([
    ['龙门吊作业区', 'AREA-RAIL-STEEL'], ['装卸区Ａ', 'AREA-WH-STEEL'],
    ['露天堆场', 'AREA-YARD-OPEN'], ['翻箱机区', 'AREA-TIP-ROOM'],
    ['散料卸车区', 'AREA-RAIL-BULK'], ['装卸区 B', 'AREA-SILO-BULK'],
    ['轮胎吊', 'AREA-CRANE-TIRE'], ['东门', 'AREA-ROAD-GATE'],
  ])('按常用名和别名 %s 找到分区', (term, id) => {
    expect(cad(term)[0]?.id).toBe(id)
  })

  it('同一建筑与偏移标注只返回一次，建筑和股道使用实际几何位置', () => {
    const item = sitePlan.buildings.find(b => b.name === '司机之家')!
    const result = cad(item.name)
    expect(result.map(target => target.name)).toEqual(['司机之家', '司机之家场坪'])
    const yard = sitePlan.annexes.find(shape => shape.id === item.id)!
    expect(result[1]?.points.map(p => toPlanView(p.x, p.y)[0])).toEqual(yard.polygon.map(([x]) => x))
    expect(result[0]?.id).toBe(item.id)
    result[0]!.points.forEach(({ x, y }, i) => {
      const [px, py] = toPlanView(x, y)
      expect(px).toBe(item.polygon[i]![0])
      expect(py).toBeCloseTo(item.polygon[i]![1], 8)
    })
    expect(cad('轮胎式起重机作业区')).toHaveLength(1)
    expect(cad('ZONE-TIRE-CRANE')[0]?.kind).toBe('building')
    expect(cad('货４').map(target => target.kind)).toEqual(['building', 'risk'])
    expect(cad('货４')[0]?.points).toHaveLength(2)
    expect(cad('钢筋库门吊轨道')[0]?.parts).toHaveLength(2)
    expect(cad('东大门')[0]?.points).toHaveLength(1)
    expect(cad('钢筋仓库')[0]?.id).toBe('WH-REBAR-01')
    expect(cad('备用钢筋仓库（缓建）')).toHaveLength(1)
  })

  it('CAD 单体编号、称重设施和工位可定位，标注不会丢失', () => {
    for (const { text } of sitePlan.labels) expect(cad(text).some(hit => hit.name === text), text).toBe(true)
    for (const id of ['SILO-03', 'SILO-MOD-04', 'WB-RAIL-01', 'CR-BULK-02', 'BULK-UNLOAD-01']) {
      expect(cad(id)[0]?.id).toBe(id)
    }
    expect(cad('tipper-03')[0]?.id).toBe('BULK-UNLOAD-03')
    expect(cad('A02')[0]?.id).toBe('SILO-03')
    expect(cad('重车出口')[0]?.id).toBe('WB-TRUCK-01')
    expect(cad('１＃  门吊')[0]?.id).toBe('CR-01')
  })
})

describe('地图实时对象检索', () => {
  it('保留工号和两个手环字段，缺字段时不会覆盖按人员 ID 补齐的数据', () => {
    const ids = { jobNo: 'P-24018', bracelet: 'WB-018', braceletId: 'UWB-779' }
    const { people } = mapOverviewMap({ people: [{ ...person, ...ids }] })
    expect({ ...ids, ...person }).toMatchObject(ids)
    for (const term of ['赵磊', 'P-ZHAO', 'p24018', ' WB-018 ', 'uwb779']) {
      expect(searchMap(term, people, [], [])).toMatchObject([{ kind: 'person', id: 'P-ZHAO', points: [{ x: 0, y: 100 }] }])
    }
    for (const term of ['undefined', 'null', '检修组', '磊P24', '---']) expect(searchMap(term, people, [], [])).toEqual([])
    expect(searchMap('装卸区 A', people, [], []).some(hit => hit.kind === 'person')).toBe(false)
  })

  it('设备名和 ID 均能命中，与 CAD 同编号时保留实时位置', () => {
    const crane = { ...device, id: 'CR-01' }
    for (const term of ['桥式起重机', 'cr-01', '1# 门吊']) {
      expect(searchMap(term, [], [crane], [])).toMatchObject([{ kind: 'equipment', id: crane.id, points: [{ x: 42, y: 11 }] }])
    }
  })

  it('围栏可按全名、地图短名和 ID 检索，重复记录按对象去重', () => {
    for (const term of [fence.name, '07跨交接区', 'fence-rebar-handover']) {
      expect(searchMap(term, [], [], [fence, fence])).toMatchObject([{ kind: 'fence', name: fence.name, points: polygon }])
    }
  })

  it('相同姓名不同 ID 保留，按完全匹配、前缀、包含排序', () => {
    const people = [{ ...person, name: '小赵磊', id: 'p3' }, { ...person, name: '赵磊明', id: 'p2' }, person, person, { ...person, id: 'p4' }]
    expect(searchMap('赵磊', people, [], []).map(hit => hit.id)).toEqual([person.id, 'p4', 'p2', 'p3'])
  })

  it.each([NaN, Infinity, -0.1, 101])('拒绝非法坐标 %s，围栏不能丢点后重新连线', bad => {
    const invalid = { ...fence, polygon: [...polygon, { x: bad, y: 3 }] }
    expect(searchMap(person.name, [{ ...person, y: bad }], [], [])).toEqual([])
    expect(searchMap(device.id, [], [{ ...device, x: bad }], [])).toEqual([])
    expect(searchMap(fence.id, [], [], [invalid, { ...fence, polygon: polygon.slice(1) }])).toEqual([])
  })
})
