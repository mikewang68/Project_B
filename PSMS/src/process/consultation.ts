import { warehouseWait } from './warehouse';
import type { ConsultationOrder } from '../features/ai-assistant/workOrderSnapshot';
import { modules, flows } from './catalog';
import { operations } from './actions';
import { dispatchTemplate } from './dispatch';
import { workSummary } from './planning';
import { nextPage, type Entry, type Task } from './workflow';

export function processConsultation(task: Task, entries: Entry[]) {
  const { state: s, status, reason, step, finished, current } = workSummary(task, entries);
  const page = nextPage(task, entries);
  const module = modules.find(([key]) => key === page)![1];
  const available = operations(task, entries, s).filter(
    (op) => op.page === page && !['追加更正', '迟到事件', '巡检登记', '故障通知', '暂停核查'].includes(op.action),
  );
  const action = available[0];
  const assignment =
    finished || s.pendingChange
      ? undefined
      : (s.sent?.assignment ??
        (action?.action === '派发子任务' ? dispatchTemplate(task, s.index, s.received) : undefined));
  const where =
    s.closed ||
    (s.finished
      ? '已归档'
      : !s.accepted || s.pendingChange
        ? '来源单核对'
        : s.rematch
          ? '重新匹配仓位'
          : s.bindPlate
            ? '绑定车牌'
            : [step?.title, current?.title].filter(Boolean).join(' · ') || '结果反馈');
  const instruction =
    (!s.held && s.active && warehouseWait(s)) ||
    (finished
      ? s.historic
        ? '旧版工单已归档，可在「执行跟踪」查阅原始回执。'
        : reason + '，可在「执行跟踪」查阅。'
      : s.pendingChange
        ? reason + '，请在「任务接收」核对变更。'
        : !s.accepted
          ? '请在「任务接收」核对来源、版本、计划明细和时间窗，按核对结果答复上游。'
          : (s.held ? reason + '。' : '') + '请在「' + module + '」办理“' + (action?.label ?? status) + '”。');
  const assignmentLabel = s.sent ? '已派发给' : '建议派发给';
  const advice = [
    instruction,
    assignment && assignmentLabel + assignment.system + ' · ' + assignment.staff,
    assignment?.duty,
    assignment?.method,
  ]
    .filter(Boolean)
    .join('\n');
  const progress =
    (where === status ? status : status + ' · ' + where) +
    '。已完成 ' +
    s.amount +
    ' / ' +
    task.quantity +
    ' ' +
    task.unit +
    '。';
  const blockers = s.held || s.pendingChange ? advice : finished ? reason : '当前没有登记挂起原因。' + instruction;
  const stages = flows[task.template];
  const last = s.history.filter((e) => e.advance && e.code).at(-1)?.code;
  const order: ConsultationOrder = {
    id: task.id,
    label: task.route,
    snapshot: {
      kind: 'WORK_ORDER',
      source: 'SIMULATION',
      workArea: 'AREA-A',
      orderType: task.template.startsWith('TL') ? 'UNLOADING' : 'LOADING',
      status: s.closed
        ? 'CANCELLED'
        : s.finished
          ? 'COMPLETED'
          : s.held || s.pendingChange
            ? 'PAUSED'
            : !s.accepted
              ? 'DRAFT'
              : s.index || s.received || s.sent
                ? 'RUNNING'
                : 'ACCEPTED',
      tasksTotal: task.steps.length,
      tasksCompleted: s.index,
      tasksBlocked: s.held || s.pendingChange ? 1 : 0,
      ...(!s.historic && {
        stagesTotal: stages.flat().length,
        stagesCompleted: stages.slice(0, s.index).flat().length + s.received,
        lastStage: last && /^[\u4e00-\u9fff]{1,20}$/.test(last) ? last : undefined,
      }),
    },
  };
  // 只将预设路线和流程名称附给模型。人员、车辆、凭据和自由填写的现场记录留在本地。
  const context = [task.route, status, where, !finished && action?.label].filter(Boolean).join('，');
  return { order, where, instruction, assignment, assignmentLabel, help: { advice, progress, blockers, context } };
}
