import type { Entry, State } from './workflow';

// 事件号、盘点号与工艺侧本地挂起编号都不能代替仓储异常单号。
export function warehouseIncident(entry: Entry) {
  return entry.wms?.status === 'EXCEPTION' || !!entry.exchange;
}

export function dtsException(s: State) {
  const alarm = s.alarm;
  if (alarm && warehouseIncident(alarm)) {
    const common = { owner: 'WMS', message: alarm.fault || '仓储异常', exceptionId: null };
    const issues = alarm.exchange?.issues?.filter(
      (i) => i.frozenQty > 0 || i.countState === 'PENDING' || (!!i.differenceQty && i.countState !== 'POSTED'),
    );
    return {
      exceptionOwner: 'WMS',
      exceptionId: null,
      exception: issues?.length
        ? issues.map((i) => ({ ...common, locationCode: i.locationCode, countId: i.countId ?? null }))
        : { ...common, eventId: alarm.wms?.event ?? null },
    };
  }
  const message = alarm?.fault || s.expiry || null;
  return {
    exceptionOwner: message ? 'PSMS' : null,
    exceptionId: alarm?.incident || null,
    exception: message,
  };
}

export function dtsTarget(view: string, params: URLSearchParams, entries: Entry[]) {
  if (['taskId', 'exceptionId', 'from', 'task'].some((k) => params.getAll(k).length > 1)) return;
  const incident = params.get('exceptionId');
  let id = params.get('taskId');
  if (view === 'exceptions' && incident && !params.has('taskId')) {
    const roots = entries.filter((e) => e.incident === incident && !!e.fault);
    if (roots.length !== 1 || warehouseIncident(roots[0])) return;
    id = roots[0].task;
  } else if (view !== 'records' || params.has('exceptionId')) return;
  if (!id || (params.has('task') && params.get('task') !== id)) return;
  return { id, incident };
}
