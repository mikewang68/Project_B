import { checks } from './catalog';
import type { Entry, Task } from './workflow';

export type Assignment = {
  stage: number;
  node: number;
  system: string;
  duty: string;
  method: string;
  staff: string;
};
const guides: Record<string, [string, string]> = {
  装卸区仓储系统: ['仓储核对员', '按来源单逐项核对仓位、批次与数量，将确认位置和仓储凭据回填本单。'],
  铁路到发系统: ['铁路货运交接员', '按车次、车厢与原作业单核对现场记录，关联铁路凭据并回报结果。'],
  公路发运侧: ['场站发运交接员', '按车号核对车辆和工位，记录现场确认结果并反馈对应发运凭据。'],
  地磅计量侧: ['地磅计量员', '按车号和原单核对本次称重记录，回传原始磅单编号。'],
  设备健康管理系统: ['设备状态核验员', '按设备编号核对在线、故障、占用及检修状态，反馈带时间的状态记录。'],
  安全联锁监控系统: ['区域安全确认员', '核对本工单区域和许可范围，反馈清场、围栏或巡检记录及有效凭据。'],
  散料控制系统: ['散料中控值班员', '对照本工序与控制侧记录，核对指定设备、物料路径和完成反馈，关联原回执。'],
  起重设备控制侧: ['起重作业交接员', '按工位、货物及设备编号核对本次起吊交接记录，回传实际落位与交接凭据。'],
};
export function dispatchTemplate(task: Task, stage: number, node: number): Assignment {
  const [system, result] = checks[task.template][stage][node];
  const [staff, method] = guides[system] ?? [task.steps[stage].role, task.steps[stage].action];
  const duty = result.replace(/已/g, '').replace(/完成$/, '');
  return { stage, node, system, staff, method, duty: '办理并反馈：' + duty };
}
export function assignmentFor(entries: Entry[], id: string, stage: number, node: number) {
  return entries
    .filter(
      (e) =>
        e.task === id && e.action === '派发子任务' && e.assignment?.stage === stage && e.assignment.node === node,
    )
    .at(-1)?.assignment;
}
export function wasTaken(entries: Entry[], id: string, stage: number, node: number) {
  return entries.some((e) => e.task === id && e.action === '子系统接单' && e.index === stage && e.node === node);
}
export function ticketId(id: string, stage: number, node: number) {
  return id + '-' + (stage + 1) + '-' + (node + 1);
}
