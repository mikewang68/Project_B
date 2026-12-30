import { mount } from '@vue/test-utils'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAuthStore } from '@/stores/auth'
import { pagePermissions } from '@/permissions'
import AppSidebar from './AppSidebar.vue'
import { createAppRouter } from '@/router'
// 侧边栏测试只验证导航渲染，真实视图（echarts 等重依赖）在 jsdom 里导入过慢且与本用例无关
vi.mock('@/views/OverviewView.vue', () => ({ default: { render: () => null } }))
vi.mock('@/views/AlertCenterView.vue', () => ({ default: { render: () => null } }))
vi.mock('@/views/ForbiddenView.vue', () => ({ default: { render: () => null } }))
let router:ReturnType<typeof createAppRouter>

const EXPECTED_PATHS = [
  '/overview',
  '/people',
  '/fences',
  '/ai',
  '/ai/models',
  '/alarms',
  '/analytics',
  '/rules',
  '/operations',
]

async function mountSidebar() {
  router=createAppRouter()
  const pinia=createPinia(); setActivePinia(pinia)
  // 分组权限码（docs/scs_module_menu.csv）：真实账号需由 IAM 一并授予，否则整组不渲染
  const GROUP_PERMISSIONS = ['safety:work:view', 'safety:event:view', 'safety:sys:view']
  const user={id:'scs-admin',name:'SCS Admin',role:'ADMIN',team:'',shift:'day',online:true,
    permissions:[...Object.values(pagePermissions), ...GROUP_PERMISSIONS]}
  const auth=useAuthStore(); auth.setCurrentUser(user)
  vi.spyOn(auth,'ensureLoaded').mockResolvedValue(user)
  await router.push('/overview')
  await router.isReady()
  return mount(AppSidebar, {
    props: { open: false },
    global: { plugins: [pinia, router], stubs: { 'el-icon': { template: '<span><slot /></span>' } } },
  })
}

afterEach(() => {
  document.body.innerHTML = ''
  vi.restoreAllMocks()
})

describe('AppSidebar 导航', { timeout: 20000 }, () => {
  it('渲染精简后的 9 个侧栏业务菜单，且每个都是指向真实路由的链接', async () => {
    const wrapper = await mountSidebar()
    const links = wrapper.findAll('.nav-link:not(.nav-link--external)')
    expect(links).toHaveLength(9)
    const hrefs = links.map((l) => l.attributes('href'))
    for (const path of EXPECTED_PATHS) {
      expect(hrefs).toContain(path)
    }
  })

  it('侧栏不再单列「设备防碰撞」，但 /devices 下钻深链路由与查看权限保持可用', async () => {
    const wrapper = await mountSidebar()
    const hrefs = wrapper.findAll('.nav-link:not(.nav-link--external)').map((l) => l.attributes('href'))
    expect(hrefs).not.toContain('/devices')
    expect(wrapper.text()).not.toContain('设备防碰撞')

    const auth = useAuthStore()
    expect(auth.canPage('/devices')).toBe(true)
    const resolved = router.resolve({ path: '/devices', query: { device: 'VEH-07' } })
    expect(resolved.name).toBe('devices')
    expect(resolved.matched[0]?.name).toBe('devices')
    expect(resolved.query.device).toBe('VEH-07')
  })

  it('不存在没有目标的占位菜单（无 href 的可点击项）', async () => {
    const wrapper = await mountSidebar()
    const empty = wrapper.findAll('.nav-link:not(.nav-link--external)').filter((l) => !l.attributes('href'))
    expect(empty).toHaveLength(0)
  })

  it('大屏 / 移动端入口在新窗口打开 standalone 页面', async () => {
    const wrapper = await mountSidebar()
    const display = wrapper.findAll('.nav-link--external')
    expect(display).toHaveLength(2)
    for (const a of display) {
      expect(a.attributes('target')).toBe('_blank')
      expect(['/safety-screen', '/mobile/home']).toContain(a.attributes('href'))
    }
  })

  it('当前路由变化时 active 项由 Router 驱动同步', async () => {
    const wrapper = await mountSidebar()
    await router.push('/alarms')
    await wrapper.vm.$nextTick()
    const active = wrapper.findAll('.nav-link.router-link-active')
    expect(active).toHaveLength(1)
    expect(active.at(0)?.attributes('href')).toBe('/alarms')
  })

  it('场区名来自当前账号的授权范围，侧栏不再写死场区与边缘服务状态', async () => {
    const wrapper = await mountSidebar()
    expect(wrapper.find('.site-selector').text()).toContain('未绑定场区')
    expect(wrapper.text()).not.toContain('边缘服务运行中')

    const auth = useAuthStore()
    auth.setCurrentUser({ ...auth.user!, activeProjectId: 'PROJECT_B', activeRegionId: 'SHEN_TIE' })
    const { usePlatformConfigStore } = await import('@/stores/platformConfig')
    usePlatformConfigStore().projects = [{
      projectId: 'PROJECT_B', projectName: 'B项目', companyName: '', status: 'ACTIVE',
      regions: [{ projectId: 'PROJECT_B', regionId: 'SHEN_TIE', regionName: '深铁货场', regionType: 'YARD', status: 'ACTIVE' }],
    }]
    await wrapper.vm.$nextTick()
    expect(wrapper.find('.site-selector').text()).toContain('深铁货场')
  })
})
