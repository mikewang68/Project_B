import { describe, expect, it } from 'vitest'
import { clusterPersonnel } from './mapPeopleCluster'
import type { PersonnelPoint } from '@/types/overview'

function person(overrides: Partial<PersonnelPoint> = {}): PersonnelPoint {
  return {
    id: 'P-1', name: '巡检员', team: '一班', status: '在线', battery: 90,
    area: '钢筋库', risk: '正常', state: 'normal', x: 10, y: 10, ...overrides,
  }
}

describe('clusterPersonnel', () => {
  it('uses the current CSS pixel dimensions to group nearby points', () => {
    const clusters = clusterPersonnel([
      person({ id: 'P-1', x: 10, y: 10 }),
      person({ id: 'P-2', x: 13, y: 10 }),
      person({ id: 'P-3', x: 50, y: 50 }),
    ], 1000, 500)

    expect(clusters).toHaveLength(2)
    expect(clusters[0]?.people.map(item => item.id)).toEqual(['P-1', 'P-2'])
    expect(clusters[0]?.x).toBe(11.5)
  })

  it('keeps a chain of overlapping points together and carries the highest risk tone', () => {
    const clusters = clusterPersonnel([
      person({ id: 'P-1', x: 10, y: 10 }),
      person({ id: 'P-2', x: 13, y: 10, state: 'warning', risk: '关注' }),
      person({ id: 'P-3', x: 16, y: 10, state: 'danger', risk: '高风险' }),
    ], 1000, 500)

    expect(clusters).toHaveLength(1)
    expect(clusters[0]?.people).toHaveLength(3)
    expect(clusters[0]?.state).toBe('danger')
  })

  it('uses offline tone only when every person in the cluster is offline', () => {
    const mixed = clusterPersonnel([
      person({ id: 'P-1', x: 10, y: 10, state: 'offline', status: '离线' }),
      person({ id: 'P-2', x: 12, y: 10, state: 'normal', status: '在线' }),
    ], 1000, 500)
    expect(mixed[0]?.state).toBe('normal')

    const allOffline = clusterPersonnel([
      person({ id: 'P-1', x: 10, y: 10, state: 'offline', status: '离线' }),
      person({ id: 'P-2', x: 12, y: 10, state: 'offline', status: '离线' }),
    ], 1000, 500)
    expect(allOffline[0]?.state).toBe('offline')
  })
})
