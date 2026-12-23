import { it, expect, vi, afterEach } from 'vitest';
import f from '../../scripts/fixtures/scs-20261222.json';
import { bindingFor, performSafety, reviewApproved } from '../../scripts/process-scs';
import { progress } from './workflow';
import wms from '../../scripts/fixtures/wms-20261222.json';
import type { Line } from './exchange';
import { templates } from './routes';
import type { Entry } from './workflow';
import type { SafetyState } from './scs';

const t = templates[2];
const binding = {
  template: t.template,
  areaCode: 'A1',
  workPosition: 'P01',
  station: 'P01',
  deviceId: 'CRANE-01',
};
const scope = { projectId: 'PROJECT_B', regionId: 'SHEN_TIE', siteId: 'SITE-ZSB-01' };
const c = {
  ...scope,
  scope,
  bindings: [binding],
  url: 'https://scs.invalid',
  timeoutMs: 1000,
  send: 'unused-send',
  receive: 'unused-receive',
};
const revoked = {
  binding,
  enabled: true,
  revokedId: f.revoked.permitId,
  revokedAt: f.revoked.revocation.occurredAt,
  revokedEvent: f.revoked.revocation.eventId,
};
it('仓储 01 跨钢材样例即使工位同名也不得借用 07 跨安全映射', () => {
  const line = wms.examples[0].response.line as Line;
  const outdoor = { ...binding, station: line.stationCode, deviceId: 'CR-02', workPosition: 'BAY-07' };
  const config = { ...c, bindings: [outdoor] };
  const state = { ...progress(t, []), facts: { 目标工位: line.stationCode, 设备编号: 'CR-02' } };
  expect(bindingFor(config, t, state)).toEqual(outdoor);
  expect(() => bindingFor(config, t, { ...state, exchange: { warehouse: line.warehouseCode, line } })).toThrow(/会签/);
});
function run(x: SafetyState, response: unknown) {
  const row = { task: t.id, index: 0, note: '', time: f.valid.issuedAt };
  const entries: Entry[] = [
    { ...row, action: '受理任务', data: { 目标工位: 'P01', 设备编号: 'CRANE-01' } },
    { ...row, action: '安全联锁请求', scs: x },
  ];
  const store = {
    read: () => ({ entries, revision: entries.length }),
    append: (e: Entry) => entries.push(structuredClone(e)),
  };
  const fetch = vi.fn().mockImplementation(async () => Response.json(response));
  vi.stubGlobal('fetch', fetch);
  return {
    entries,
    fetch,
    send: (action: 'retry' | 'inspection' | 'reviews' = 'retry') =>
      performSafety(c, store, t, { task: t.id, action, params: { sourceEventId: f.inspection.sourceEventId } }),
  };
}
afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});
it.each([f.enabled, f.duplicate, f.disabled])('围栏原始响应 $eventId，重放 $duplicate', async (r) => {
  const enable = r.operation === 'ENABLE';
  const { entries, send } = run(
    { binding, pending: { action: enable ? 'enable' : 'disable', body: enable ? f.enable : f.disable } },
    r,
  );
  await send();
  expect(entries.at(-1)?.scs?.enabled).toBe(enable);
});
it('旧版围栏不能确认停用', async () => {
  const { entries, send } = run(
    { binding, enabled: true, pending: { action: 'disable', body: f.stale } },
    f.stale,
  );
  await expect(send()).rejects.toThrow(/过时/);
  expect(entries.at(-1)?.scs?.enabled).toBe(true);
});
it.each([f.valid, f.revoked, f.reject, f.unknown, f.expired])('许可样例 $permitStatus', async (r) => {
  vi.useFakeTimers();
  vi.setSystemTime(new Date('2026-12-22T08:35:30+08:00'));
  const { entries, send } = run(
    {
      binding,
      enabled: true,
      pending: {
        action: 'request',
        body: {
          taskId: t.id,
          requestId: r.requestId,
          taskVersion: r.taskVersion,
          stage: r.stage,
          action: r.action,
        },
      },
    },
    r,
  );
  await send();
  const x = entries.at(-1)?.scs;
  if (r === f.revoked) expect(x).toMatchObject(revoked);
  else if (r === f.valid) expect(x?.permit?.permitId).toBe(f.valid.permitId);
  else expect(x?.status).toBe('REJECTED');
});
it.each([f.occupied, f.photo, f.closed])('复查数组按原许可和复查请求定位 $reviewStatus', async (r) => {
  vi.useFakeTimers();
  vi.setSystemTime(new Date(f.closed.reviewedAt));
  const { entries, send, fetch } = run({ ...revoked, reviewRequestId: r.reviewRequestId }, [
    f.occupied,
    f.photo,
    f.closed,
  ]);
  await send('reviews');
  expect(entries.at(-1)?.scs).toMatchObject({ reviewId: r.reviewId, reviewed: r === f.closed });
  expect(new URL(fetch.mock.calls[0][0]).searchParams.has('areaCode')).toBe(false);
});
it('过期、错区域、只有照片的复查不得重申', () => {
  const now = Date.parse(f.closed.reviewedAt);
  expect(reviewApproved(f.closed, revoked, Date.parse(f.closed.reviewValidUntil))).toBe(false);
  expect(reviewApproved({ ...f.closed, fieldVerificationEvidenceRefs: [] }, revoked, now)).toBe(false);
  expect(
    reviewApproved(
      { ...f.closed, observedOccupancy: { ...f.closed.observedOccupancy, areaCode: 'A2' } },
      revoked,
      now,
    ),
  ).toBe(false);
});
it('巡检来源归口去重', async () => {
  const { entries, send } = run({ binding }, f.inspection);
  await send('inspection');
  await send('inspection');
  expect(entries.filter((e) => e.action === '巡检来源核对')).toHaveLength(1);
  expect(entries.at(-1)?.fault).toBe('巡检隐患');
});
