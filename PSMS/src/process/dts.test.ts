import { describe, expect, it } from 'vitest';
import { processRead } from '../../scripts/process-reads';
import { dtsTarget } from './dts';
import { templates } from './routes';
import type { Entry } from './workflow';

const t = { ...templates[2], id: 'TL-GY000123' };
const entry = (action: string): Entry => ({
  task: t.id,
  index: 0,
  time: '2026-12-22T01:00:00Z',
  action,
  note: '',
});
const accepted = entry('受理任务');
const incident = { ...entry('暂停核查'), fault: '错规', incident: 'YC-A+B/乙' };
const read = (entries: Entry[]) => processRead('executions', [t], entries);

describe('DTS 工艺只读数据', () => {
  it('北京时间不依赖服务主机时区，设备未回传时不能用目标工位代替现场位置', () => {
    expect(processRead('plans', [t], [])).toMatchObject([{ startAt: '2026-12-17T00:00:00.000Z', version: '1' }]);
    expect(read([])).toEqual([]);
    expect(read([accepted])).toMatchObject([
      { version: 1, receivedQty: null, location: null, device: null, exceptionOwner: null },
    ]);
    expect(processRead('plans', [t], [], 'UNKNOWN')).toEqual([]);
  });
  it.each([
    ['已撤销', '已取消'],
    ['确认撤销', '已取消'],
    ['已被替代', '已关闭'],
    ['拒绝任务', '已关闭'],
  ])('保留终止原因 %s 并进入归档分栏', (action, status) => {
    const history = [entry(action)];
    expect(read(history)).toMatchObject([{ status, closeReason: action, progress: 0 }]);
    expect(processRead('active-orders', [t], history)).toEqual([]);
  });
  it('精确定位已恢复的原始异常，拒绝有歧义或归属错误的链接', () => {
    const history = [accepted, incident, { ...entry('复核恢复'), incident: incident.incident }];
    const p = new URLSearchParams({ exceptionId: incident.incident, from: 'dts' });
    expect(dtsTarget('exceptions', new URLSearchParams(p.toString()), history)).toEqual({
      id: t.id,
      incident: incident.incident,
    });
    expect(dtsTarget('records', p, history)).toBeUndefined();
    expect(dtsTarget('exceptions', p, [...history, { ...incident, task: 'another' }])).toBeUndefined();
    expect(dtsTarget('exceptions', p, [{ ...incident, exchange: { warehouse: 'LAB-01' } }])).toBeUndefined();
    p.append('exceptionId', 'x');
    expect(dtsTarget('exceptions', p, history)).toBeUndefined();
  });
  it('仓储事件号只作展示，零收货与尚未接入仓储分开表达', () => {
    const alarm: Entry = {
      ...incident, fault: '仓储异常',
      wms: { id: 'W1', status: 'EXCEPTION', sequence: 1, good: 'R16', line: '01', received: 0, event: 'EVENT-01' },
    };
    const records = [accepted, alarm];
    expect(read([accepted])).toMatchObject([{ completedQty: 0, receivedQty: null, progress: 0 }]);
    expect(read(records)).toMatchObject([{
      exceptionOwner: 'WMS', exceptionId: null, completedQty: 0, receivedQty: 0,
      exception: { owner: 'WMS', exceptionId: null, eventId: 'EVENT-01' },
    }]);
    for (const exceptionId of [incident.incident, 'EVENT-01'])
      expect(dtsTarget('exceptions', new URLSearchParams({ from: 'dts', exceptionId }), records)).toBeUndefined();
  });
  it('北京时间、带时区时间统一为 UTC，执行项保留路线和物料', () => {
    const job = { ...t, info: { ...t.info, 开始时间: '2026-12-22T11:01:42.456', 结束时间: '2026-12-22T12:01:42.456+08:00' } };
    const plan = processRead('plans', [job], [])[0];
    expect(plan).toMatchObject({ startAt: '2026-12-22T03:01:42.456Z', endAt: '2026-12-22T04:01:42.456Z' });
    expect(read([{ ...accepted, time: '2026-12-22T03:01:42.456Z' }])).toMatchObject([{
      route: t.route, cargo: t.info.钢种, spec: t.info.规格, updatedAt: '2026-12-22T03:01:42.456Z',
    }]);
  });
  it('仓储多条冻结、差异按货位返回，不把本地挂起号或盘点号当仓储异常号', () => {
    const issue = { workOrderId: t.id, planId: 'p', lineId: 'l', frozenQty: 0, locationCode: '01-03' };
    expect(
      read([
        accepted,
        {
          ...incident,
          exchange: {
            warehouse: 'LAB-01',
            issues: [
              { ...issue, frozenQty: 2 },
              { ...issue, countState: 'PENDING', countId: 42, locationCode: '01-05' },
              issue,
            ],
          },
        },
      ]),
    ).toMatchObject([
      {
        exceptionId: null,
        exceptionOwner: 'WMS',
        exception: [
          { owner: 'WMS', exceptionId: null, locationCode: '01-03' },
          { owner: 'WMS', countId: 42, locationCode: '01-05' },
        ],
      },
    ]);
  });
});
