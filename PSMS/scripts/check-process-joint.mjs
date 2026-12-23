// Read-only probe of the local demo. No credentials or mutations.
const get = async (port, path) => {
  const response = await fetch('http://127.0.0.1:' + port + path, {
    signal: AbortSignal.timeout(8000),
    redirect: 'error',
  });
  if (!response.ok) throw Error(port + path + ' HTTP ' + response.status);
  return response;
};
const state = await (await get(5182, '/process-data')).json();
if (state.wms?.ui !== 'http://127.0.0.1:18086') throw Error('当前工艺入口未启用本机仓储联调');
await get(18086, '/');
const jobs = await (await get(5193, '/api/v1/process/executions')).json();
const plans = await (await get(5193, '/api/v1/process/plans')).json();
if (!Array.isArray(jobs.data) || !Array.isArray(plans.data)) throw Error('孪生数据格式异常');
const callback = await fetch('http://127.0.0.1:20910/api/integrations/wms/inbound-events', {
  signal: AbortSignal.timeout(4000),
});
if (callback.status !== 404) throw Error('回调端口未按预期拒绝 GET');
console.log('仓储页面和回调端口可达，工艺版本 %d，孪生执行版本 %d，孪生计划版本 %d', state.revision, jobs.revision, plans.revision);
for (const row of jobs.data) {
  console.log(row.taskId, row.status, row.node, row.receivedQty ?? '-', row.unit, row.exceptionId || '');
}
