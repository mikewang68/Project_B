import { expect, it } from 'vitest';
import { operations, samples } from './actions';
import { decide, receive, type Request } from './engine';
import { createTask, prepareIntake, tasks, templates, type Data, type Task } from './routes';
import { progress, type Entry } from './workflow';

function run(t: Task) {
  const entries: Entry[] = [];
  function prepare(name = '', patch: Data = {}): Request {
    const s = progress(t, entries);
    const op = operations(t, entries, s).find((o) =>
      name ? o.action === name : !['追加更正', '迟到事件', '巡检登记', '暂停核查', '故障通知'].includes(o.action),
    );
    if (!op) throw Error('无可办理工序 ' + name + ' ' + s.current?.title + ' ' + s.alarm?.fault);
    return {
      task: t.id,
      index: s.index,
      node: s.received,
      action: op.action,
      system: op.system,
      data: { ...samples(t, s, op, entries), ...patch },
    };
  }
  function send(name = '', patch: Data = {}) {
    const req = prepare(name, patch);
    const rows = decide(t, entries, req);
    entries.push(...rows);
    return req;
  }
  function until(title = '') {
    for (let i = 0; i < 90; i++) {
      const s = progress(t, entries);
      if (s.held) throw Error(s.alarm?.note || s.expiry);
      if (title ? s.current?.title === title && s.accepted : s.finished) return;
      send();
    }
    throw Error('未结束 ' + title);
  }
  return { send, until, prepare, entries, state: () => progress(t, entries) };
}
for (const task of templates)
  it('完整交接与归档 ' + task.route, () => {
    const r = run(task);
    r.until();
    expect(r.state().amount).toBe(task.quantity);
    expect(r.state().history.some((e) => e.code === '计量确认')).toBe(task.template === 'FY-1202');
    expect(r.state().history.some((e) => e.code === '接收空车调车任务')).toBe(task.id.startsWith('TL'));
  });
