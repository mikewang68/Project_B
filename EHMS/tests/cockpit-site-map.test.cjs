const assert = require("node:assert/strict");
const test = require("node:test");
const map = require("../web/cockpit-site-map.js");
const example = require("../deploy/bpoc-cloud/cockpit-site-plan.example.json");

test("separates scope identity, placement, and stale health", () => {
  const now = Date.parse("2030-01-01T00:00:00Z");
  const record = {regionId:"SHEN_TIE", code:"EXAMPLE-ASSET", band:"GOOD",
    validUntil:"2030-01-01T00:10:00Z", position:{sceneId:example.id,cadX:60,cadY:78}};
  assert.notEqual(map.key(record),map.key({...record,regionId:"WUHAN_TIE"}));
  assert.equal(map.status(record,now,false),"GOOD");
  assert.equal(map.status(record,now+1_000_000,false),"UNKNOWN");
  assert.equal(map.status({...record,severeAlarms:1},now,false),"RISK");
  assert.deepEqual(map.scenePosition(example,record),record.position);
  assert.equal(map.scenePosition(example,{...record,position:{...record.position,sceneId:"unrelated"}}),null);
});

test("rejects duplicate asset identities in a paginated feed", async () => {
  const readAt="2030-01-01T00:00:00Z";
  const row={regionId:"SHEN_TIE",code:"EXAMPLE-ASSET"};
  await assert.rejects(map.loadFeed(async path => ({
    readAt, placementStatus:"UNCONFIGURED",
    devices:{page:path.includes("page=0")?0:1,totalElements:2,totalPages:2,content:[row]}
  })), /重复标识/);
});
