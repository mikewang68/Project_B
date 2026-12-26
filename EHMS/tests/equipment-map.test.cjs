const {test}=require('node:test');
const assert=require('node:assert/strict');
const {classify,partState,join}=require('../web/equipment-map.js');
const geometry=require('../web/equipment-schematics.js');
const code='CAT-P01-01',component=code+'-SILO';
test('only open alerts with unambiguous component mapping take precedence over pending sensors',()=>{
  const alarm={deviceCode:code,component:'仓体',status:'处理中'};
  const parts=[{assetCode:code,code:component,name:'仓体'}];
  const map=(a)=>join(code,parts,[],geometry('P01').anchors,[a])[0].status;
  assert.equal(map(alarm),'alarm');
  assert.equal(map({...alarm,status:'已关闭'}),'pending');
  assert.equal(map({...alarm,deviceCode:'OTHER'}),'pending');
  parts.push({...parts[0],code:code+'-SECOND'});
  assert.equal(map(alarm),'pending');
  assert.equal(map({...alarm,component}),'alarm');
});
const now=Date.UTC(2026,11,19,5);
const p={assetCode:code,componentCode:component,enabled:true,qualityStatus:'GOOD',sampleIntervalSeconds:60,
  lastValue:0,sourceTimestamp:new Date(now-1000).toISOString()};
test('map does not turn disabled, stale, delayed, missing or bad readings into healthy status',()=>{
  assert.equal(classify(p,now),'usable');
  assert.equal(classify({...p,lastValue:null},now),'missing');
  assert.equal(classify({...p,enabled:false},now),'pending');
  assert.equal(classify({...p,qualityStatus:'DELAYED'},now),'attention');
  assert.equal(classify({...p,qualityStatus:'OUT_OF_RANGE'},now),'range');
  assert.equal(classify(p,now+300000),'missing');
  assert.equal(partState([p,{...p,enabled:false}],now),'partial');
  assert.equal(partState([p,{...p,qualityStatus:'OUT_OF_RANGE'}],now),'range');
});
test('map joins points by asset AND component; never guesses coordinates for future parts',()=>{
  const parts=[{assetCode:code,code:component},{assetCode:code,code:code+'-EXTRA'}];
  const actual=join(code,parts,[p,{...p,assetCode:'OTHER'},{...p,componentCode:'UNKNOWN'}],geometry('P01').anchors);
  assert.deepEqual(actual[0].readings,[p]);
  assert.deepEqual(actual[0].xy,geometry('P01').anchors.SILO);
  assert.equal(actual[1].xy,null);
  assert.equal(actual[1].readings.length,0);
});