it('门机与桥机可引用同一凭据，按来源事件去重，冲突保留凭据并挂起', () => {
  const task = templates[2],
    r = run(task);
  r.until('库外门机交出');
  r.send();
  r.send();
  r.send();
  r.send('', { 原始凭据: '1' });
  r.until('库内桥机接手');
  const req = r.send('', { 原始凭据: '1' });
  expect(decide(task, r.entries, req)).toEqual([]);
  expect(r.state().held).toBe(false);
  req.data.原始凭据 = '冲突';
  r.entries.push(...decide(task, r.entries, req));
  expect(r.state().held).toBe(true);
  expect(r.state().alarm?.data?.原凭据).toBe('1');
});
it('钢材分两货位取货、记账，逐行确认', () => {
  const r = run(templates[3]);
  r.until('确认取货明细');
  r.send('', { 分配量: '3' });
  r.send();
  r.until();
  expect(r.state().books.map((e) => e.data?.数量)).toEqual(['3', '5']);
});
it('错位挂起且不得跳过核查', () => {
  const r = run(templates[2]);
  r.until('库外门机交出');
  r.send();
  r.send();
  r.send();
  r.send('', { 实际位置: '错误' });
  expect(r.state().held).toBe(true);
  expect(() => r.prepare('派发子任务')).toThrow();
  r.send('处置确认');
  expect(() => r.send('复核恢复', { 授权量: '88' })).toThrow();
  r.send('复核恢复', { 恢复方式: '补记原结果', 原指令状态: '已完成' });
  r.send('补记原结果');
  r.until();
});
it('罐车允许接单后补绑车牌，未绑定时不接收磅单', () => {
  const r = run({ ...templates[1], info: { ...templates[1].info, 车牌: '' } });
  r.until('进场识别');
  expect(r.state().bindPlate).toBe(true);
  r.send('绑定车牌', { 车牌: '冀A10001' });
  r.until();
  expect(r.state().facts.车牌).toBe('冀A10001');
});
it('超时先查原单，保留旧指令，仅重新派发剩余量', () => {
  const r = run(templates[1]);
  r.until('库底定量装车');
  r.send('', { 授权量: '10' });
  r.send();
  r.send();
  r.send();
  expect(r.state().remaining).toBe(18);
  const original = r.send();
  r.send('暂停核查', { 异常类型: '回执超时' });
  expect(() => r.prepare('处置确认')).toThrow();
  r.send('查询原单');
  r.send('处置确认');
  r.send('复核恢复', { 恢复方式: '重派剩余量' });
  r.send();
  expect(r.state().sent?.origin).toBe(original.data.指令号);
  r.until();
});
it('过期预留挂起，核对已装量后换仓，旧量不会重复计入', () => {
  const r = run(templates[1]);
  r.until('库底定量装车');
  r.send('', { 授权量: '10' });
  r.send();
  r.send();
  r.send();
  r.state().matched[0].data!.预留到期 = '2000-01-01T00:00:00';
  expect(r.state().expiry).toBe('预留过期');
  expect(() => r.prepare('派发子任务')).toThrow();
  r.send('重新匹配');
  r.send('仓储确认', { 筒仓: 'A02' });
  expect(r.state().held).toBe(true);
  expect(r.state().allocation).toBe(18);
  r.send('处置确认');
  r.send('复核恢复');
  r.until();
  expect(r.state().amount).toBe(28);
});
it('许可过期不得启动后续动作，撤销后必须换新许可', () => {
  const r = run(templates[2]);
  r.until('库外门机交出');
  r.entries.at(-1)!.data!.许可到期 = '2000-01-01T00:00:00';
  expect(r.state().held).toBe(true);
  r.send('查询原单');
  r.send('处置确认');
  expect(() => r.send('复核恢复', { 许可号: r.state().facts.许可号 })).toThrow();
  r.send('复核恢复');
  r.until();
});
it('粉煤灰两张磅单差异先复核，不替钢材计算净重', () => {
  const r = run(templates[1]);
  r.until('满车复磅');
  r.send('', { 重量: '39' });
  r.send();
  expect(r.state().alarm?.fault).toBe('计量差异待复核');
  r.send('处置确认');
  r.send('复核恢复');
  r.send('', { 差异结论: '已复核确认' });
  r.until();
});
it('铁路车厢必须先验收，正式调车单必须匹配原卸车单', () => {
  const r = run(templates[0]);
  r.until('接收空车调车任务');
  expect(r.state().facts.验收结果).toBe('通过');
  r.send('', { 原卸车单: '其他' });
  expect(r.state().alarm?.fault).toBe('原卸车单不符');
});
it('仓储记账凭据按单行复用，事件号变化不重复扣账', () => {
  const r = run(templates[3]);
  r.until('仓储实发');
  const req = r.send();
  req.data.来源事件号 = '同一行重传';
  expect(decide(templates[3], r.entries, req)).toEqual([]);
});
it('实装不足保留原始差异，补记后只对剩余量派工', () => {
  const r = run(templates[1]);
  r.until('库底定量装车');
  r.send();
  r.send();
  r.send();
  r.send('', { 实装量: '8' });
  expect(r.state().held).toBe(true);
  r.send('处置确认');
  r.send('复核恢复', { 恢复方式: '补记原结果', 原指令状态: '已完成' });
  r.send('补记原结果', { 实装量: '8' });
  expect(r.state().remaining).toBe(20);
  expect(() => r.send('派发子任务', { 授权量: '28' })).toThrow();
  r.until();
});
it('接收巡检风险后挂起，原始时间与更正记录分开保存', () => {
  const r = run(templates[1]);
  r.send();
  const event = r.send('迟到事件', { 发生时间: '2026-01-01T12:00:00' });
  r.send('追加更正', { 原事件号: event.data.来源事件号 });
  expect(r.entries[1].data?.发生时间).toBe('2026-01-01T12:00:00');
  r.send('巡检登记', { 巡检结论: '需整改', 影响库位: 'A01' });
  expect(r.state().held).toBe(true);
});
it('同版同内容复用原单，同版冲突挂起原单，拒绝后保留原版本', () => {
  const t = templates[1],
    r = run(t);
  r.send();
  const input = {
    id: t.id,
    template: t.template,
    detail: t.detail,
    quantity: t.quantity,
    info: { ...t.info, 计划量: String(t.quantity), 单位: t.unit },
  };
  expect(prepareIntake(input, 1).duplicate?.id).toBe(t.id);
  input.info.计划量 = '29';
  const incoming = createTask(prepareIntake(input, 2).source!);
  const change = receive(incoming, r.entries);
  tasks.push(incoming);
  try {
    r.entries.push(...change);
    expect(r.state().pendingChange).toBe(incoming.id);
    expect(operations(incoming, r.entries).map((o) => o.action)).toEqual(['拒绝任务']);
    const refusal = decide(incoming, r.entries, {
      task: incoming.id,
      action: '拒绝任务',
      system: '工艺管理系统',
      index: 0,
      node: 0,
      data: { 已完成量: '0', 现场范围: '未作业', 核实人: '工艺岗', 答复原因: '同版本计划量冲突' },
    });
    r.entries.push(...refusal);
    expect(r.state().pendingChange).toBe('');
    expect(progress(incoming, r.entries).closed).toBe('拒绝任务');
  } finally {
    tasks.pop();
  }
});
it('禁止跳过许可、超范围库位和设备健康侧派单', () => {
  const t = templates[2],
    r = run(t);
  r.send();
  expect(() => r.send('仓储确认', { 库位: '14' })).toThrow();
  r.send();
  expect(r.state().current?.system).toBe('设备健康管理系统');
  expect(() => r.prepare('派发子任务')).toThrow();
  r.send('', { 检修限制: '检修中' });
  expect(r.state().held).toBe(true);
});
it('同一隐患按实际库位关联在途明细，各工单分别核实恢复', () => {
  const a = run(templates[0]),
    b = run(templates[1]);
  a.until('设备可用状态');
  b.until('进场识别');
  a.entries.push(...b.entries);
  a.send('巡检登记', { 巡检结论: '需整改', 影响库位: 'A01' });
  expect(progress(templates[1], a.entries).held).toBe(true);
  expect(progress(templates[2], a.entries).held).toBe(false);
});
