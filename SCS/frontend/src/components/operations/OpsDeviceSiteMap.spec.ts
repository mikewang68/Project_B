import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import OpsDeviceSiteMap from './OpsDeviceSiteMap.vue'
import type { DeviceCategory } from '@/types/operations'

const categories: DeviceCategory[] = [
  {
    kind: '摄像头',
    total: 2,
    devices: [
      { id: 'CAM-03', name: '装卸区 A 球机', kind: '摄像头', state: 'normal', issue: '', edgeId: 'EDGE-01', area: '装卸区 A' },
      { id: 'CAM-05', name: '铁路线 B 枪机', kind: '摄像头', state: 'fault', issue: '画面模糊', edgeId: 'EDGE-01', area: '龙门吊作业区' },
    ],
  },
  {
    kind: '定位基站',
    total: 1,
    devices: [
      { id: 'UWB-N01', name: '北侧基站', kind: '定位基站', state: 'normal', issue: '', edgeId: 'EDGE-02', area: '翻箱机区' },
    ],
  },
]

describe('OpsDeviceSiteMap', () => {
  it('renders devices on CAD site map, supports abnormal filter, and emits diagnose on marker click', async () => {
    const wrapper = mount(OpsDeviceSiteMap, {
      props: { categories },
      global: { stubs: { SitePlanLayer: true } },
    })

    expect(wrapper.findAll('.minimap-marker')).toHaveLength(3)
    await wrapper.get('.ops-site-map__only input').setValue(true)
    expect(wrapper.findAll('.minimap-marker')).toHaveLength(1)

    await wrapper.get('.minimap-marker').trigger('click')
    expect(wrapper.emitted('diagnose')?.[0]?.[0]).toMatchObject({ id: 'CAM-05' })
  })
})
