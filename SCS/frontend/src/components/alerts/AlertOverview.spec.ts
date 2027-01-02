import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import AlertOverview from './AlertOverview.vue'

const metrics = { total: 12, pending: 3, active: 6, severe: 4, urgent: 1, closed: 3 }

describe('AlertOverview', () => {
  it('emits the clicked card, marks only the selected one as pressed, and shows clickable hint', async () => {
    const wrapper = mount(AlertOverview, { props: { metrics, selected: 'urgent' }, global: { stubs: { ElIcon: true } } })
    const cards = wrapper.findAll('button')
    expect(cards.map((card) => `${card.find('small').text()}:${card.find('b').text()}`)).toEqual([
      '全部告警:12', '待确认:3', '已确认未关闭:6', '严重未关闭:4', '紧急未关闭:1', '已关闭:3',
    ])
    expect(cards.map((card) => card.find('.alert-metric__hint').text())).toEqual([
      '点击筛选', '点击筛选', '点击筛选', '点击筛选', '已筛选', '点击筛选',
    ])
    expect(cards.map((card) => card.attributes('aria-pressed'))).toEqual(['false', 'false', 'false', 'false', 'true', 'false'])
    await cards[2]!.trigger('click')
    expect(wrapper.emitted('select')).toEqual([['active']])
  })
})
