import { RouterLinkStub, shallowMount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import EquipmentDetailDrawer from './EquipmentDetailDrawer.vue'
import type { CollisionEquipment } from '@/types/collision'

const equipment: CollisionEquipment = {
  id: 'CRANE-01', name: '龙门吊 01', type: '龙门吊', area: '龙门吊作业区', status: '作业中',
  speed: 0, direction: '轨道东西向', controlStatus: 'PLC 联锁可用', communication: '在线',
  radarStatus: '正常', lastUpdated: '2026-12-17 12:00:00', risk: '预警',
  relatedEquipment: '转运车 08', relatedEquipmentId: 'VEH-08', latestAlert: '',
}

describe('EquipmentDetailDrawer cross-module links', () => {
  it('links the paired device to its collision detail page and closes the drawer', async () => {
    const wrapper = shallowMount(EquipmentDetailDrawer, {
      props: { modelValue: true, equipment },
      global: {
        stubs: {
          ElDrawer: { props: ['modelValue'], template: '<aside v-if="modelValue"><slot /></aside>' },
          ElIcon: true,
          RouterLink: RouterLinkStub,
        },
      },
    })
    const link = wrapper.get('.equipment-detail-list a')
    expect(link.text()).toContain('转运车 08')
    expect(link.attributes('href')).toBeUndefined()
    expect(wrapper.findComponent(RouterLinkStub).props('to')).toEqual({ path: '/devices', query: { device: 'VEH-08' } })
    await link.trigger('click')
    expect(wrapper.emitted('update:modelValue')).toEqual([[false]])
  })
})
