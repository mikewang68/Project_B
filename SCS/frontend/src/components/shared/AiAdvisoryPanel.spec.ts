import { flushPromises, mount } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import AiAdvisoryPanel from './AiAdvisoryPanel.vue'
import { aiAssistantApi } from '@/api/aiAssistant'
import { ApiError } from '@/api/http'

vi.mock('@/api/aiAssistant', () => ({
  aiAssistantApi: {
    status: vi.fn(),
    alertAdvice: vi.fn(),
    aiEventAdvice: vi.fn(),
    taskSummary: vi.fn(),
  },
}))

const mocked = vi.mocked(aiAssistantApi)

describe('AiAdvisoryPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('默认仅按需触发，点击后展示任务摘要、模型版本与免责声明', async () => {
    mocked.taskSummary.mockResolvedValueOnce({
      status: 'SUCCESS',
      advisoryOnly: true,
      targetType: 'TASK_REVIEW',
      targetId: 'TL-GY000101',
      summary: '工单整体作业闭环清晰，期间触发 1 次联锁告警并完成人工确认。',
      recommendations: ['核对龙门吊防撞雷达日志', '复核作业区域清场确认记录'],
      model: 'Qwen3.8-27B',
      configVersion: 8,
      provider: 'openai-compatible',
      runtimeSource: 'SYS',
      latencyMs: 320,
      generatedAt: '2026-12-31T10:00:00+08:00',
      disclaimer: 'AI 辅助分析建议，仅供参考，不参与联锁判定或设备控制',
      errorCode: null,
      errorMessage: null,
    })

    const wrapper = mount(AiAdvisoryPanel, {
      props: {
        targetType: 'task',
        targetId: 'TL-GY000101',
        title: 'AI 复盘智能摘要',
        buttonLabel: '生成 AI 摘要',
      },
    })

    // 未点击前不主动发请求
    expect(mocked.taskSummary).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('AI 辅助分析建议，仅供参考，不参与联锁判定或设备控制')

    await wrapper.find('button.ai-advisory-panel__btn').trigger('click')
    await flushPromises()

    expect(mocked.taskSummary).toHaveBeenCalledWith('TL-GY000101')
    expect(wrapper.text()).toContain('Qwen3.8-27B · v8 · 320ms')
    expect(wrapper.text()).toContain('工单整体作业闭环清晰')
    expect(wrapper.text()).toContain('核对龙门吊防撞雷达日志')
    expect(wrapper.text()).toContain('重新生成')
  })

  it('平台未启用或降级时优雅展示业务提示，不抛未捕获异常', async () => {
    mocked.alertAdvice.mockResolvedValueOnce({
      status: 'DISABLED',
      advisoryOnly: true,
      targetType: 'ALERT',
      targetId: 'ALM-01',
      summary: null,
      recommendations: [],
      model: null,
      configVersion: null,
      provider: null,
      runtimeSource: 'DISABLED',
      latencyMs: null,
      generatedAt: '2026-12-31T10:00:00+08:00',
      disclaimer: 'AI 辅助分析建议，仅供参考，不参与联锁判定或设备控制',
      errorCode: 'AI_RUNTIME_DISABLED',
      errorMessage: '平台统一大模型热同步未启用或未配置 SYS 服务参数',
    })

    const wrapper = mount(AiAdvisoryPanel, {
      props: { targetType: 'alert', targetId: 'ALM-01' },
    })

    await wrapper.find('button.ai-advisory-panel__btn').trigger('click')
    await flushPromises()

    expect(mocked.alertAdvice).toHaveBeenCalledWith('ALM-01')
    expect(wrapper.text()).toContain('平台统一大模型热同步未启用')
    expect(wrapper.find('.ai-advisory-panel__notice--muted').exists()).toBe(true)
  })

  it('403 越权报错时展示内联错误，切换目标编号后清空旧结果', async () => {
    mocked.aiEventAdvice.mockRejectedValueOnce(new ApiError('当前账号缺少对应模块的只读权限', 403, 't-1', 'FORBIDDEN'))

    const wrapper = mount(AiAdvisoryPanel, {
      props: { targetType: 'ai-event', targetId: 'AI-E-1' },
    })

    await wrapper.find('button.ai-advisory-panel__btn').trigger('click')
    await flushPromises()
    expect(wrapper.find('[role="alert"]').text()).toContain('缺少对应模块的只读权限')

    await wrapper.setProps({ targetId: 'AI-E-2' })
    await flushPromises()
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
  })
})
