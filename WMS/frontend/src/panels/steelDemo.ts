import {num,storage,slotStatus,type Board,type Place,type Good} from './board'
import {flows,type Layout,type Flow} from './spanLayout'

// 共享站演示只保存图面选择。不读取台账或本机数据库，不向业务服务提交数据。
const key='wms.steel.preview.v1'
const goods:Good[]=['R16','W10','R20','R25','W08'].map(code=>({
  code,name:code.startsWith('R')?'螺纹钢':'盘条',spec:'Φ'+Number(code.slice(1))
}))
type Design={codes:string[];columns:number;flow:Flow}
type Designs=Record<string,Design>
function sample(span:number,pos:number):Place{
  const code=num(span)+'-'+num(pos)
  const p:Place={id:span*100+pos,code,area:'SP-'+num(span),crane:'QC-'+num(span),pos,phase:1,
    kind:pos===11?'TRANSFER':pos===12?'TRAFFIC':pos===13?'NO_STORAGE':'STEEL_STORAGE',
    isolated:span===11,enabled:code!=='04-10',locked:['02-06','05-06'].includes(code),
    updated:'0',limitKg:code==='01-02'?36000:40000,lots:[]}
  if(!storage(p)){p.limitKg=0;return p}
  if(pos===9)p.material='盘条'
  if(pos===10)p.material='螺纹钢'
  if(pos>10 || (span+pos)%4===0)return p
  const qty=code==='01-02'?17:3+(span*5+pos*3)%11
  const frozen=['01-04','09-07'].includes(code)?2:0,allocated=code==='01-08'?1:0
  const good=goods[pos===9?4:pos===10||['01-01','01-02','01-04'].includes(code)?0:(span+pos)%5]!
  p.lots.push({...good,batch:'PC-'+code,available:qty-frozen-allocated,frozen,allocated,
    labels:Array.from({length:qty},(_,i)=>({label:'SIM-'+code+'-'+num(i+1),
      kg:code==='02-01'&&!i?0:1950+((i+1)*31+p.id*17)%190}))})
  return p
}
function designs():Designs{
  try{return JSON.parse(sessionStorage.getItem(key)??'{}')??{}}catch{return {}}
}
export function saveDemo(area:string,layout:Design){
  sessionStorage.setItem(key,JSON.stringify({...designs(),[area]:layout}))
}
export function steelDemo(target?:{spanCount:number;slotsPerSpan:number}):Board{
  const settings=designs(),places:Place[]=[],layouts:Record<string,Layout>={}
  for(let span=1;span<=(target?.spanCount??13);span++){
    const area='SP-'+num(span),d=target?undefined:settings[area]
    const valid=d&&Array.isArray(d.codes)&&d.codes.length<=60&&Number.isInteger(d.columns)&&d.columns>=1&&d.columns<=6&&Object.hasOwn(flows,d.flow)
    const layout:Layout={columns:valid?d.columns:5,flow:valid?d.flow:'ROW',retired:[],removable:[]}
    for(let pos=1;pos<=63;pos++){
      const p=sample(span,pos)
      const empty=slotStatus(p)==='空位'
      const excluded=target ? (pos>13?pos-3:pos)>target.slotsPerSpan :
        (pos>10 || empty) && !(valid?d.codes.includes(p.code):pos<=10)
      if(storage(p) && excluded){
        layout.retired.push(p.code)
        continue
      }
      if(empty)layout.removable.push(p.code)
      places.push(p)
    }
    layouts[area]=layout
  }
  return {places,layouts,revision:1,goods,history:[],events:[],preview:true}
}
