import { beforeEach, describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import AppHeader from './AppHeader.vue'
import type { LiveConnection } from '@/api/live'
import { useAuthStore } from '@/stores/auth'
import { usePlatformConfigStore } from '@/stores/platformConfig'

describe('AppHeader dynamic project scope', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  function mountHeader(props: { shift?: string; connection?: LiveConnection | 'polling' } = {}) {
    return mount(AppHeader, {
      props: {
        title: '安全态势',
        subtitle: '装卸作业安全运营与风险协同',
        shift: '白班',
        connection: 'connected',
        ...props,
      },
      global: {
        stubs: {
          RouterLink: { template: '<a><slot /></a>' },
          ElDropdown: { template: '<div><slot /><slot name="dropdown" /></div>' },
          ElDropdownMenu: { template: '<div><slot /></div>' },
          ElDropdownItem: { template: '<div><slot /></div>' },
          QuickGuideDrawer: { props: ['modelValue'], template: '<div data-testid="guide-drawer-stub" :data-open="String(modelValue)" />' },
          'el-icon': { template: '<i><slot /></i>' },
        },
      },
    })
  }

  it('never renders hardcoded B PROJECT when no project scope is bound', () => {
    const auth = useAuthStore()
    auth.setCurrentUser({
      id: 'U-1',
      name: '测试员',
      role: '安全员',
      team: '安全组',
      shift: 'day',
      online: true,
    })
    const wrapper = mountHeader()
    expect(wrapper.text()).not.toContain('B PROJECT')
    expect(wrapper.find('.header-eyebrow').text()).toBe('SAFETY OPERATIONS')
    expect(wrapper.find('[data-testid="active-scope-chip"]').exists()).toBe(false)
  })

  it('displays PROJECT_C scope and SYS site.title override dynamically', () => {
    const auth = useAuthStore()
    auth.setCurrentUser({
      id: 'U-C1',
      name: 'C项目安全员',
      role: 'OPERATOR',
      team: '',
      shift: 'day',
      online: true,
      activeProjectId: 'PROJECT_C',
      activeRegionId: 'SITE_C1',
      scopeMode: 'SCOPED',
      allowedScopes: [{ projectId: 'PROJECT_C', regionId: 'SITE_C1', subsystemCode: 'SCS' }],
    })
    const cfg = usePlatformConfigStore()
    cfg.projects = [
      {
        projectId: 'PROJECT_C',
        projectName: 'C项目货场',
        companyName: '',
        status: 'ACTIVE',
        regions: [{ projectId: 'PROJECT_C', regionId: 'SITE_C1', regionName: 'C站场一区', regionType: 'YARD', status: 'ACTIVE' }],
      },
    ]
    cfg.applyEffectiveConfig({
      projectId: 'PROJECT_C',
      regionId: 'SITE_C1',
      subsystemCode: 'SCS',
      source: 'SYS',
      values: { 'site.title': 'C项目安全联锁平台' },
      refreshedAt: '2026-12-23T06:00:00Z',
    })

    const wrapper = mountHeader()
    expect(wrapper.find('.header-eyebrow').text()).toBe('C项目安全联锁平台 · C项目货场 / C站场一区')
    expect(wrapper.find('[data-testid="active-scope-chip"]').text()).toContain('C项目货场 / C站场一区')
    expect(wrapper.text()).not.toContain('B PROJECT')
  })

  it.each([
    ['connected', '实时连接正常', 'online'],
    ['connecting', '正在连接', 'connecting'],
    ['reconnecting', '正在重连', 'connecting'],
    ['disconnected', '实时连接中断', 'offline'],
    ['polling', '定时刷新', 'online'],
  ] as const)('shows the real connection state %s', (connection, text, state) => {
    const chip = mountHeader({ connection }).find('.connection-chip')
    expect(chip.text()).toBe(text)
    expect(chip.attributes('data-state')).toBe(state)
  })

  it('hides the shift chip when no shift source exists', () => {
    expect(mountHeader({ shift: '' }).find('[data-testid="shift-chip"]').exists()).toBe(false)
    expect(mountHeader({ shift: '夜班' }).find('[data-testid="shift-chip"]').text()).toContain('夜班')
  })

  it('opens the quick guide drawer when clicking 使用指引 button', async () => {
    const wrapper = mountHeader()
    const btn = wrapper.get('[data-testid="quick-guide-btn"]')
    expect(btn.text()).toContain('使用指引')
    expect(wrapper.get('[data-testid="guide-drawer-stub"]').attributes('data-open')).toBe('false')
    await btn.trigger('click')
    expect(wrapper.get('[data-testid="guide-drawer-stub"]').attributes('data-open')).toBe('true')
  })
})
