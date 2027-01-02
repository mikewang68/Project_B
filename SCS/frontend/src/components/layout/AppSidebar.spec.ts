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
vi.mock('@/views/CollisionOverviewView.vue', () => ({ default: { render: () => null } }))
vi.mock('@/views/OperationsView.vue', () => ({ default: { render: () => null } }))
vi.mock('@/views/TaskReviewView.vue', () => ({ default: { render: () => null } }))
vi.mock('@/views/SixLayerInterlockMonitorView.vue', () => ({ default: { render: () => null } }))
vi.mock('@/views/AuditLogView.vue', () => ({ default: { render: () => null } }))
vi.mock('@/views/ForbiddenView.vue', () => ({ default: { render: () => null } }))
let router: ReturnType<typeof createAppRouter>

const EXPECTED_PATHS = [
  '/overview',
  '/people',
  '/fences',
  '/devices',
  '/ai',
  '/ai/models',
  '/alarms',
  '/operations/task-review',
  '/analytics',
  '/rules',
  '/operations',
  '/operations/interlock-nodes',
  '/operations/audit-logs',
]

async function mountSidebar(userOverrides?: Partial<NonNullable<ReturnType<typeof useAuthStore>['user']>>) {
  router = createAppRouter()
  const pinia = createPinia()
  setActivePinia(pinia)
  // 分组权限码（docs/scs_module_menu.csv）：真实账号需由 IAM 一并授予，否则整组不渲染
  const GROUP_PERMISSIONS = ['safety:work:view', 'safety:event:view', 'safety:sys:view']
  const user = {
    id: 'scs-admin',
    name: 'SCS Admin',
    role: 'ADMIN',
    team: '',
    shift: 'day',
    online: true,
    permissions: [...Object.values(pagePermissions), ...GROUP_PERMISSIONS],
    ...userOverrides,
  }
  const auth = useAuthStore()
  auth.setCurrentUser(user)
  vi.spyOn(auth, 'ensureLoaded').mockResolvedValue(user)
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
  it('渲染含 4 个高频显性入口在内的 13 个侧栏业务菜单，且单窗跳转不新增 _blank', async () => {
    const wrapper = await mountSidebar()
    const links = wrapper.findAll('.nav-link:not(.nav-link--external)')
    expect(links).toHaveLength(13)
    const hrefs = links.map((l) => l.attributes('href'))
    for (const path of EXPECTED_PATHS) {
      expect(hrefs).toContain(path)
    }
    for (const link of links) {
      expect(link.attributes('target')).toBeUndefined()
    }
    expect(wrapper.text()).toContain('设备防碰撞')
    expect(wrapper.text()).toContain('任务主线复盘')
    expect(wrapper.text()).toContain('六层联锁监视')
    expect(wrapper.text()).toContain('审计日志台账')
  })

  it('L4_OPERATOR 受限角色严格隐藏无权访问的高频显性入口（0 越权露出）', async () => {
    const wrapper = await mountSidebar({
      id: 'u-l4',
      name: '受限操作员',
      role: 'OPERATOR',
      centralAdminLevel: 'L4_OPERATOR',
      permissions: ['safety:home:map:view', 'safety:person:map:view', 'safety:work:view'],
      menuOperations: {
        'SCS:overview': ['VIEW'],
        'SCS:people': ['VIEW'],
      },
    })
    const hrefs = wrapper.findAll('.nav-link:not(.nav-link--external)').map((l) => l.attributes('href'))
    expect(hrefs).toEqual(['/overview', '/people'])
    expect(hrefs).not.toContain('/devices')
    expect(hrefs).not.toContain('/operations/task-review')
    expect(hrefs).not.toContain('/operations/interlock-nodes')
    expect(hrefs).not.toContain('/operations/audit-logs')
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

  it('当前路由变化时 active 项由 Router 驱动唯一同步（含 /operations 子路径）', async () => {
    const wrapper = await mountSidebar()
    for (const targetPath of ['/alarms', '/devices', '/operations/task-review', '/operations/interlock-nodes', '/operations/audit-logs']) {
      await router.push(targetPath)
      await wrapper.vm.$nextTick()
      const active = wrapper.findAll('.nav-link.router-link-active')
      expect(active).toHaveLength(1)
      expect(active.at(0)?.attributes('href')).toBe(targetPath)
    }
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
