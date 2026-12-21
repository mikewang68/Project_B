import { RouterLinkStub, shallowMount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import TrackPlayback from './TrackPlayback.vue'
import type { TrackReview } from './trackReview'

const review: TrackReview = {
  fenceCount: 1,
  frames: [
    { sample: 0, point: { x: 20, y: 50 }, label: '采样 1/2', time: '10:00' },
    { sample: 0, point: { x: 40, y: 50 }, label: '采样 1 → 2', time: '10:00 → 10:10' },
    { sample: 1, point: { x: 80, y: 50 }, label: '采样 2/2', time: '10:10' },
  ],
  events: [{ fenceId: 'F-1', name: '南侧危险区', action: '进入', frame: 1 }],
}

describe('TrackPlayback', () => {
  it('shows the current frame and emits a user seek without exposing internal state', async () => {
    const wrapper = shallowMount(TrackPlayback, { global: { stubs: { ElIcon: true, RouterLink: RouterLinkStub } }, props: { playing: false, index: 0, speed: 1, review } })
    expect(wrapper.text()).toContain('采样 1/2')
    expect(wrapper.text()).toContain('10:00')

    await wrapper.get('input[type="range"]').setValue('1')
    expect(wrapper.emitted('seek')).toEqual([[1]])
  })

  it('lets users jump to a visible fence event and exposes its current state', async () => {
    const wrapper = shallowMount(TrackPlayback, { global: { stubs: { ElIcon: true, RouterLink: RouterLinkStub } }, props: { playing: false, index: 0, speed: 1, review } })
    const event = wrapper.get('.review-event')
    expect(event.text()).toContain('进入')
    expect(event.text()).toContain('南侧危险区')

    await event.trigger('click')
    expect(wrapper.emitted('jump')).toEqual([[1]])

    await wrapper.setProps({ index: 1 })
    expect(wrapper.get('.review-event').attributes('aria-current')).toBe('step')
    expect(wrapper.findComponent(RouterLinkStub).props('to')).toEqual({ path: '/fences', query: { fence: 'F-1' } })
  })

  it('disables playback for a single sample and keeps exit available', async () => {
    const wrapper = shallowMount(TrackPlayback, {
      global: { stubs: { ElIcon: true, RouterLink: RouterLinkStub } },
      props: { playing: false, index: 0, speed: 1, review: { frames: review.frames.slice(0, 1), events: [], fenceCount: 1 } },
    })
    expect(wrapper.get('input').attributes('disabled')).toBeDefined()
    expect(wrapper.get('.track-playback__main').attributes('disabled')).toBeDefined()
    await wrapper.get('.track-playback__exit').trigger('click')
    expect(wrapper.emitted('exit')).toHaveLength(1)
  })

  it('explains when no current CAD fence or no crossing is available', () => {
    const wrapper = shallowMount(TrackPlayback, {
      global: { stubs: { ElIcon: true, RouterLink: RouterLinkStub } },
      props: { playing: false, index: 0, speed: 1, review: { frames: review.frames, events: [], fenceCount: 0 } },
    })
    expect(wrapper.text()).toContain('暂无可用的已生效围栏')
  })
})
