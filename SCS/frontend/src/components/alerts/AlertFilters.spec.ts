import { reactive } from 'vue'
import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import AlertFilters, { type AlertFilterState } from './AlertFilters.vue'

function makeFilters(overrides: Partial<AlertFilterState> = {}): AlertFilterState {
  return reactive<AlertFilterState>({
    keyword: '',
    timeRange: '全部',
    area: '全部',
    eventType: '全部',
    risk: '全部',
    status: '全部',
    assignee: '全部',
    source: '全部',
    deviceCode: '',
    from: '',
    to: '',
    ...overrides,
  })
}

function mountFilters(filters: AlertFilterState, presetLabel = '') {
  return mount(AlertFilters, {
    props: { filters, alerts: [], presetLabel },
    global: {
      stubs: {
        ElIcon: { template: '<i><slot /></i>' },
        ElInput: { props: ['modelValue'], template: '<input :value="modelValue" />' },
        ElSelect: { props: ['modelValue'], template: '<select :value="modelValue"><slot /></select>' },
        ElOption: { props: ['label', 'value'], template: '<option :value="value">{{ label }}</option>' },
      },
    },
  })
}

describe('AlertFilters collapsible panel', () => {
  it('shows 4 primary filters by default and toggles the 7 advanced filters on click', async () => {
    const filters = makeFilters()
    const wrapper = mountFilters(filters)

    expect(wrapper.findAll('.alert-filter-primary label')).toHaveLength(4)

    const toggle = wrapper.get('[data-testid="toggle-advanced-filters"]')
    expect(toggle.text()).toBe('更多筛选')
    expect(toggle.attributes('aria-expanded')).toBe('false')
    expect(wrapper.find('[data-testid="advanced-filter-panel"]').exists()).toBe(false)

    await toggle.trigger('click')
    expect(toggle.attributes('aria-expanded')).toBe('true')
    expect(wrapper.find('[data-testid="advanced-filter-panel"]').exists()).toBe(true)
    expect(wrapper.findAll('.alert-filter-advanced label')).toHaveLength(7)

    await wrapper.get('.alert-filter-reset').trigger('click')
    expect(wrapper.emitted('reset')).toHaveLength(1)
  })

  it('auto-expands and displays active count badge when advanced filters are prefilled', () => {
    const filters = makeFilters({ source: 'AI违规', deviceCode: 'CRANE-01' })
    const wrapper = mountFilters(filters, '高风险事件（紧急 + 严重 · 未关闭）')

    const toggle = wrapper.get('[data-testid="toggle-advanced-filters"]')
    expect(toggle.text()).toBe('更多筛选 (2)')
    expect(toggle.attributes('aria-expanded')).toBe('true')
    expect(wrapper.find('[data-testid="advanced-filter-panel"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="alert-preset-banner"]').text()).toContain('高风险事件')
  })
})
