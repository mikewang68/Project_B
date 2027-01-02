import { beforeEach, describe, expect, it, vi } from 'vitest'
import { nextTick, reactive } from 'vue'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import QuickGuideDrawer from './QuickGuideDrawer.vue'
import { useAuthStore } from '@/stores/auth'
import { pagePermissions } from '@/permissions'

const routerPush = vi.hoisted(() => vi.fn())
const routeState = vi.hoisted(() => ({ current: null as null | { fullPath: string } }))

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: routerPush }),
  useRoute: () => routeState.current!,
}))

function mountDrawer(modelValue = true) {
  return mount(QuickGuideDrawer, {
    props: { modelValue },
    global: {
      config: { globalProperties: { $router: { push: routerPush } } as never },
      stubs: {
        ElDrawer: { props: ['modelValue'], template: '<div v-if="modelValue"><slot /></div>' },
        ElIcon: { template: '<i><slot /></i>' },
      },
    },
  })
}

describe('QuickGuideDrawer', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    routerPush.mockReset()
    routeState.current = reactive({ fullPath: '/overview' })
  })

  it('renders all 4 newcomer guide sections, ★1.3.1 notice, and gates navigation buttons by auth.canPage', async () => {
    const auth = useAuthStore()
    auth.setCurrentUser({
      id: 'u-admin',
      name: '值班安全员',
      role: 'ADMIN',
      team: '',
      shift: '白班',
      online: true,
      permissions: Object.values(pagePermissions),
      menuOperations: null,
    })

    const wrapper = mountDrawer()
    const text = wrapper.text()
    expect(text).toContain('一、值班 3 步闭环动线')
    expect(text).toContain('★1.3.1')
    expect(text).toContain('不下发任何设备驱动')
    expect(text).toContain('二、容易混淆的模块一表分清')
    expect(text).toContain('安全态势 vs 安全大屏')
    expect(text).toContain('告警中心 vs AI违规识别')
    expect(text).toContain('电子围栏 vs 六层联锁监视')
    expect(text).toContain('三、2.5D 地图快捷操作小抄')
    expect(text).toContain('WASD')
    expect(text).toContain('四、常见术语人话速查')
    expect(text).toContain('TTC')
    expect(text).toContain('高空错层')
    expect(text).toContain('平行错车')
    expect(text).toContain('离线自治')
    expect(wrapper.findAll('a[target="_blank"]')).toHaveLength(0)

    await wrapper.get('[data-testid="guide-go-task-review"]').trigger('click')
    expect(routerPush).toHaveBeenCalledWith('/operations/task-review')
    expect(wrapper.emitted('update:modelValue')).toEqual([[false]])
  })

  it('hides unauthorized shortcut buttons for restricted L4_OPERATOR roles', () => {
    const auth = useAuthStore()
    auth.setCurrentUser({
      id: 'u-l4',
      name: '受限人员',
      role: 'OPERATOR',
      team: '',
      shift: '',
      online: true,
      permissions: ['safety:home:map:view'],
      centralAdminLevel: 'L4_OPERATOR',
      menuOperations: { 'SCS:overview': ['VIEW'] },
    })

    const wrapper = mountDrawer()
    expect(wrapper.find('[data-testid="guide-go-overview"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="guide-go-alarms"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="guide-go-ai"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="guide-go-task-review"]').exists()).toBe(false)
  })

  it('auto-closes drawer on external route fullPath changes only when open (P3-01)', async () => {
    const openWrapper = mountDrawer(true)
    routeState.current!.fullPath = '/alarms?preset=high-risk'
    await nextTick()
    expect(openWrapper.emitted('update:modelValue')).toEqual([[false]])
    openWrapper.unmount()

    const closedWrapper = mountDrawer(false)
    routeState.current!.fullPath = '/operations/task-review'
    await nextTick()
    expect(closedWrapper.emitted('update:modelValue')).toBeUndefined()
    closedWrapper.unmount()
  })
})
