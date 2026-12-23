import { progress, type Entry, type Task } from '../src/process/workflow';
import { workSummary } from '../src/process/planning';
import { flows } from '../src/process/catalog';
import { latestSafety, handover } from '../src/process/scs';
import { dtsException } from '../src/process/dts';

// 表单的 datetime-local 按项目北京时间解释，保留已带时区的上游时间。
function iso(value?: string) {
  if (!value) return null;
  const date = /(?:Z|[+-]\d\d:\d\d)$/i.test(value) ? value : value + '+08:00';
  return Number.isFinite(Date.parse(date)) ? new Date(date).toISOString() : null;
}

export function processRead(kind: string, tasks: Task[], entries: Entry[], taskId?: string) {
  const rows = tasks.filter((t) => !taskId || t.id === taskId);
  if (kind === 'plans')
    return rows.map((t) => ({
      taskId: t.id,
      planId: t.info.原单号,
      version: t.info.版本,
      lineId: t.info.明细号,
      route: t.route,
      cargo: t.info.料种 || t.info.钢种,
      spec: t.info.规格 || null,
      plannedQty: t.quantity,
      unit: t.unit,
      area: progress(t, entries).facts.作业区域 || null,
      startAt: iso(t.info.开始时间),
      endAt: iso(t.info.结束时间),
    }));
  if (kind === 'timeline')
    return rows.flatMap((t) =>
      entries
        .filter((e) => e.task === t.id)
        .map((e, i) => ({
          taskId: t.id,
          version: i + 1,
          stage: t.steps[e.index]?.title,
          action: e.action,
          node: e.code,
          commandId: e.data?.指令号 || e.data?.原指令 || null,
          occurredAt: iso(e.data?.发生时间),
          receivedAt: iso(e.time),
          location: e.data?.实际位置 || null,
          exceptionId: e.incident || null,
        })),
    );
  return rows.flatMap((t) => {
    const job = workSummary(t, entries),
      s = job.state;
    const dts = kind === 'executions';
    const scs = latestSafety(s);
    if (dts ? !s.accepted && !s.closed : !s.accepted || s.closed || s.finished) return [];
    const status = !s.closed ? job.status : ['已撤销', '确认撤销'].includes(s.closed) ? '已取消' : '已关闭';
    const stages = flows[t.template],
      last = s.history.at(-1);
    const done = stages.slice(0, s.index).flat().length + s.received;
    const pct = s.finished ? 100 : Math.min(99, Math.floor((100 * done) / (stages.flat().length + 1)));
    return [
      {
        taskId: t.id,
        version: s.history.length,
        route: t.route,
        stage: job.step?.title || job.status,
        step: Math.min(s.index + 1, stages.length),
        node: s.current?.title || job.status,
        status,
        ...(s.closed ? { closeReason: s.closed } : {}),
        progress: pct,
        completedQty: s.amount,
        unit: t.unit,
        cargo: t.info.料种 || t.info.钢种,
        spec: t.info.规格 || null,
        workPosition: (!dts && scs?.binding?.workPosition) || s.facts.目标工位 || null,
        device: s.facts.设备编号 || null,
        location: s.facts.实际位置 || null,
        track: s.facts.股道 || null,
        storage: s.resource || null,
        waitReason: job.finished ? null : job.reason,
        blocked:
          s.held ||
          !!s.pendingChange ||
          !!(
            scs?.error ||
            scs?.pending ||
            scs?.revokedAt ||
            scs?.status === 'REJECTED' ||
            (scs &&
              handover(s) &&
              (!scs.indoor ||
                !scs.enabled ||
                scs.status !== 'VALID' ||
                !scs.permit ||
                Date.parse(scs.permit.validUntil) <= Date.now()))
          ),
        ...(dts
          ? dtsException(s)
          : { exceptionId: s.alarm?.incident, exception: s.alarm?.fault || s.expiry || null }),
        receivedQty: s.wms?.received ?? null,
        updatedAt: iso(last?.time),
      },
    ];
  });
}
