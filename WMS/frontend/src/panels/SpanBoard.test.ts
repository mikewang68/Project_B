import { mount } from '@vue/test-utils'
import { expect, it } from 'vitest'
import SpanBoard from './SpanBoard.vue'
import type { Board, Place } from './board'

it('跨位筛选保留输入和状态色，锁定优先于品种色', async () => {
  const first: Place = {
    id:1, code:'01-01', area:'01', pos:1, kind:'STEEL_STORAGE', phase:1,
    isolated:false, locked:false, enabled:true, limitKg:2000, updated:'0', lots:[]
  }
  const second = { ...first, id:2, code:'02-01', area:'02', lots:[
    { name:'盘条', code:'W', spec:'Φ8', batch:'B', available:1, frozen:0,
      allocated:0, labels:[{label:'TAG-2',kg:1000}] }
  ]}
  const board: Board = { revision:1, goods:[], events:[], history:[], places:[first,second] }
  const view = mount(SpanBoard,{props:{board,initialQuery:'',initialSpan:'01'}})
  expect(view.get('.slot').classes()).toContain('gray')
  await view.get('input').setValue('TAG-2')
  expect(view.get('.slot.match').classes()).toContain('purple')
  expect(view.get('.stack-values').text()).toContain('50%')
  expect(view.get('.span-capacity').text()).toContain('50%')
  expect(view.findAll('.steel-stack use')).toHaveLength(4)
  await view.setProps({initialSpan:'02',board:{...board,places:[first,{...second,locked:true}]}})
  expect(view.get('.slot.match').classes()).toContain('red')
  expect(view.get('.span-row.chosen').classes()).toContain('red')
  view.unmount()
})

it('堆放量取决于已知实重和限重，整跨仅汇总存放位', async () => {
  const slot: Place = {
    id:1, code:'01-01', area:'01', pos:1, kind:'STEEL_STORAGE', phase:1,
    isolated:false, locked:false, enabled:true, limitKg:4000, updated:'0',
    lots:[{ name:'螺纹钢', code:'R', spec:'Φ16', batch:'B', available:1, frozen:0,
      allocated:0, labels:[{label:'TAG-1',kg:2000}] }]
  }
  const empty = {...slot,id:2,code:'01-02',limitKg:6000,lots:[]}
  const road = {...empty,id:3,code:'01-12',kind:'TRAFFIC',limitKg:0}
  const board: Board = { revision:1, goods:[], events:[], history:[], places:[slot,empty,road] }
  const view=mount(SpanBoard,{props:{board,initialSpan:'01'}})
  const change=(patch:Partial<Place>)=>view.setProps({board:{...board,places:[{...slot,...patch},empty,road]}})
  expect(view.get('.span-capacity').text()).toContain('20%')
  expect(view.findAll('.steel-stack use')).toHaveLength(6)
  expect(view.find('.vacant use').exists()).toBe(false)
  await change({limitKg:2000})
  expect(view.findAll('.steel-stack use')).toHaveLength(12)
  expect(view.get('.slot').text()).toContain('满载')
  await change({limitKg:1600})
  expect(view.get('.stack-values').text()).toContain('125%')
  expect(view.findAll('.steel-stack use')).toHaveLength(12)
  await change({lots:[{...slot.lots[0]!,available:2}]})
  expect(view.get('.stack-values').text()).toContain('≥50%')
  expect(view.get('.span-capacity').text()).toContain('≥20%')
  await change({lots:[{...slot.lots[0]!,labels:[]}]})
  expect(view.get('.stack-values').text()).toContain('待核重')
  expect(view.get('.steel-stack text').text()).toBe('?')
  await change({limitKg:0})
  expect(view.get('.span-capacity').text()).toContain('限重待定')
  expect(view.findAll('.steel-stack use')).toHaveLength(0)
  view.unmount()
})

it('全库按跨号排序，图示设备只用于本机示例，库外铁路仅显示一次', async () => {
  const places:Place[]=Array.from({length:13},(_,i)=>{
    const number=String(13-i).padStart(2,'0')
    return { id:i,code:number+'-01',area:'SP-'+number,pos:1,kind:'STEEL_STORAGE',phase:1,
      isolated:false, locked:false, enabled:true, limitKg:4000, updated:'0',lots:[] }
  })
  const board: Board={ revision:1, goods:[], events:[], history:[], places }
  const view=mount(SpanBoard,{props:{board}})
  expect(view.findAll('.yard-bay')).toHaveLength(13)
  expect(view.get('.bay-free').text()).toContain('1 / 1')
  expect(view.findAll('.bridge-type.hook')).toHaveLength(4)
  expect(view.findAll('.bridge-type:not(.hook)')).toHaveLength(9)
  expect(view.findAll('.gate-crane')).toHaveLength(3)
  expect(view.findAll('.track')).toHaveLength(2)
  expect(view.get('.yard-bay').attributes('data-span')).toBe('SP-01')
  await view.get('[data-span="SP-13"]').trigger('click')
  expect(view.get('.slot').attributes('data-code')).toBe('13-01')
  expect(view.find('.steel-rail').exists()).toBe(false)
  await view.get('.lab-tools button').trigger('click')
  expect(view.find('.yard-plan').exists()).toBe(true)
  await view.setProps({board:{...board,liveMode:true}})
  expect(view.find('.bridge-type.hook').exists()).toBe(false)
  expect(view.find('.gate-crane').exists()).toBe(false)
  await view.setProps({initialSpan:'REBAR-BAY-03'})
  expect(view.get('.slot').attributes('data-code')).toBe('03-01')
  view.unmount()
})

it('不截断第十一位，非存储位置仅保留规则入口，空位可按编码查找', async () => {
  const places:Place[]=Array.from({length:11},(_,i)=>({
    id:i,code:'A-'+i,area:'SP-01',pos:i,kind:'STEEL_STORAGE',phase:1,
    isolated:false,locked:false,enabled:true,limitKg:5000,updated:'0',lots:[]
  }))
  const road={...places[0]!,id:12,code:'R-1',kind:'TRAFFIC',limitKg:0}
  const board:Board={ revision:1,goods:[],events:[],history:[],places:[...places,road] }
  const view=mount(SpanBoard,{props:{board}})
  await view.get('input').setValue('A-10')
  expect(view.findAll('.slot')).toHaveLength(11)
  expect(view.get('.slot.match').attributes('data-code')).toBe('A-10')
  expect(view.find('.floor').text()).not.toContain('汽车通道')
  await view.get('[data-zone="R-1"]').trigger('click')
  expect(view.emitted('show')?.[0]).toEqual([road,''])
  view.unmount()
})
