
import { mount, flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import AuditLogView from './AuditLogView.vue'
import { auditLogApi } from '@/api/auditLogs'
import { useAuthStore } from '@/stores/auth'

vi.mock('@/api/auditLogs', () => ({
  auditLogApi: { list: vi.fn(), integrity: vi.fn(), exportCsv: vi.fn() },
}))

const mocked = vi.mocked(auditLogApi)

describe('AuditLogView', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
    mocked.list.mockResolvedValue({
      total: 1, page: 1, pageSize: 20, sourceStats: { business: '1', ops: '0' },
      list: [{
        id: '1', origin: 'BUSINESS', time: '2026-12-25T02:00:00+08:00', actorType: 'USER',
        actorId: '王建国', actionCode: 'CONFIRM', deviceCode: 'CRANE-01', entityType: 'ALERT', entityId: 'ALM-1',
        summary: '确认告警成功', eventHash: 'abcdef1234567890',
      }],
    })
    mocked.integrity.mockResolvedValue({ valid: true, checkedCount: 5, detail: '审计哈希链完整', verifiedAt: '2026-12-25T02:05:00+08:00' })
  })

  it('加载审计列表并支持完整性核验', async () => {
    const wrapper = mount(AuditLogView, {
      global: { stubs: { RouterLink: { template: '<a><slot /></a>' }, ElButton: { template: '<button><slot /></button>' } } },
    })
    await flushPromises()
    expect(wrapper.text()).toContain('王建国')
    expect(wrapper.text()).toContain('CRANE-01')

    await wrapper.findAll('button').find(b => b.text().includes('校验哈希链完整性'))?.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('完整性核验通过')
  })

  it('未配置导出权限时不展示导出按钮；具备 ops:export 权限时展示', async () => {
    const auth = useAuthStore()
    const baseUser = {
      id: 'u1', name: '只读用户', role: '安全员', team: '', shift: '', online: true,
      permissions: ['safety:module:ops:view'], readOnly: false, csrfToken: '', authorizationVersion: '',
      menuOperations: null, centralAdminLevel: null, scopedRealtime: false,
    }
    auth.user = baseUser
    const noExport = mount(AuditLogView, {
      global: { stubs: { RouterLink: { template: '<a><slot /></a>' }, ElButton: { template: '<button><slot /></button>' } } },
    })
    await flushPromises()
    expect(noExport.text()).not.toContain('导出 CSV')

    auth.user = {
      ...baseUser,
      permissions: ['safety:module:ops:view', 'safety:module:ops:export'],
    }
    const withExport = mount(AuditLogView, {
      global: { stubs: { RouterLink: { template: '<a><slot /></a>' }, ElButton: { template: '<button><slot /></button>' } } },
    })
    await flushPromises()
    expect(withExport.text()).toContain('导出 CSV')

    // V2 菜单操作权限矩阵（P1-09 收紧后）：仅 VIEW 不再允许导出，须显式具备 SCS:operations:EXPORT
    auth.setCurrentUser({
      ...baseUser,
      permissions: ['safety:module:ops:view', 'safety:module:ops:export'],
      menuOperations: { 'SCS:operations': ['VIEW'] },
    })
    const scopedOpViewOnly = mount(AuditLogView, {
      global: { stubs: { RouterLink: { template: '<a><slot /></a>' }, ElButton: { template: '<button><slot /></button>' } } },
    })
    await flushPromises()
    expect(scopedOpViewOnly.text()).not.toContain('导出 CSV')

    auth.setCurrentUser({
      ...baseUser,
      permissions: ['safety:module:ops:view', 'safety:module:ops:export'],
      menuOperations: { 'SCS:operations': ['VIEW', 'EXPORT'] },
    })
    const scopedOpWithExport = mount(AuditLogView, {
      global: { stubs: { RouterLink: { template: '<a><slot /></a>' }, ElButton: { template: '<button><slot /></button>' } } },
    })
    await flushPromises()
    expect(scopedOpWithExport.text()).toContain('导出 CSV')

    auth.setCurrentUser({
      ...baseUser,
      role: 'READONLY',
      readOnly: true,
      permissions: ['safety:module:ops:view', 'safety:module:ops:export'],
      menuOperations: { 'SCS:operations': ['VIEW', 'EXPORT'] },
    })
    const readonlyAuditor = mount(AuditLogView, {
      global: { stubs: { RouterLink: { template: '<a><slot /></a>' }, ElButton: { template: '<button><slot /></button>' } } },
    })
    await flushPromises()
    expect(readonlyAuditor.text()).toContain('导出 CSV')

    auth.setCurrentUser({
      ...baseUser,
      role: 'ADMIN',
      permissions: ['safety:module:ops:view'],
      menuOperations: { 'SCS:operations': ['VIEW'] },
    })
    const adminViewOnly = mount(AuditLogView, {
      global: { stubs: { RouterLink: { template: '<a><slot /></a>' }, ElButton: { template: '<button><slot /></button>' } } },
    })
    await flushPromises()
    expect(adminViewOnly.text()).not.toContain('导出 CSV')

    auth.setCurrentUser({
      ...baseUser,
      role: 'ADMIN',
      permissions: ['safety:module:ops:view'],
      menuOperations: { 'SCS:operations': ['VIEW', 'EXPORT'] },
    })
    const adminWithOps = mount(AuditLogView, {
      global: { stubs: { RouterLink: { template: '<a><slot /></a>' }, ElButton: { template: '<button><slot /></button>' } } },
    })
    await flushPromises()
    expect(adminWithOps.text()).toContain('导出 CSV')

    auth.setCurrentUser({
      ...baseUser,
      role: 'ADMIN',
      permissions: ['safety:module:ops:view'],
      menuOperations: { 'SCS:overview': ['VIEW'] },
    })
    const adminWithoutOps = mount(AuditLogView, {
      global: { stubs: { RouterLink: { template: '<a><slot /></a>' }, ElButton: { template: '<button><slot /></button>' } } },
    })
    await flushPromises()
    expect(adminWithoutOps.text()).not.toContain('导出 CSV')
  })

  it('去除真人拼音 placeholder、透传 taskId 检索并在链截断时展示警示态（HC-15 / P1-03）', async () => {
    mocked.integrity.mockResolvedValue({
      valid: true,
      truncated: true,
      checkedCount: 50000,
      detail: '最近窗口内哈希链完整（已触及上限截断）',
      verifiedAt: '2026-12-25T02:05:00+08:00',
    })
    const wrapper = mount(AuditLogView, {
      global: { stubs: { RouterLink: { template: '<a><slot /></a>' }, ElButton: { template: '<button><slot /></button>' } } },
    })
    await flushPromises()

    const placeholders = wrapper.findAll('input').map((el) => el.attributes('placeholder') ?? '')
    expect(placeholders).toContain('请输入操作人姓名或账号')
    expect(placeholders.join(' ')).not.toContain('王建国')
    expect(placeholders.join(' ')).not.toContain('leiwen')

    await wrapper.find('input[placeholder="请输入工单号（TaskID）"]').setValue('WO-2026-88')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(mocked.list).toHaveBeenLastCalledWith(expect.objectContaining({ taskId: 'WO-2026-88', page: 1 }))

    await wrapper.findAll('button').find((b) => b.text().includes('校验哈希链完整性'))?.trigger('click')
    await flushPromises()
    expect(wrapper.find('.au-integrity').classes()).toContain('is-warn')
    expect(wrapper.text()).toContain('窗口核验通过（已截断）')
  })
})
