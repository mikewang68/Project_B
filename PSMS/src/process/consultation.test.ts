import { expect, it } from 'vitest';
import { processConsultation } from './consultation';
import { templates } from './routes';
import type { Entry } from './workflow';

const task = templates[1];
const accepted: Entry = {
  task: task.id,
  action: '受理任务',
  index: 0,
  time: '2026-12-17T08:00:00Z',
  note: '受理',
};

it('工艺助手使用当前工单的实际派发内容，模型摘要中不包含现场自由文本', () => {
  const before = processConsultation(task, [accepted]);
  expect(before.assignmentLabel).toBe('建议派发给');
  expect(before.instruction).toContain('工序组织');
  const assigned = processConsultation(task, [
    accepted,
    {
      ...accepted,
      action: '派发子任务',
      assignment: {
        stage: 0,
        node: 0,
        system: '公路发运侧',
        staff: '现场核验岗',
        duty: '核对车辆',
        method: '内部交接说明',
      },
    },
  ]);
  expect(assigned.assignmentLabel).toBe('已派发给');
  expect(assigned.help.advice).toContain('内部交接说明');
  expect(assigned.help.context).not.toContain('内部交接说明');
  expect(assigned.instruction).toContain('登记受理');
});

it('挂起时按原单查询，处置后提示授权复核', () => {
  const held = [accepted, { ...accepted, action: '暂停核查', fault: '设备回执超时' }];
  const paused = processConsultation(task, held);
  expect(paused.order.snapshot.status).toBe('PAUSED');
  expect(paused.help.blockers).toContain('设备回执超时');
  expect(paused.instruction).toContain('按原指令或单号查询');
  const resolved = processConsultation(task, [
    ...held,
    { ...accepted, action: '查询原单' },
    { ...accepted, action: '处置确认' },
  ]);
  expect(resolved.instruction).toContain('任务恢复');
});

it('历史归档不推算新版节点或提示继续派发', () => {
  const archived = processConsultation(task, [
    accepted,
    { ...accepted, action: '结果签收' },
    { ...accepted, action: '结果签收' },
  ]);
  expect(archived.instruction).toContain('原始回执');
  expect(archived.order.snapshot.stagesCompleted).toBeUndefined();
  expect(archived.assignment).toBeUndefined();
});
