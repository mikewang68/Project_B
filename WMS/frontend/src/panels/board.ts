import { apiFetch } from '@/api/http'

export type Mode = 'IN'|'OUT'|'STEEL'|'MOVE'
export type Good = {code:string;name:string;spec:string}
export type Lot = Good & {batch:string; available:number; frozen:number; allocated:number; labels:{label:string;kg:number}[]}
export interface Place {
  id:number; code:string; pos:number; kind:string; area:string; crane?:string; isolated:boolean
  enabled:boolean; locked:boolean; material?:string; limitKg:number; phase:number; scenario?:string
  threshold?:number;level?:number;measured?:number;updated:string; lots:Lot[]
}
export interface Board {
  revision:number; places:Place[]; goods:Good[]
  events:{location:string;doc:string;kind:string;delta:number;unit:string;time:string;note:string}[]
  history:{id:number;mode:string;who:string;time:string;input:string;result:string}[]
  layouts?:Record<string,import('./spanLayout').Layout>
  preview?:boolean
  liveMode?:boolean
}
export type Result = {options:{code:string;ok:boolean;reason:string}[];source?:string;target?:string;kg:number;cross:boolean}
export const names:Record<string,string> = {
  IN:'入仓试算', OUT:'罐车出库试算', STEEL:'入库选位', MOVE:'移库预检',
  SPAN_LAYOUT:'跨内货位布局',SILO_CONFIG:'筒仓模拟参数', STEEL_CONFIG:'跨位模拟参数',
  STEEL_STORAGE:'存放位',TRANSFER:'转接区',TRAFFIC:'汽车通道',NO_STORAGE:'禁放区'
}
export const states:Record<string,string> = {
  NORMAL:'正常',UNBOUND:'未接测点',IN:'进料中',OUT:'发料中',FULL:'满仓',HIGH:'高料位',FAULT:'设备故障',
  CONFLICT:'进出冲突',OCCUPIED:'任务占用',STALE:'已过期',MISSING:'缺测',STOP:'停用'
}
export const fmt=(n:number)=>n.toLocaleString('zh-CN',{maximumFractionDigits:3})
export const num=(n:number)=>String(n).padStart(2,'0')
export const time=(ms:string|number)=>new Date(+ms).toLocaleString('sv-SE',{hour12:false})
export const pct=(n:number,total:number)=>total?(100*n/total).toFixed(1)+'%':'—'
export function total<T>(list:T[],field:(v:T)=>number) {
  return list.reduce((acc,x)=>acc+field(x),0)
}
export const qty=(p:Place)=>total(p.lots,x=>x.available+x.frozen+x.allocated)
export const available=(p:Place)=>total(p.lots,x=>x.available)
export const frozen=(p:Place)=>total(p.lots,x=>x.frozen)
export const known=(p:Place)=>total(p.lots,x=>total(x.labels,b=>b.kg>0?b.kg:0))
export const unknown=(p:Place)=>total(p.lots,x=>Math.abs(x.available+x.frozen+x.allocated-x.labels.length)+x.labels.filter(b=>!(b.kg>0)).length)
export const readable=(p:Place)=>p.scenario!=='STALE' && p.scenario!=='MISSING' && p.measured!=null && p.level!=null
export const bulk=(p:Place)=>p.kind==='SILO'
export const storage=(p:Place)=>p.kind==='STEEL_STORAGE'
export const openSilo=(p:Place)=>p.phase===1 && p.enabled && p.scenario!=='STOP'
export const high=(p:Place)=>readable(p) && p.level! >= (p.threshold??Infinity)
export const alarm=(p:Place)=>openSilo(p) && p.scenario!=='UNBOUND' && (high(p)||!readable(p)||['FAULT','CONFLICT','FULL','HIGH'].includes(p.scenario??''))
export function siloStatus(p:Place) {
  if(p.phase===2)return '二期预留'
  if(!openSilo(p))return '停用'
  if(p.scenario==='UNBOUND')return qty(p)*1000>=p.limitKg&&p.limitKg>0?'满仓':qty(p)?'正常':'空仓'
  if(p.scenario!=='NORMAL')return states[p.scenario??'MISSING']??'缺测'
  return !readable(p)?'缺测':qty(p)*1000>=p.limitKg?'满仓':high(p)?'高料位':qty(p)?'正常':'空仓'
}
export function slotStatus(p:Place){
  if(!storage(p))return names[p.kind]??'非存放位'
  if(!p.enabled)return '停用'
  if(p.isolated)return '整跨隔离'
  if(p.locked)return '锁定'
  if(frozen(p))return '冻结'
  if(unknown(p))return '待核重'
  if(!(p.limitKg>0))return '未设限重'
  if(known(p)>=p.limitKg)return '满载'
  return qty(p)?'在库':'空位'
}
export const usable=(p:Place)=>storage(p)&&['空位','在库'].includes(slotStatus(p))
export function tone(p:Place){
  const s=bulk(p)?siloStatus(p):slotStatus(p)
  if(['设备故障','进出冲突','整跨隔离','停用','锁定'].includes(s))return 'red'
  if(['已过期','缺测','高料位','满仓','待核重','冻结','满载','未设限重','任务占用'].includes(s))return 'amber'
  if(['二期预留','空仓','空位'].includes(s))return 'gray'
  if(s==='发料中'||p.lots[0]?.name==='盘条')return 'purple'
  return s==='进料中'||p.lots[0]?.name==='螺纹钢'?'blue':'green'
}
export function loadPercent(weight:number, limit:number, pending:number) {
  if(!(limit>0))return '限重待定'
  if(!weight)return pending?'待核重':'0%'
  const percent=weight/limit*100
  if(percent<0.1)return pending?'待核重':'<0.1%'
  // 待核重时只显示下界，临近限重时不提前显示满载。
  if(pending)return '≥'+Math.floor(weight*1000/limit)/10+'%'
  if(percent<100 && percent>=99.95)return '>99.9%'
  return Number(percent.toFixed(1))+'%'
}
export const loadBoard=()=>apiFetch<Board>('/api/v1/panels')
export async function postPanel<T>(action:'sys-params/apply'|'trial'|'setting'|'devices'|'layout'|'health/events'|'health/recheck'|'health/signals', data:unknown) {
  const csrf=await apiFetch<{headerName:string;token:string}>('/api/v1/auth/csrf')
  return apiFetch<T>('/api/v1/panels/'+action,{method:'POST',data,headers:{[csrf.headerName]:csrf.token}})
}
