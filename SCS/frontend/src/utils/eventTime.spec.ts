import { describe, expect, it } from 'vitest'
import { formatDuration, formatEventMinute, formatEventTime, formatEventTimeAgo } from './eventTime'

const now = new Date('2026-12-30T10:00:00+08:00')

describe('formatEventTime', () => {
  it('shows the date in the yard time zone and adds the year only when it differs', () => {
    expect(formatEventTime('2026-09-04T22:14:08+08:00', '', now)).toBe('09-04 22:14:08')
    expect(formatEventTime('2026-12-29T17:30:00Z', '', now)).toBe('12-30 01:30:00')
    expect(formatEventTime('2025-12-31T23:59:59+08:00', '', now)).toBe('2025-12-31 23:59:59')
    expect(formatEventMinute('2026-09-04T00:05:08+08:00', '', now)).toBe('09-04 00:05')
  })

  it('keeps the original text when no usable timestamp exists', () => {
    expect(formatEventTime(undefined, '22:14:08', now)).toBe('22:14:08')
    expect(formatEventTime('22:14:08', '22:14:08', now)).toBe('22:14:08')
    expect(formatEventTime(null, '', now)).toBe('')
  })
})

describe('formatEventTimeAgo', () => {
  it('adds how long ago it was and falls back when there is no time', () => {
    expect(formatEventTimeAgo('2026-12-27T07:10:00+08:00', '未上报', now)).toBe('12-27 07:10:00（3 天 2 小时前）')
    // 边缘时钟略快于浏览器时不出现负数
    expect(formatEventTimeAgo('2026-12-30T10:00:05+08:00', '未上报', now)).toBe('12-30 10:00:05（0 秒前）')
    expect(formatEventTimeAgo(null, '未上报', now)).toBe('未上报')
    expect(formatEventTimeAgo('刚刚', '未上报', now)).toBe('未上报')
  })
})

describe('formatDuration', () => {
  it('uses the two largest units', () => {
    expect(formatDuration(45)).toBe('45 秒')
    expect(formatDuration(125)).toBe('2 分 5 秒')
    expect(formatDuration(3720)).toBe('1 小时 2 分')
    expect(formatDuration(10067185)).toBe('116 天 12 小时')
    expect(formatDuration(-3)).toBe('0 秒')
    expect(formatDuration(Number.NaN)).toBe('0 秒')
  })
})
