import { defineComponent, nextTick } from 'vue'
import { mount, flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAuthStore } from '@/stores/auth'
import type { CurrentUser } from '@/types/auth'
import type { AlertEvent } from '@/types/alert'
import { permissionDirective } from '@/directives/permission'
import { sanitizeSnapshotUrl, sanitizeStreamUrl, isSameOriginUrl } from '@/utils/mediaUrl'
import AlertDetailDrawer from '@/components/alerts/AlertDetailDrawer.vue'
import AlertEvidence from '@/components/alerts/AlertEvidence.vue'
import ManualTakeoverDialog from '@/components/collision/ManualTakeoverDialog.vue'
import RuleToolbar from '@/components/rules/RuleToolbar.vue'
import AIDetectionImage from '@/components/ai/AIDetectionImage.vue'
import VideoSegmentGrid from '@/components/video/VideoSegmentGrid.vue'
import MockAIEventButton from '@/components/ai/MockAIEventButton.vue'
import OpsToolbar from '@/components/operations/OpsToolbar.vue'

vi.mock('@/api/aiEvents', () => ({
  aiEventApi: {
    getAiEventByAlert: vi.fn().mockRejectedValue(new Error('no linked ai event')),
  },
}))

function buildSsoUser(overrides: Partial<CurrentUser> = {}): CurrentUser {
  return {
    id: 'USR-ST-01',
    name: '深铁安全员',
    role: 'OPERATOR',
    team: '安全管理组',
    shift: '白班',
    online: true,
    permissions: [
      'safety:home:map:view',
      'safety:home:map:edit',
      'safety:module:alert:view',
      'safety:module:alert:handle',
      'safety:module:alert:approve',
      'safety:module:alert:export',
      'safety:module:rule:view',
      'safety:module:rule:edit',
      'safety:module:rule:approve',
      'safety:module:rule:execute',
      'safety:module:ai:view',
      'safety:module:ai:edit',
      'safety:module:ai:model:view',
      'safety:module:ai:model:edit',
      'safety:module:ai:model:execute',
      'safety:module:collision:view',
      'safety:module:collision:execute',
      'safety:module:ops:view',
      'safety:module:ops:execute',
      'safety:module:ops:export',
      'safety:mobile:view',
      'safety:mobile:execute',
    ],
    readOnly: false,
    csrfToken: 'csrf-1',
    authorizationVersion: 'v1',
    menuOperations: {
      'SCS:overview': ['VIEW', 'EDIT'],
      'SCS:alarms': ['VIEW', 'EDIT', 'CONFIRM', 'EXPORT'],
      'SCS:rules': ['VIEW', 'ADD', 'EDIT', 'CONFIRM'],
      'SCS:ai': ['VIEW', 'EDIT'],
      'SCS:ai-models': ['VIEW', 'EDIT', 'CONFIRM', 'FAULT_ALARM'],
      'SCS:devices': ['VIEW', 'CONFIRM'],
      'SCS:operations': ['VIEW', 'CONFIRM'],
      'SCS:mobile-home': ['VIEW'],
      'SCS:mobile-alerts': ['VIEW', 'EDIT', 'CONFIRM'],
    },
    centralAdminLevel: 'L4_OPERATOR',
    scopedRealtime: true,
    activeProjectId: 'PROJECT_B',
    activeRegionId: 'SHEN_TIE',
    scopeMode: 'SCOPED',
    simulatorEnabled: false,
    ...overrides,
  }
}

function buildUrgentLinkageAlert(): AlertEvent {
  return {
    id: 'ALM-20261227-001',
    title: '车辆与龙门吊接近紧急告警',
    risk: '紧急',
    eventType: '设备防碰撞',
    time: '10:00:00',
    area: '装卸区 A',
    target: 'VEH-07 / CRANE-01',
    source: '设备防碰撞',
    status: '处理中',
    assignee: '安全员 李娜',
    ruleId: 'RULE-COL-01',
    ruleVersion: 'v1.0',
    durationSec: 45,
    evidence: {
      kind: 'collision',
      distance: 1.8,
      relSpeed: 0.9,
      trend: [4.2, 2.5, 1.8],
      radar: 'RAD-01 · 在线',
      brakeDistance: '1.2m',
    },
    linkageAvailable: true,
    linkageFailed: false,
    linkageFinished: false,
    soundLightOnly: false,
    takeover: false,
    linkage: [
      { id: 'sound-light', label: '现场声光提醒', state: 'success', detail: '已触发' },
      { id: 'plc', label: '等待设备状态回读', state: 'running', detail: '等待回执' },
    ],
    timeline: [{ time: '10:00:00', text: '生成紧急防碰撞告警', state: 'active' }],
  }
}

