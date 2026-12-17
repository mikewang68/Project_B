import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { nextTick } from 'vue'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { mapAreas } from '@/adapters/mapSearch'
import { mapPerson } from '@/adapters/overview'
import { mapPersonnelList } from '@/adapters/personnel'
import { personnelApi } from '@/api/personnel'
import { useAuthStore } from '@/stores/auth'
import MapNavigator from './MapNavigator.vue'

vi.mock('@/api/personnel', () => ({ personnelApi: { list: vi.fn() } }))

const list = vi.mocked(personnelApi.list)
const person = mapPerson({ id: 'P-MAP', name: '张三', x: 10, y: 20 })
const target = { kind: 'person', id: person.id, name: person.name, points: [{ x: 10, y: 20 }] }
const viewer = {
  id: 'account-a', name: '测试', role: 'operator', team: '巡检', shift: 'day', online: true,
  permissions: ['safety:home:map:view'], authorizationVersion: 'v1',
}
const operator = { ...viewer, permissions: [...viewer.permissions, 'safety:person:map:view'] }
let wrapper: VueWrapper

function render(user = viewer, people = [person]) {
  const pinia = createPinia()
  const auth = useAuthStore(pinia)
  auth.user = { ...user }
  wrapper = mount(MapNavigator, {
    attachTo: document.body,
    props: { people, equipment: [], fences: [], areaCode: 'AREA-WH-STEEL' },
    global: { plugins: [pinia] },
  })
  return auth
}

async function openSearch() {
  await wrapper.get('[aria-label="地图搜索"]').trigger('click')
  await nextTick()
  return wrapper.get<HTMLInputElement>('input[type="search"]')
}

function status() { return wrapper.get('[role="status"]').text() }
function personnel(jobNo: string) {
  return mapPersonnelList({ list: [{ id: person.id, jobNo }] })
}
function delayLookup() {
  let finish!: (response: ReturnType<typeof mapPersonnelList>) => void
  list.mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
  return () => finish(personnel('JOB-OLD'))
}

afterEach(() => {
  wrapper.unmount()
  setActivePinia(undefined)
  list.mockReset()
})

describe('地图导航与搜索', () => {
  it('展示八个分区并标出当前分区，支持定位分区和复位到全部站场', async () => {
    render()
    const opener = wrapper.get('[aria-label="区域快速导航"]')
    await opener.trigger('click')
    await nextTick()
    const areas = wrapper.findAll('[aria-label^="定位分区 "]')
    expect(areas).toHaveLength(8)
    expect(areas.map(row => row.text())).toEqual(mapAreas.map(area => area.name))
    expect(wrapper.get('li.active button').attributes('aria-label')).toContain('AREA-WH-STEEL')
    expect(wrapper.get('ul button').text()).toBe('全部站场')
    expect(document.activeElement).toBe(wrapper.get('ul button').element)

    await areas[0]!.trigger('click')
    expect(wrapper.emitted('choose')).toEqual([[mapAreas[0], false]])
    expect(document.activeElement).toBe(opener.element)
    await opener.trigger('click')
    await wrapper.get('ul button').trigger('click')
    expect(wrapper.emitted('reset')).toEqual([[]])
    expect(opener.attributes('aria-expanded')).toBe('false')
  })

  it('搜索框和结果间可用方向键移动焦点，Escape 关闭并将焦点还给搜索按钮', async () => {
    render()
    const field = await openSearch()
    expect(document.activeElement).toBe(field.element)
    await field.trigger('keydown', { key: 'Enter' })
    expect(wrapper.emitted('choose')).toBeUndefined()
    await field.setValue('张三')
    const first = wrapper.get('[aria-label="定位人员 张三 P-MAP"]')
    await field.trigger('keydown', { key: 'ArrowDown' })
    expect(document.activeElement).toBe(first.element)
    await first.trigger('keydown', { key: 'ArrowUp' })
    expect(document.activeElement).toBe(field.element)
    await field.trigger('keydown', { key: 'Escape' })
    expect(wrapper.find('input').exists()).toBe(false)
    expect(document.activeElement).toBe(wrapper.get('[aria-label="地图搜索"]').element)
  })

  it('中文输入法选词时回车不会定位，确认输入后回车定位首项', async () => {
    render()
    const field = await openSearch()
    await field.setValue('张')
    await field.trigger('compositionstart')
    await field.trigger('keydown', { key: 'Enter', isComposing: true })
    expect(wrapper.emitted('choose')).toBeUndefined()
    expect(document.activeElement).toBe(field.element)
    field.element.value = '张三'
    await field.trigger('compositionend')
    await field.trigger('keydown', { key: 'Enter' })
    expect(wrapper.emitted('choose')).toEqual([[expect.objectContaining(target), false]])
  })
})

