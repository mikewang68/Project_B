import type { PersonnelPoint } from '@/types/overview'
import { areaPresence } from './mapSafety'

/** 同一人员只计入一列。区外是前两列的子集，不按旧业务区域名推算归属。 */
export function areaTotals(people: PersonnelPoint[]) {
  const { areas, outside, excluded } = areaPresence(people)
  function count(list: PersonnelPoint[]) {
    const live = list.filter(p => p.positionSource === 'live').length
    const snapshot = list.filter(p => p.positionSource === 'snapshot').length
    return { live, snapshot, label: `实时 ${live} · 台账 ${snapshot}` }
  }
  const counts = new Map(areas.map(item => [item.area.id, count(item.people)]))
  const all = [...outside, ...areas.flatMap(item => item.people)]
  const { live, snapshot } = count(all)
  const other = count(outside)
  return { live, snapshot, counts, outside: other.live + other.snapshot, excluded: excluded + all.length - live - snapshot }
}
export type AreaTotals = ReturnType<typeof areaTotals>
