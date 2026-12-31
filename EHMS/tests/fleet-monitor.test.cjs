const {test}=require("node:test");
const assert=require("node:assert/strict");
const {key,svg,options}=require("../web/fleet-glyphs.js");
const {tone,pages,groupsOf}=require("../web/fleet-monitor.js");

test("18 list types have distinct SVG silhouettes; extension only accepts built-in keys",()=>{
  const codes=[...Array.from({length:12},(_,i)=>"P"+String(i+1).padStart(2,"0")),...Array.from({length:6},(_,i)=>"S"+(i+14))];
  const glyphs=codes.map(c=>key({code:"CAT-"+c+"-01"}));
  assert.equal(new Set(glyphs).size,18);
  assert.equal(new Set(glyphs.map(k=>svg(k).match(/ d="([^"]+)"/)[1])).size,18);
  assert.equal(options.length,19);
  assert.equal(key({animationKey:"<unsafe>",type:"轨道衡"}),"rail-scale");
  assert.equal(key({code:"SILO-41",type:"筒仓",animationKey:"silo"}),"silo");
});

test("polling reads 248 devices without a one-page cap and rejects partial versions",async()=>{
  const make=(page,size,total)=>({page,totalPages:2,totalElements:total,
    content:Array.from({length:size},(_,i)=>({code:"DEVICE-"+(page*200+i)}))});
  const called=[];
  const result=await pages(async path=>{called.push(path);return path.includes("page=0")?make(0,200,248):make(1,48,248);});
  assert.equal(called.length,2);assert.equal(result.length,248);
  await assert.rejects(pages(async path=>path.includes("page=0")?make(0,200,248):make(1,48,249)),/变化/);
  await assert.rejects(pages(async path=>path.includes("page=0")?make(0,200,248):make(1,47,248)),/不完整/);
});

test("a fallen feed does not report current green and never interprets unknown as stopped",()=>{
  const now=Date.parse("2026-12-27T08:00:00Z");
  assert.equal(tone({state:"NORMAL",validUntil:"2026-12-27T07:59:59Z"},now),"UNKNOWN");
  assert.equal(tone({state:"STOPPED",validUntil:"2026-12-27T08:01:00Z"},now),"STOPPED");
  assert.equal(tone({state:"FAULT"},now,true),"UNKNOWN");
  assert.equal(tone({state:"UNKNOWN"},now),"UNKNOWN");
  assert.equal(groupsOf([{code:"S2",area:"粉料",type:"筒仓",state:"WARNING"},{code:"S10",area:"粉料",type:"筒仓",state:"WARNING"}],
    "筒仓","WARNING",now,false)[0].rows.map(r=>r.code).join(","),"S2,S10");
});
