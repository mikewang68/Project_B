import {it,expect,vi} from 'vitest'
import {mount} from '@vue/test-utils'
import {steelDemo} from './steelDemo'
import SpanBoard from './SpanBoard.vue'
import {storage,qty,total} from './board'
import * as board from './board'

it('共享演示按标签页独立配置，不请求业务写入，不污染实时数据',async()=>{
  sessionStorage.clear()
  const post=vi.spyOn(board,'postPanel')
  const data=steelDemo()
  expect(data.places.filter(storage)).toHaveLength(130)
  expect(total(data.places,qty)).toBe(786)
  const view=mount(SpanBoard,{props:{board:data,editable:true,initialSpan:'SP-01'}})
  await view.get('.layout-action').trigger('click')
  await view.get('input[type=number]').setValue('12')
  await view.get('.layout-editor select').setValue('4')
  await view.get('form').trigger('submit')
  expect(post).not.toHaveBeenCalled()
  expect(view.emitted('refresh')).toHaveLength(1)
  const next=steelDemo()
  expect(next.layouts?.['SP-01']?.columns).toBe(4)
  expect(next.layouts?.['SP-02']?.columns).toBe(5)
  expect(next.places.filter(storage)).toHaveLength(132)
  expect(next.places.find(p=>p.code==='01-11')?.kind).toBe('TRANSFER')
  expect(data.places.filter(storage)).toHaveLength(130)
  view.unmount()
  post.mockRestore()
  sessionStorage.clear()
})

it('SYS 布局预览支持扩缩，保留 11～13 功能位，不污染原布局',()=>{
  for(const [spanCount,slotsPerSpan] of [[15,12],[10,3],[1,60]] as const){
    const p=steelDemo({spanCount,slotsPerSpan}).places
    expect(p.filter(storage)).toHaveLength(spanCount*slotsPerSpan)
    expect(p.filter(x=>!storage(x))).toHaveLength(spanCount*3)
    expect(p.filter(storage).every(x=>x.pos<11||x.pos>13)).toBe(true)
  }
  expect(steelDemo().places.filter(storage)).toHaveLength(130)
})
