import { appBaseUrl } from '../runtime/appBasePath';
import { createTask, tasks, templates, withWarehouse, type Intake } from './routes';
import { readEntries, type Entry } from './workflow';

type Snapshot = {
  standalone?: boolean;
  ehms?: boolean;
  scs?: boolean;
  wms?: import('./warehouse').WarehouseOptions;
  selected?: string;
  error?: string;
  reused?: boolean;
  revision: number;
  sources: Intake[];
  entries: Entry[];
};
let snapshot: Snapshot = { revision: -1, sources: [], entries: [] };
export const getJournal = () => snapshot;
export const legacyMode = new URLSearchParams(window.location.search).get('archive') === '1';
export function subscribe(listener: () => void) {
  window.addEventListener('process-recorded', listener);
  return () => window.removeEventListener('process-recorded', listener);
}
export async function syncJournal(
  change?:
    | { entry: import('./engine').Request }
    | { source: Intake }
    | { safety: import('./scs').SafetyCommand }
    | {
        ehms: {
          task: string;
          action: 'availability' | 'performance' | 'recheck';
          device?: string;
          eventId?: string;
        };
      }
    | { exchange: import('./exchange').RequestEx },
) {
  let result: Snapshot;
  let status = 200;
  if (legacyMode) {
    if (change) throw Error('历史记录仅供查阅');
    const entries = readEntries();
    result = { revision: entries.length, entries, sources: [] };
  } else {
    const response = await fetch(
      appBaseUrl + 'process-data',
      change
        ? {
            method: 'POST',
            headers: { 'content-type': 'application/json' },
            body: JSON.stringify({ ...change, revision: snapshot.revision }),
          }
        : { cache: 'no-store' },
    );
    status = response.status;
    result = await response.json();
  }
  if (result.revision > snapshot.revision) {
    tasks.splice(
      0,
      tasks.length,
      ...withWarehouse([...result.sources.map(createTask).reverse(), ...templates], result.wms),
    );
    snapshot = result;
    window.dispatchEvent(new Event('process-recorded'));
  }
  if (status === 409) throw Error('其他窗口已更新工单，已刷新，请核对后重试');
  if (status !== 200) throw Error(result.error || '提交失败，请核对工序状态');
  return result;
}
