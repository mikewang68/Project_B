import { mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import VideoSegmentGrid from './VideoSegmentGrid.vue'

const noStream = {
  systemCode: 'SCS', cameraCode: 'CAM-01', cameraName: '东大门进出通道全景球机', zoneCode: 'EAST_GATE',
  startTime: '2026-12-25T09:59:45+08:00', endTime: '2026-12-25T10:00:30+08:00',
  streamUrl: null, playbackAvailable: false, sourceStatus: 'NO_STREAM_CONFIGURED',
  fallbackHint: '暂未接入真实视频流（现场摄像头未部署）· 已定位点位与时段', attributionFallback: true,
}

describe('VideoSegmentGrid', () => {
  it('无 streamUrl 时展示友好占位卡（不空白、不假装可播放）', () => {
    const wrapper = mount(VideoSegmentGrid, { props: { segments: [noStream] } })
    expect(wrapper.find('.video-card__placeholder').exists()).toBe(true)
    expect(wrapper.text()).toContain('无实时视频')
    expect(wrapper.text()).toContain('暂未接入真实视频流（现场摄像头未部署）')
    expect(wrapper.text()).toContain('CAM-01')
    expect(wrapper.text()).toContain('东大门进出通道全景球机')
    expect(wrapper.find('video').exists()).toBe(false)
  })

  it('多片段用网格展示，点位名 / 编号 / 时段齐全', () => {
    const second = { ...noStream, cameraCode: 'CAM-02', cameraName: '1# 移动翻箱卸料室 AI 监控', zoneCode: 'TIPPER_WORKZONE' }
    const wrapper = mount(VideoSegmentGrid, { props: { segments: [noStream, second] } })
    const cells = wrapper.findAll('.video-card')
    expect(cells.length).toBe(2)
    expect(cells[0]!.text()).toContain('CAM-01')
    expect(cells[1]!.text()).toContain('CAM-02')
    expect(cells[1]!.text()).toContain('TIPPER_WORKZONE')
    expect(wrapper.find('.video-grid__cells').classes()).toContain('video-grid__cells')
  })

  it('双击弹出货位详情（纯本地信息展示），可关闭', async () => {
    const wrapper = mount(VideoSegmentGrid, { props: { segments: [noStream] } })
    expect(wrapper.find('.video-detail').exists()).toBe(false)
    await wrapper.find('.video-card').trigger('dblclick')
    const detail = wrapper.find('.video-detail')
    expect(detail.exists()).toBe(true)
    expect(detail.text()).toContain('点位详情')
    expect(detail.text()).toContain('CAM-01')
    expect(detail.text()).toContain('未配置')
    expect(detail.text()).toContain('默认 CAD 锚点兜底')
    await detail.find('button').trigger('click')
    expect(wrapper.find('.video-detail').exists()).toBe(false)
  })

  it('无数据时展示中文空态', () => {
    const wrapper = mount(VideoSegmentGrid, { props: { segments: [] } })
    expect(wrapper.find('.video-grid__empty').text()).toContain('暂无关联监控片段')
  })

  it('有 streamUrl 且 playbackAvailable=true 时才渲染播放器', () => {
    const playable = { ...noStream, streamUrl: 'https://example.invalid/clip.m3u8', playbackAvailable: true, sourceStatus: 'ONLINE' }
    const wrapper = mount(VideoSegmentGrid, { props: { segments: [playable] } })
    expect(wrapper.find('video').exists()).toBe(true)
    expect(wrapper.find('.video-card__placeholder').exists()).toBe(false)
  })
})
