import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent } from 'vue'
import TreatmentDialog from './TreatmentDialog.vue'
import type { TreatmentPayload } from '@/api/alerts'

const canAction = vi.hoisted(() => vi.fn<() => boolean>())
vi.mock('@/stores/auth', () => ({ useAuthStore: () => ({ canAction }) }))
vi.mock('element-plus/es', () => ({
  ElDialog: defineComponent({ template: '<div><slot name="header" /><slot /><slot name="footer" /></div>' }),
}))
vi.mock('@/components/mobile/MobileEvidenceUpload.vue', () => ({
  default: defineComponent({ name: 'MobileEvidenceUpload', emits: ['add', 'remove', 'uploading'], template: '<div />' }),
}))

function mountDialog(props: { submitting?: boolean } = {}) {
  return mount(TreatmentDialog, {
    props: { modelValue: true, eventId: 'ALM-1', ...props },
    global: { directives: { permission: {} }, stubs: { ElInput: true } },
  })
}
type Dialog = ReturnType<typeof mountDialog>
const button = (wrapper: Dialog, text: string) => wrapper.findAll('button').find((b) => b.text().includes(text))!

describe('TreatmentDialog', () => {
  beforeEach(() => { canAction.mockReturnValue(true) })

  it('requires a measure and an explicit result before submitting', async () => {
    const wrapper = mountDialog()
    const submit = button(wrapper, '提交处置结果')
    expect(submit.attributes('disabled')).toBeDefined()
    await button(wrapper, '人员已撤离').trigger('click')
    expect(submit.attributes('disabled')).toBeDefined()
    await button(wrapper, '仍需观察').trigger('click')
    expect(submit.attributes('disabled')).toBeUndefined()
  })

  it('submits what was entered and never invents an attachment', async () => {
    const wrapper = mountDialog()
    await button(wrapper, '人员已撤离').trigger('click')
    await button(wrapper, '仍需观察').trigger('click')
    wrapper.findComponent({ name: 'MobileEvidenceUpload' }).vm.$emit('add', { id: 'PHOTO-1', name: 'a.jpg', thumb: '', time: '' })
    await button(wrapper, '提交处置结果').trigger('click')

    const payload = wrapper.emitted<[TreatmentPayload]>('confirm')![0]![0]
    expect(payload).toMatchObject({ result: '仍需观察', riskResolved: false, photoIds: ['PHOTO-1'], note: '' })
    expect(payload).not.toHaveProperty('attachment')
    // 由父组件在提交成功后关闭，失败时内容还在
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
  })

  it('blocks submitting while a photo is uploading or a request is in flight', async () => {
    const wrapper = mountDialog()
    await button(wrapper, '人员已撤离').trigger('click')
    await button(wrapper, '风险已解除').trigger('click')
    wrapper.findComponent({ name: 'MobileEvidenceUpload' }).vm.$emit('uploading', true)
    await flushPromises()
    expect(button(wrapper, '提交处置结果').attributes('disabled')).toBeDefined()
    wrapper.findComponent({ name: 'MobileEvidenceUpload' }).vm.$emit('uploading', false)
    await wrapper.setProps({ submitting: true })
    expect(button(wrapper, '提交中').attributes('disabled')).toBeDefined()
  })

  it('explains why photos are unavailable instead of offering an upload that would be rejected', () => {
    canAction.mockReturnValue(false)
    const wrapper = mountDialog()
    expect(wrapper.findComponent({ name: 'MobileEvidenceUpload' }).exists()).toBe(false)
    expect(wrapper.text()).toContain('没有上传现场照片的权限')
  })
})
