import { mount } from '@vue/test-utils'
import { describe, expect, it, vi } from 'vitest'
import { defineComponent } from 'vue'
import AlertReviewDialog from './AlertReviewDialog.vue'
import type { AlertEvent, TreatmentResult } from '@/types/alert'

vi.mock('element-plus/es', () => ({
  ElDialog: defineComponent({ template: '<div><slot name="header" /><slot /><slot name="footer" /></div>' }),
}))

const treatment: TreatmentResult = {
  measures: ['人员已撤离'], result: '风险已解除', note: '护栏已加固',
  submitTime: '12:00:00', submittedAt: '2026-09-04T12:00:00+08:00', handler: '李娜',
}

function mountDialog(overrides: Partial<AlertEvent> = {}, extra: Partial<TreatmentResult> = {}) {
  const alert = { id: 'ALM-1', title: '人员越界', risk: '预警', treatment: { ...treatment, ...extra }, ...overrides } as AlertEvent
  return mount(AlertReviewDialog, {
    props: { modelValue: true, alert },
    global: {
      directives: { permission: {} },
      stubs: { ElInput: defineComponent({ name: 'ElInput', props: ['modelValue'], emits: ['update:modelValue'], template: '<textarea />' }) },
    },
  })
}

describe('AlertReviewDialog', () => {
  it('names the real risk level and shows the note and dated submit time', () => {
    const text = mountDialog().text()
    expect(text).toContain('预警事件复核')
    expect(text).toContain('护栏已加固')
    expect(text).toContain('09-04 12:00:00')
  })

  it('shows the uploaded photos, or says that there are none', () => {
    const photos = [{ id: 'PHOTO-1', name: 'a.jpg', contentType: 'image/jpeg', size: 1, uploaderId: 'U-1', uploadedAt: '2026-09-04T12:00:00+08:00', uploadedBy: '李娜' }]
    expect(mountDialog({}, { photos }).findAll('img')).toHaveLength(1)
    const empty = mountDialog()
    expect(empty.find('img').exists()).toBe(false)
    expect(empty.text()).toContain('未上传照片')
    expect(empty.text()).not.toContain('附件')
  })

  it('needs a typed reason before the result can be rejected', async () => {
    const wrapper = mountDialog()
    const reject = wrapper.findAll('button').find((b) => b.text().includes('驳回'))!
    expect(reject.attributes('disabled')).toBeDefined()
    wrapper.findComponent({ name: 'ElInput' }).vm.$emit('update:modelValue', ' 证据不足 ')
    await wrapper.vm.$nextTick()
    await reject.trigger('click')
    expect(wrapper.emitted('reject')).toEqual([['证据不足']])
  })
})
