import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import MapPeopleLayer from './MapPeopleLayer.vue'
import type { PersonnelPoint } from '@/types/overview'

function person(overrides: Partial<PersonnelPoint> = {}): PersonnelPoint {
  return {
    id: 'P-1', name: '巡检员', team: '一班', status: '在线', battery: 90,
    area: '钢筋库', risk: '正常', state: 'normal', x: 10, y: 10, ...overrides,
  }
}

describe('MapPeopleLayer', () => {
  it('renders a normal marker for an isolated person and a counted risk cluster for nearby people', () => {
    const wrapper = mount(MapPeopleLayer, { global: { stubs: { ElIcon: true } },
      props: {
        width: 1000,
        height: 500,
        people: [
          person({ id: 'P-1', name: '甲', x: 10, y: 10 }),
          person({ id: 'P-2', name: '乙', x: 12, y: 10, state: 'danger', risk: '高风险' }),
          person({ id: 'P-3', name: '丙', x: 13, y: 10, state: 'normal' }),
          person({ id: 'P-4', name: '丁', x: 70, y: 70 }),
        ],
      },
    })

    expect(wrapper.findAll('.personnel-marker')).toHaveLength(1)
    const cluster = wrapper.get('.map-people__cluster')
    expect(cluster.attributes('data-count')).toBe('3')
    expect(cluster.classes()).toContain('is-danger')
    expect(wrapper.findAll('.map-people__cluster')).toHaveLength(1)
  })

  it('keeps the selected person visible while the remaining overlap stays selectable in a list', async () => {
    const people = [
      person({ id: 'P-1', name: '甲', x: 20, y: 20 }),
      person({ id: 'P-2', name: '乙', x: 20, y: 20 }),
      person({ id: 'P-3', name: '丙', x: 20, y: 20 }),
    ]
    const wrapper = mount(MapPeopleLayer, { global: { stubs: { ElIcon: true } }, props: { people, selectedId: 'P-1', width: 1000, height: 500 } })

    expect(wrapper.findAll('.personnel-marker')).toHaveLength(1)
    expect(wrapper.get('.personnel-marker').attributes('aria-label')).toContain('甲')
    expect(wrapper.get('.map-people__cluster').attributes('data-count')).toBe('2')

    await wrapper.get('.map-people__cluster').trigger('click')
    expect(wrapper.emitted('focus')).toEqual([[[people[1], people[2]]]])
    expect(wrapper.findAll('.map-people__person-option')).toHaveLength(2)

    await wrapper.get('[data-person-id="P-3"]').trigger('click')
    expect(wrapper.emitted('select')).toEqual([[people[2]]])
    expect(wrapper.find('.map-people__list').exists()).toBe(false)
  })

  it('renders a single overlapping peer beside the selected person without creating a cluster of 2', () => {
    const people = [
      person({ id: 'P-1', name: '甲', x: 20, y: 20 }),
      person({ id: 'P-2', name: '乙', x: 20, y: 20, state: 'offline', status: '离线' }),
    ]
    const wrapper = mount(MapPeopleLayer, { global: { stubs: { ElIcon: true } }, props: { people, selectedId: 'P-1', width: 1000, height: 500 } })

    expect(wrapper.findAll('.personnel-marker')).toHaveLength(2)
    expect(wrapper.findAll('.map-people__cluster')).toHaveLength(0)
  })

  it('keeps an open list alive when zooming splits its render cluster', async () => {
    const people = [
      person({ id: 'P-1', name: '甲', x: 20, y: 20 }),
      person({ id: 'P-2', name: '乙', x: 22, y: 20 }),
    ]
    const wrapper = mount(MapPeopleLayer, { global: { stubs: { ElIcon: true } }, props: { people, width: 1000, height: 500 } })

    const cluster = wrapper.get('.map-people__cluster')
    cluster.element.getBoundingClientRect = () => new DOMRect(100, 50, 34, 34)
    await Promise.all([cluster.trigger('click'), wrapper.setProps({ width: 10000 })])

    expect(wrapper.find('.map-people__cluster').exists()).toBe(false)
    const panel = wrapper.get<HTMLDivElement>('.map-people__list').element
    expect(panel.style.left).toBe('142px')
    expect(panel.style.top).toBe('50px')
    expect(wrapper.findAll('.map-people__person-option').map(item => item.attributes('data-person-id')))
      .toEqual(['P-1', 'P-2'])
  })

  it('assigns a selected person to only the nearest of multiple nearby groups', () => {
    const people = [
      person({ id: 'P-1', name: '选中', x: 50 }),
      person({ id: 'P-2', name: '左一', x: 46 }),
      person({ id: 'P-3', name: '左二', x: 46 }),
      person({ id: 'P-4', name: '右一', x: 54 }),
      person({ id: 'P-5', name: '右二', x: 54 }),
    ]
    const wrapper = mount(MapPeopleLayer, { global: { stubs: { ElIcon: true } }, props: { people, selectedId: 'P-1', width: 1000, height: 500 } })

    expect(wrapper.findAll('.map-people__cluster').map(item => item.attributes('data-count')))
      .toEqual(['2', '2'])
  })

  it('keeps every person in a same-point cluster available from the list', async () => {
    const people = [
      person({ id: 'P-1', name: '甲' }),
      person({ id: 'P-2', name: '乙' }),
      person({ id: 'P-3', name: '丙' }),
    ]
    const wrapper = mount(MapPeopleLayer, { global: { stubs: { ElIcon: true } }, props: { people, width: 300, height: 160 } })

    await wrapper.get('.map-people__cluster').trigger('click')
    expect(wrapper.findAll('.map-people__person-option').map(item => item.attributes('data-person-id')))
      .toEqual(['P-1', 'P-2', 'P-3'])
  })
})