describe('地图人员工号和手环补全', () => {
  it('只有概览权限时不请求人员接口，仍能按地图编号定位', async () => {
    render()
    const field = await openSearch()
    await field.setValue('JOB-MAP')
    expect(status()).toBe('当前地图没有匹配项')
    await field.setValue(person.id)
    await field.trigger('keydown', { key: 'Enter' })
    expect(wrapper.emitted('choose')).toEqual([[expect.objectContaining(target), false]])
    expect(list).not.toHaveBeenCalled()
  })

  it('已有工号和手环编号时直接搜索本地图，无需补全', async () => {
    render(operator, [{ ...person, jobNo: 'JOB-LOCAL', braceletId: 'BAND-LOCAL' }])
    const field = await openSearch()
    await field.setValue('BAND-LOCAL')
    expect(status()).toBe('找到 1 项')
    expect(list).not.toHaveBeenCalled()
  })

  it('有权限且开始检索后才补全，按 ID 关联，跟随使用地图上的姓名和坐标', async () => {
    list.mockResolvedValueOnce(mapPersonnelList({ list: [
      { id: 'P-OTHER', name: person.name, jobNo: 'JOB-OTHER', x: 30, y: 40 },
      { id: person.id, name: '旧姓名', jobNo: 'JOB-MAP', bracelet: 'BAND-MAP', braceletId: 'TAG-MAP', x: 50, y: 60 },
    ] }))
    render(operator)
    const field = await openSearch()
    await field.setValue('  ')
    expect(list).not.toHaveBeenCalled()
    await field.setValue('JOB-OTHER')
    await flushPromises()
    expect(status()).toBe('当前地图没有匹配项')
    expect(wrapper.find('li').exists()).toBe(false)
    for (const query of ['JOB-MAP', 'BAND-MAP', 'TAG-MAP']) {
      await field.setValue(query)
      expect(status()).toBe('找到 1 项')
      expect(wrapper.get('[aria-label^="定位人员 "]').text()).toContain(person.name)
    }
    expect(list).toHaveBeenCalledOnce()
    await wrapper.get('[aria-label="直接跟随张三"]').trigger('click')
    expect(wrapper.emitted('choose')).toEqual([[expect.objectContaining(target), true]])
  })

  it('同一账号撤销权限后立即移除已补全的工号，保留本地姓名搜索', async () => {
    list.mockResolvedValueOnce(personnel('JOB-MAP'))
    const auth = render(operator)
    const field = await openSearch()
    await field.setValue('JOB-MAP')
    await flushPromises()
    expect(status()).toBe('找到 1 项')
    auth.user = { ...viewer }
    await nextTick()
    expect(status()).toBe('当前地图没有匹配项')
    await field.setValue(person.name)
    expect(status()).toBe('找到 1 项')
    expect(list).toHaveBeenCalledOnce()
  })

  it.each([
    ['撤销权限后重新授权', viewer],
    ['切换账号', { ...operator, id: 'account-b' }],
    ['更新授权版本', { ...operator, authorizationVersion: 'v2' }],
  ] as const)('%s 后，旧请求迟到不能覆盖新请求的结果', async (_, nextUser) => {
    const finishOld = delayLookup()
    list.mockResolvedValueOnce(personnel('JOB-NEW'))
    const auth = render(operator)
    let field = await openSearch()
    await field.setValue('JOB-OLD')
    expect(status()).toBe('正在核对工号和手环…')
    auth.user = { ...nextUser }
    await nextTick()
    if (nextUser === viewer) {
      expect(status()).toBe('当前地图没有匹配项')
      auth.user = { ...operator }
    } else {
      expect(wrapper.find('input').exists()).toBe(false)
      field = await openSearch()
      expect(field.element.value).toBe('')
    }
    await field.setValue('JOB-NEW')
    await flushPromises()
    expect(list).toHaveBeenCalledTimes(2)
    expect(status()).toBe('找到 1 项')
    finishOld()
    await flushPromises()
    expect(status()).toBe('找到 1 项')
    await field.setValue('JOB-OLD')
    expect(status()).toBe('当前地图没有匹配项')
    expect(wrapper.find('li').exists()).toBe(false)
  })

  it('接口失败时提示工号和手环暂不可查，仍能按姓名定位地图人员', async () => {
    list.mockRejectedValueOnce(new Error('offline'))
    render(operator)
    const field = await openSearch()
    await field.setValue(person.name)
    await flushPromises()
    expect(status()).toBe('找到 1 项 · 工号和手环暂不可查')
    await field.trigger('keydown', { key: 'Enter' })
    expect(wrapper.emitted('choose')).toEqual([[expect.objectContaining(target), false]])
  })
})
