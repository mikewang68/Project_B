import {mount} from '@vue/test-utils'
import {it,expect} from 'vitest'
import {arrange,flows} from './spanLayout'
import SpanLayoutEditor from './SpanLayoutEditor.vue'
import SteelPile from './SteelPile.vue'
import type {Place} from './board'

it('横排、竖排与蛇形在尾排不足时也保留完整编号和原始装填顺序',()=>{
  const list=[1,2,3,4,5,6,7,8]
  expect(arrange(list,3,'COLUMN')).toEqual([1,4,7,2,5,8,3,6])
  expect(arrange(list,3,'SNAKE')).toEqual([1,2,3,6,5,4,7,8])
  expect(list).toEqual([1,2,3,4,5,6,7,8])
  for(const flow of Object.keys(flows) as (keyof typeof flows)[]){
    for(let size=1;size<=60;size++){
      const items=Array.from({length:size},(_,i)=>i)
      for(let n=1;n<=6;n++)expect(arrange(items,n,flow).slice().sort((a,b)=>a-b)).toEqual(items)
    }
  }
})

it('预览优先恢复原位，跳过非存储编码，限制撤位并支持取消',async()=>{
  const slots=Array.from({length:10},(_,i)=>({pos:i+1,code:'01-'+String(i+1).padStart(2,'0')})) as Place[]
  const view=mount(SpanLayoutEditor,{props:{slots,area:'SP-01',revision:1,
    layout:{columns:5,flow:'ROW',removable:['01-03','01-07'],retired:['01-14']}}})
  const count=view.get('input[type=number]')
  await count.setValue('12')
  expect(view.findAll('.added').map(e=>e.text())).toEqual(['01-14','01-15'])
  await count.setValue('9')
  expect(view.get('.layout-cells').text()).not.toContain('01-07')
  await view.get('input[type=checkbox]').setValue(true)
  expect(view.get('button[type=submit]').attributes('disabled')).toBeDefined()
  for(const n of ['7','61','10.5','']){
    await count.setValue(n)
    expect(view.find('[role=alert]').exists()).toBe(true)
    expect(view.find('.layout-preview').exists()).toBe(false)
  }
  await view.get('button[type=button]').trigger('click')
  expect(view.emitted('cancel')).toHaveLength(1)
  view.unmount()
})

it('钢捆平行分层、盘条错层，空位及未知承载不画虚假库存',async()=>{
  const view=mount(SteelPile,{props:{amount:10,description:'示意',coil:false,value:40000,limit:40000}})
  const layers=()=>view.findAll('.pile-layer').map(g=>g.findAll('use').length)
  expect(layers()).toEqual([3,3,3,3])
  await view.setProps({value:23500})
  expect(layers()).toEqual([3,3,1])
  await view.setProps({coil:true,value:45000})
  expect(layers()).toEqual([4,3,2])
  await view.setProps({limit:0})
  expect(layers()).toEqual([])
  expect(view.get('text').text()).toBe('?')
  await view.setProps({amount:0,value:0})
  expect(view.get('text').text()).toBe('＋')
  view.unmount()
})
