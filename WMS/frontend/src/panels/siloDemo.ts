import {num,type Board,type Place} from './board'

// Independent of the shared inventory, including in the detail drawer.
export function siloDemo():Board {
  const goods=[{code:'ASH',name:'粉煤灰',spec:''},{code:'CEM',name:'水泥',spec:''}]
  const places=Array.from({length:108},(_,i):Place=>{
    const pos=i+1, enabled=pos<=40, good=goods[pos%2]!
    const amount=enabled && pos%5!==3 ? 400+(pos*673)%2550 : 0
    return {id:pos,pos,code:'SILO-'+num(pos),area:'BULK',kind:'SILO',phase:enabled?1:2,
      enabled,isolated:false,locked:false,limitKg:3000000,threshold:26,level:amount/100,
      measured:amount,updated:'0',scenario:!enabled?'STOP':pos===4?'IN':pos===7?'OUT':'NORMAL',
      lots:amount?[{...good,batch:'DEMO-'+pos,available:amount,frozen:0,allocated:0,labels:[]}]:[]}
  })
  return {preview:true,places,goods,revision:1,history:[],events:[]}
}
