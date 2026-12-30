import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import SLAIndicator from './SLAIndicator.vue'

const textOf = (remainingSec?: number, closed = false) =>
  mount(SLAIndicator, { props: { closed, remainingSec }, global: { stubs: { ElIcon: true } } }).text()

describe('SLAIndicator', () => {
  it('keeps long overdue times readable', () => {
    expect(textOf(125)).toBe('剩余 02:05')
    expect(textOf(3725)).toBe('剩余 1:02:05')
    expect(textOf(-3 * 86400 - 60)).toBe('超时 3 天')
    expect(textOf()).toBe('未设时限')
    expect(textOf(-10, true)).toBe('已办结')
  })
})
