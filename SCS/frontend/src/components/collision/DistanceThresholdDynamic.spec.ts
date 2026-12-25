import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import DistanceIndicator from './DistanceIndicator.vue'
import DistanceTrendChart from './DistanceTrendChart.vue'
import { usePlatformConfigStore } from '@/stores/platformConfig'

describe('碰撞阈值标尺接入 SYS 动态参数', () => {
  it('未传阈值时使用默认 10/6/3，不依赖 Pinia（兼容纯组件挂载）', () => {
    const indicator = mount(DistanceIndicator, { props: { distance: 7.5, risk: '预警', radarDown: false } })
    expect(indicator.text()).toContain('10m')
    expect(indicator.text()).toContain('6m')
    expect(indicator.text()).toContain('3m')
  })

  it('store 从 SYS 读取动态阈值后下发到标尺与趋势图', () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = usePlatformConfigStore()
    store.applyEffectiveConfig({
      projectId: 'PROJECT_B', regionId: 'SHEN_TIE', subsystemCode: 'SCS', source: 'SYS',
      values: {
        'collision.distance.warningThresholdM': '14',
        'collision.distance.severeThresholdM': '8',
        'collision.distance.urgentThresholdM': '4',
      },
      refreshedAt: '2026-12-25T02:00:00Z',
    })
    const t = store.collisionThresholds
    const indicator = mount(DistanceIndicator, {
      props: { distance: 7.5, risk: '预警', radarDown: false, warningM: t.warning, severeM: t.severe, urgentM: t.urgent },
    })
    expect(indicator.text()).toContain('14m')
    expect(indicator.text()).toContain('8m')
    expect(indicator.text()).toContain('4m')

    const chart = mount(DistanceTrendChart, {
      props: { points: [{ label: '现在', value: 9 }], risk: '预警', warningM: t.warning, severeM: t.severe, urgentM: t.urgent },
    })
    expect(chart.find('.threshold-labels').text()).toContain('预警 14m')
    expect(chart.find('.threshold-labels').text()).toContain('严重 8m')
    expect(chart.find('.threshold-labels').text()).toContain('紧急 4m')
  })

  it('趋势图 Y 轴刻度与阈值标签位置随动态阈值联动（HC-04）', () => {
    const chart = mount(DistanceTrendChart, {
      props: { points: [{ label: '现在', value: 12 }], risk: '预警', warningM: 15, severeM: 9, urgentM: 5 },
    })
    const yLabels = chart.findAll('.chart-y-labels span').map((el) => el.text())
    expect(yLabels).toEqual(['27m', '18m', '9m', '0m'])
    const labels = chart.findAll('.threshold-label')
    expect(labels).toHaveLength(3)
    expect(labels[0]!.attributes('style')).toContain('top: 101px')
    expect(labels[1]!.attributes('style')).toContain('top: 141px')
    expect(labels[2]!.attributes('style')).toContain('top: 167px')
  })

  it('距离标尺色带宽度与刻度列宽随动态阈值联动（HC-05）', () => {
    const indicator = mount(DistanceIndicator, {
      props: { distance: 8.5, risk: '预警', radarDown: false, warningM: 12, severeM: 9, urgentM: 6 },
    })
    expect(indicator.find('.distance-scale__bar .emergency').attributes('style')).toMatch(/width:\s*30(?:\.00)?%/)
    expect(indicator.find('.distance-scale__bar .severe').attributes('style')).toMatch(/width:\s*15(?:\.00)?%/)
    expect(indicator.find('.distance-scale__bar .warning').attributes('style')).toMatch(/width:\s*15(?:\.00)?%/)
    expect(indicator.find('.distance-scale__labels').attributes('style')).toMatch(/30(?:\.00)?%\s+15(?:\.00)?%\s+15(?:\.00)?%\s+1fr/)
  })
})