describe('SCS 方案 A 前端边界清零回归测试（P1-07 / P1-10 / P2-06 / P2-07）', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
  })

  it('P1-07：simulatorEnabled=false 生产模式下彻底隐藏 AlertDetailDrawer / RuleToolbar / MockAIEventButton / OpsToolbar 模拟按钮', async () => {
    const auth = useAuthStore()
    auth.setCurrentUser(buildSsoUser({ simulatorEnabled: false }))

    const drawerProd = mount(AlertDetailDrawer, {
      props: { modelValue: true, alert: buildUrgentLinkageAlert() },
      global: {
        directives: { permission: permissionDirective },
        stubs: {
          ElDrawer: { template: '<div class="drawer-stub"><slot name="header" /><slot /></div>' },
          RouterLink: { template: '<a><slot /></a>' },
        },
      },
    })
    await flushPromises()
    expect(drawerProd.find('.linkage-demo-bar').exists()).toBe(false)
    expect(drawerProd.text()).not.toContain('模拟联动失败')

    const ruleToolbarProd = mount(RuleToolbar, {
      props: { keyword: '', status: '', risk: '' },
      global: { directives: { permission: permissionDirective } },
    })
    expect(ruleToolbarProd.text()).not.toContain('模拟版本异常')
    expect(ruleToolbarProd.text()).not.toContain('模拟测试')
    expect(ruleToolbarProd.text()).toContain('冲突检查')

    const mockAiBtnProd = mount(MockAIEventButton, {
      props: { busy: false },
      global: { directives: { permission: permissionDirective } },
    })
    expect(mockAiBtnProd.text()).not.toContain('模拟 AI')

    const opsToolbarProd = mount(OpsToolbar, {
      props: { link: 'online', recovering: false },
      global: { directives: { permission: permissionDirective } },
    })
    expect(opsToolbarProd.text()).not.toContain('模拟云边断网')

    // 显式开启模拟器（开发/演示环境）时正常展示
    auth.setCurrentUser(buildSsoUser({ simulatorEnabled: true }))
    const drawerDemo = mount(AlertDetailDrawer, {
      props: { modelValue: true, alert: buildUrgentLinkageAlert() },
      global: {
        directives: { permission: permissionDirective },
        stubs: {
          ElDrawer: { template: '<div class="drawer-stub"><slot name="header" /><slot /></div>' },
          RouterLink: { template: '<a><slot /></a>' },
        },
      },
    })
    await flushPromises()
    expect(drawerDemo.find('.linkage-demo-bar').exists()).toBe(true)
    expect(drawerDemo.text()).toContain('模拟联动失败')
  })

  it('P1-10：SSO 会话下 RuleToolbar「冲突检查」按钮按 SCS:rules VIEW 正常可用（不再因 adapted:false 恒禁用）', async () => {
    const auth = useAuthStore()
    auth.setCurrentUser(buildSsoUser({
      permissions: ['safety:module:rule:view'],
      menuOperations: { 'SCS:rules': ['VIEW'] },
      readOnly: true,
    }))

    const wrapper = mount(RuleToolbar, {
      props: { keyword: '', status: '', risk: '' },
      global: { directives: { permission: permissionDirective } },
    })
    const conflictBtn = wrapper.findAll('button').find(b => b.text().includes('冲突检查'))
    expect(conflictBtn).toBeDefined()
    expect(conflictBtn!.attributes('disabled')).toBeUndefined()
    await conflictBtn!.trigger('click')
    expect(wrapper.emitted('conflict')).toHaveLength(1)
  })

  it('P2-06：ManualTakeoverDialog 去除「确认人工急停」歧义文案，严格采用 ★1.3.1/★9.3.2 现场停机人工复核表述', () => {
    const auth = useAuthStore()
    auth.setCurrentUser(buildSsoUser())

    const wrapper = mount(ManualTakeoverDialog, {
      props: { modelValue: true },
      global: {
        directives: { permission: permissionDirective },
        stubs: {
          ElDialog: { template: '<div class="dialog-stub"><slot /><slot name="footer" /></div>' },
        },
      },
    })
    const text = wrapper.text()
    expect(text).toContain('登记现场停机人工复核')
    expect(text).toContain('确认现场已停机（仅业务留痕）')
    expect(text).toContain('不下发任何停机或控制指令')
    expect(text).not.toContain('确认人工急停')
    expect(text).not.toContain('执行现场人工急停')
  })

  it('P2-07(1)：v-permission 挂载在非表单容器（<div>）时禁用子孙表单控件、设置 pointer-events:none 并在捕获阶段阻断点击与键盘激活', async () => {
    const auth = useAuthStore()
    auth.setCurrentUser(buildSsoUser({
      permissions: ['safety:module:alert:view'],
      menuOperations: { 'SCS:alarms': ['VIEW'] },
    }))

    const onChildClick = vi.fn()
    const Host = defineComponent({
      setup() {
        return { onChildClick }
      },
      template: `
        <div v-permission="{ permission: 'safety:module:alert:approve', menu: 'SCS:alarms', action: 'CONFIRM' }" class="guarded-box">
          <button type="button" class="inner-active" @click="onChildClick">审批动作</button>
          <button type="button" class="inner-preset-disabled" disabled>原本已禁用</button>
          <input class="inner-input" type="text" />
        </div>
      `,
    })

    const wrapper = mount(Host, {
      global: { directives: { permission: permissionDirective } },
    })
    const box = wrapper.find('.guarded-box').element as HTMLDivElement
    const activeBtn = wrapper.find('.inner-active').element as HTMLButtonElement
    const presetDisabledBtn = wrapper.find('.inner-preset-disabled').element as HTMLButtonElement
    const innerInput = wrapper.find('.inner-input').element as HTMLInputElement

    expect(box.dataset.permissionBlocked).toBe('1')
    expect(box.style.pointerEvents).toBe('none')
    expect(activeBtn.disabled).toBe(true)
    expect(innerInput.disabled).toBe(true)

    // 即使绕过 CSS pointer-events 直接向子元素派发 click / Enter keydown，捕获阶段拦截器也会彻底阻断
    activeBtn.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true }))
    activeBtn.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true }))
    expect(onChildClick).not.toHaveBeenCalled()

    // 动态授予权限后：容器与子控件恢复可用，但原本业务自身 disabled 的按钮保持 disabled
    auth.setCurrentUser(buildSsoUser({
      permissions: ['safety:module:alert:view', 'safety:module:alert:approve'],
      menuOperations: { 'SCS:alarms': ['VIEW', 'CONFIRM'] },
    }))
    await nextTick()

    expect(box.dataset.permissionBlocked).toBeUndefined()
    expect(box.style.pointerEvents).toBe('')
    expect(activeBtn.disabled).toBe(false)
    expect(innerInput.disabled).toBe(false)
    expect(presetDisabledBtn.disabled).toBe(true)

    await wrapper.find('.inner-active').trigger('click')
    expect(onChildClick).toHaveBeenCalledTimes(1)
  })

  it('P2-07(2)：stores/auth.ts 补齐 6 个权限码在 SSO 模式下的中央菜单动作映射', () => {
    const auth = useAuthStore()
    auth.setCurrentUser(buildSsoUser({ centralAdminLevel: 'L4_OPERATOR' }))

    expect(auth.can('safety:module:alert:export')).toBe(true)
    expect(auth.can('safety:module:ai:model:execute')).toBe(true)
    expect(auth.can('safety:mobile:view')).toBe(true)
    expect(auth.can('safety:mobile:execute')).toBe(true)
    expect(auth.can('safety:home:map:edit')).toBe(true)
    // AI 模型参数编辑属于全局配置（globalManagement=true），L4_OPERATOR 在 SSO 下必须为 false，仅 L1_SUPER 为 true
    expect(auth.can('safety:module:ai:model:edit')).toBe(false)

    auth.setCurrentUser(buildSsoUser({ centralAdminLevel: 'L1_SUPER' }))
    expect(auth.can('safety:module:ai:model:edit')).toBe(true)
  })

  it('P2-07(4)：AlertEvidence 单点防碰撞距离趋势序列不产生 0/0=NaN SVG 坐标', () => {
    const wrapper = mount(AlertEvidence, {
      props: {
        evidence: {
          kind: 'collision',
          distance: 3.6,
          relSpeed: 0.4,
          trend: [3.6],
          radar: 'RAD-02 · 在线',
          brakeDistance: '1.5m',
        },
      },
    })
    const polyline = wrapper.find('polyline')
    expect(polyline.exists()).toBe(true)
    const points = polyline.attributes('points') ?? ''
    expect(points).not.toBe('')
    expect(points).not.toContain('NaN')
    expect(points).toBe('0,49')
  })

  it('P2-07(5)：snapshotUrl 与 streamUrl 同源及协议白名单拦截跨站信标、伪协议与内嵌账密', () => {
    const origin = 'https://scs.shentie.internal'
    expect(isSameOriginUrl('https://scs.shentie.internal/api/v1/ai-events/snapshots/a.jpg', origin)).toBe(true)
    expect(isSameOriginUrl('https://scs.shentie.internal.evil.com/a.jpg', origin)).toBe(false)

    expect(sanitizeSnapshotUrl('/api/v1/ai-events/snapshots/cam01_1.jpg', origin))
      .toBe('/api/v1/ai-events/snapshots/cam01_1.jpg')
    expect(sanitizeSnapshotUrl('https://scs.shentie.internal/demo-evidence/a.png', origin))
      .toBe('https://scs.shentie.internal/demo-evidence/a.png')
    expect(sanitizeSnapshotUrl('https://evil.example.com/beacon.jpg', origin)).toBeUndefined()
    expect(sanitizeSnapshotUrl('//evil.example.com/beacon.jpg', origin)).toBeUndefined()
    expect(sanitizeSnapshotUrl('javascript:alert(1)', origin)).toBeUndefined()
    expect(sanitizeSnapshotUrl('data:image/png;base64,AAAA', origin)).toBeUndefined()
    expect(sanitizeSnapshotUrl('/api/v1/ai-events/snapshots/../secret', origin)).toBeUndefined()

    expect(sanitizeStreamUrl('https://video.shentie.internal/live/cam01.m3u8', origin))
      .toBe('https://video.shentie.internal/live/cam01.m3u8')
    expect(sanitizeStreamUrl('wss://video.shentie.internal/ws/cam01', origin))
      .toBe('wss://video.shentie.internal/ws/cam01')
    expect(sanitizeStreamUrl('/api/v1/video/proxy/cam01.m3u8', origin))
      .toBe('/api/v1/video/proxy/cam01.m3u8')
    expect(sanitizeStreamUrl('http://evil.example.com/live.mp4', origin)).toBeUndefined()
    expect(sanitizeStreamUrl('https://user:pass@video.shentie.internal/live.m3u8', origin)).toBeUndefined()
    expect(sanitizeStreamUrl('javascript:alert(1)', origin)).toBeUndefined()

    // 组件层实测：恶意外链抓拍图不渲染 <image>，非法协议视频流不渲染 <video>
    const imgWrapper = mount(AIDetectionImage, {
      props: {
        scene: 'helmet',
        boxes: [],
        camera: 'CAM-01',
        time: '10:00:00',
        snapshotUrl: 'https://evil.example.com/beacon.jpg',
      },
    })
    expect(imgWrapper.find('image').exists()).toBe(false)

    const videoWrapper = mount(VideoSegmentGrid, {
      props: {
        segments: [
          {
            cameraCode: 'CAM-01',
            cameraName: '1号枪机',
            playbackAvailable: true,
            streamUrl: 'javascript:alert(1)',
          },
        ],
      },
    })
    expect(videoWrapper.find('video').exists()).toBe(false)
  })
})
