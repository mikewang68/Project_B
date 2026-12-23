import { warehouseWait } from './warehouse';
import { progress, type Entry, type Task } from './workflow';
import { oldLine, operations } from './actions';
import { modules } from './catalog';
export function workSummary(task: Task, entries: Entry[]) {
  const state = progress(task, entries);
  const { index, history, current, amount, remaining, finished, closed, alarm, expiry, pendingChange } = state;
  const step = task.steps[index];
  const prior = !state.accepted ? oldLine(task, entries) : undefined;
  const op = operations(task, entries, state).find(
    (o) => !['追加更正', '迟到事件', '巡检登记', '暂停核查', '故障通知'].includes(o.action),
  );
  function action() {
    if (closed) return [closed, '已保留原版本和答复', '查阅记录'];
    if (pendingChange) return ['待核对', '原单有待核对的变更 ' + pendingChange, '核对变更'];
    if (!state.accepted)
      return [
        prior ? '待核对' : '待受理',
        prior ? history[0]?.note : '核对来源、版本、时间窗与计划明细',
        prior ? '核对变更' : '受理任务',
      ];
    if (state.held)
      return [
        state.cleared ? '待恢复' : '异常挂起',
        alarm?.fault || expiry || '待现场核查',
        state.cleared ? '复核恢复' : '处理异常',
      ];
    if (finished)
      return ['已归档', state.historic ? '旧版归档，按原回执查阅' : '实绩及交接凭据已关联原单', '查阅记录'];
    const wait = warehouseWait(state);
    if (wait) return ['等待仓储', wait, '查看仓储进度'];
    return [
      modules.find((m) => m[0] === op?.page)?.[1] || '办理中',
      (op?.system || '') + ' · ' + (op?.label || ''),
      op?.label || '查看进度',
    ];
  }
  const [status, reason, button] = action();
  const rank = closed || finished ? 5 : state.held ? 0 : prior ? 1 : state.accepted ? 2 : 3;
  return {
    task,
    state,
    step,
    history,
    finished: !!closed || finished,
    amount,
    remaining,
    status,
    reason,
    button,
    rank,
    current,
  };
}
