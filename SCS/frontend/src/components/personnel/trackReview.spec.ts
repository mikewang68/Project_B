import { describe, expect, it } from 'vitest'
import { mapTrack } from '@/adapters/personnel'
import { buildTrackReview } from './trackReview'
import type { FenceRecord } from '@/types/fence'

const fence: FenceRecord = {
  id: 'F-1', name: '南侧危险区', kind: '危险区域', tone: 'danger', area: '南侧', version: 'v1', status: '已生效',
  effectiveAt: '', expiresAt: '', teams: '', approver: '', edgeSynced: 1, edgeTotal: 1,
  polygon: [{ x: 40, y: 40 }, { x: 60, y: 40 }, { x: 60, y: 60 }, { x: 40, y: 60 }], nodes: [],
}

describe('buildTrackReview', () => {
  it('reports both entering and leaving when a segment crosses the CAD polygon in both directions', () => {
    const review = buildTrackReview([
      { x: 20, y: 50, time: '10:00' },
      { x: 80, y: 50, time: '10:10' },
      { x: 20, y: 50, time: '10:20' },
    ], [fence])

    expect(review.events.map(({ action }) => action)).toEqual(['进入', '离开', '进入', '离开'])
    expect(review.events.map(({ frame }) => review.frames[frame]?.point)).toEqual([
      { x: 40, y: 50 }, { x: 60, y: 50 },
      { x: expect.closeTo(60), y: 50 }, { x: expect.closeTo(40), y: 50 },
    ])
    expect(review.frames.find(frame => frame.point.x === 40)?.time).toBe('10:00 → 10:10')
  })

  it('ignores boundary touches and duplicate samples without inventing an event time', () => {
    const review = buildTrackReview([
      { x: 20, y: 50, time: '10:00' },
      { x: 40, y: 50, time: '' },
      { x: 40, y: 50, time: '' },
      { x: 20, y: 50, time: '' },
    ], [fence])

    expect(review.events).toHaveLength(0)
    expect(review.frames.filter(frame => frame.point.x === 40).map(frame => frame.sample)).toEqual([1, 2])
  })

  it('does not use draft, disabled or invalid polygons for the current-fence estimate', () => {
    const review = buildTrackReview([
      { x: 20, y: 50, time: '10:00' }, { x: 80, y: 50, time: '10:10' },
    ], [{ ...fence, status: '草稿' }, { ...fence, id: 'F-2', status: '已停用' }, { ...fence, polygon: [] }])

    expect(review.fenceCount).toBe(0)
    expect(review.events).toEqual([])
    expect(review.frames.every(frame => frame.time === '10:00' || frame.time === '10:10')).toBe(true)
  })

  it('never infers a crossing across a discarded sample', () => {
    const points = mapTrack({ points: [{ x: 20, y: 50 }, null, { x: 80, y: 50 }, { x: 50, y: 50 }] })
    const review = buildTrackReview(points, [fence])
    expect(review.frames[1]?.point).toMatchObject({ breakBefore: true })
    expect(review.events.map(e => e.action)).toEqual(['进入'])
    expect(review.frames[2]?.point.x).toBeCloseTo(60)
  })

  it('uses a single frame when two fences meet at a sample or segment crossing', () => {
    const points = [{ x: 20, y: 50, time: '23:59' }, { x: 80, y: 50, time: '00:01' }]
    const review = buildTrackReview(points, [fence, { ...fence, id: 'F-2' }])
    expect(review.events.map(e => e.frame)).toEqual([1, 1, 2, 2])
    expect(review.frames[2]?.time).toBe('23:59 → 00:01')
    expect(buildTrackReview([points[0]!, { x: 40, y: 50, time: '00:00' }, points[1]!], [fence]).events[0]?.frame).toBe(1)
  })

  it('keeps unknown and invalid time strings unknown instead of deriving a timestamp', () => {
    const review = buildTrackReview([
      { x: 20, y: 50, time: 'yesterday' }, { x: 80, y: 50, time: '' },
    ], [fence])

    expect(review.events[0]?.action).toBe('进入')
    expect(review.frames.some(frame => frame.time === '时间未知')).toBe(true)
  })
})
