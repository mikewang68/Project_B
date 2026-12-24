export const flows={ROW:'逐行横排',COLUMN:'逐列竖排',SNAKE:'蛇形折返'}
export type Flow=keyof typeof flows
export type Layout={columns:number; flow:Flow; removable:string[]; retired:string[]}

// 只改变展示顺序。末行不足一排时，竖排优先填满左侧各列。
export function arrange<T>(items:T[], columns:number, flow:Flow):T[] {
  const width=Math.min(items.length,columns)
  if(width<=1 || flow==='ROW')return items
  const result:T[]=[]
  const height=Math.ceil(items.length/width)
  for(let r=0;r<height;r++){
    if(flow==='SNAKE'){
      const row=items.slice(r*width,(r+1)*width)
      result.push(...(r%2?row.reverse():row))
    }else{
      let start=0
      for(let c=0;c<width;c++){
        const size=Math.floor(items.length/width)+(c<items.length%width?1:0)
        if(r<size)result.push(items[start+r]!)
        start+=size
      }
    }
  }
  return result
}
