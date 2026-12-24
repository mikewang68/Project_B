/**
 * DTS ↔ S1 (PSMS) 前端只读客户端与联查跳转自动化单测（Node v24 原生执行，零外部依赖）。
 *
 * 运行命令（在 dt-system/apps/admin 目录）：
 *   node --test tests/psmsProcessClient.test.mjs
 */
import assert from 'node:assert/strict'
import test from 'node:test'

import {
  EMPTY_DATA_LABEL,
  PsmsProcessPoller,
  buildPsmsExceptionJumpUrl,
  buildPsmsRecordJumpUrl,
  buildWmsExceptionJumpUrl,
  formatEmptyablePercent,
  formatEmptyableQuantity,
  formatEmptyableText,
  formatPsmsTimestamp,
  isArchivedPsmsStatus,
  mergePsmsPlansAndExecutions,
  mergeObservedPsmsExceptions,
} from '../src/services/psmsProcessClient.ts'

test('1. 按 taskId 精确合并（不按 planId / 下标 / version 匹配），分列三项进度并诚实置空', () => {
  const plansRes = {
    revision: 62,
    data: [
      {
        taskId: 'TL-GY000102',
        planId: 'PLN-02',
        version: 'v1.0',
        lineId: 'L-02',
        route: '货1线->SILO-01',
        cargo: '散装水泥',
        spec: 'P·O 42.5',
        plannedQty: 60,
        unit: '吨',
        area: '散料区',
        startAt: '2026-12-22T08:00:00+08:00',
        endAt: '2026-12-22T12:00:00+08:00',
      },
      {
        taskId: 'TL-GY000101',
        planId: 'PLN-01',
        version: 'v2.4',
        lineId: 'L-01',
        route: '货3线->07跨',
        cargo: '螺纹钢',
        spec: 'HRB400E',
        plannedQty: 20,
        unit: '捆',
        area: '钢材区',
        startAt: '2026-12-22T09:00:00+08:00',
        endAt: '2026-12-22T11:30:00+08:00',
      },
    ],
  }
  const execsRes = {
    revision: 62,
    data: [
      {
        taskId: 'TL-GY000101',
        version: 16,
        stage: '结果反馈',
        step: 4,
        node: '仓储实收',
        status: '等待仓储',
        progress: 64,
        completedQty: 12,
        receivedQty: 5,
        unit: '捆',
        device: 'CR-02',
        workPosition: '07跨交接区',
        location: '钢材库07跨',
        track: '货3线',
        storage: 'REBAR-BAY-07',
        waitReason: '等待仓储实收回执，已收 5 捆',
        blocked: false,
        exceptionId: null,
        exception: null,
        updatedAt: '2026-12-22T09:20:00+08:00',
      },
      {
        taskId: 'TL-GY000103',
        version: 9,
        stage: '已归档阶段',
        step: 5,
        node: '归档完成',
        status: '已归档',
        progress: 100,
        completedQty: 10,
        receivedQty: 10,
        unit: '捆',
        updatedAt: '2026-12-22T08:50:00+08:00',
      },
    ],
  }

  const res = mergePsmsPlansAndExecutions(plansRes, execsRes)
  assert.equal(res.matched, true)
  assert.equal(res.revision, 62)

  const byId = new Map(res.items.map((x) => [x.taskId, x]))
  const t1 = byId.get('TL-GY000101')
  assert.equal(t1.planId, 'PLN-01')
  assert.equal(t1.planVersion, 'v2.4')
  assert.equal(t1.executionVersion, 16)
  assert.equal(t1.progress, 64)
  assert.equal(t1.completedQty, 12)
  assert.equal(t1.receivedQty, 5)
  assert.equal(t1.isArchived, false)

  // 仅计划单（未受理）字段诚实置 null，格式化为“暂无数据”
  const t2 = byId.get('TL-GY000102')
  assert.equal(t2.hasPlan, true)
  assert.equal(t2.hasExecution, false)
  assert.equal(t2.device, null)
  assert.equal(t2.progress, null)
  assert.equal(formatEmptyableText(t2.device), EMPTY_DATA_LABEL)
  assert.equal(formatEmptyablePercent(t2.progress), EMPTY_DATA_LABEL)
  assert.equal(formatEmptyableQuantity(t2.completedQty, t2.unit), EMPTY_DATA_LABEL)

  // 已归档工单正确归类
  const t3 = byId.get('TL-GY000103')
  assert.equal(t3.isArchived, true)
  assert.equal(t3.hasPlan, false)
})

test('2. 外层 revision 不一致时拒绝合并', () => {
  const res = mergePsmsPlansAndExecutions(
    { revision: 61, data: [] },
    { revision: 62, data: [] },
  )
  assert.equal(res.matched, false)
  assert.equal(res.reason, 'REVISION_MISMATCH')
})

test('3. 精准跳转链接：任务走 /process/records，工艺异常走 /process/exceptions，仓储异常绝不拼工艺链接，严禁带令牌', () => {
  assert.equal(
    buildPsmsRecordJumpUrl('https://psms.bpoc.internal/', 'TL-GY000101'),
    'https://psms.bpoc.internal/process/records?taskId=TL-GY000101&from=dts',
  )
  // 参数编码
  assert.equal(
    buildPsmsRecordJumpUrl('http://127.0.0.1:5180', 'TL/GY 001'),
    'http://127.0.0.1:5180/process/records?taskId=TL%2FGY+001&from=dts',
  )
  // 空 ID 禁止静默跳转
  assert.equal(buildPsmsRecordJumpUrl('https://psms.bpoc.internal', ''), null)

  // 工艺异常跳转
  assert.equal(
    buildPsmsExceptionJumpUrl('https://psms.bpoc.internal/production-dispatch', 'YC-TEST-01', 'PSMS'),
    'https://psms.bpoc.internal/production-dispatch/process/exceptions?exceptionId=YC-TEST-01&from=dts',
  )
  // 仓储异常绝不拼工艺链接
  assert.equal(buildPsmsExceptionJumpUrl('https://psms.bpoc.internal', 'WMS-EX-09', 'WMS'), null)
  assert.equal(
    buildWmsExceptionJumpUrl('https://wms.bpoc.internal/', { exceptionId: 'WMS-EX-09', storage: 'REBAR-BAY-07', taskId: 'TL-GY000101' }),
    'https://wms.bpoc.internal/sso/start?page=WMS%3Ainventory&next=' + encodeURIComponent('/inventory?exceptionId=WMS-EX-09&locationCode=REBAR-BAY-07&taskId=TL-GY000101&from=dts'),
  )
  // 剔除误传入的凭据参数
  const cleaned = buildPsmsRecordJumpUrl('https://psms.bpoc.internal/?token=SECRET123', 'TL-GY000101')
  assert.ok(cleaned && !cleaned.includes('SECRET123') && !cleaned.includes('token='))
})

test('4. 轮询客户端：paired 模式下 revision 不一致自动重读，持续不一致/403/超时保留上次完整快照且不切模拟值，零凭据头', async () => {
  let callCount = 0
  let mode = 'ok'
  const seenHeaders = []

  const fakeFetch = async (url, init) => {
    seenHeaders.push({ url, headers: init?.headers ?? {} })
    callCount += 1
    const isPlans = String(url).includes('/plans')

    if (mode === 'ok') {
      return new Response(
        JSON.stringify({
          ok: true,
          revision: 62,
          lastSuccessAt: '2026-12-22T09:20:00+08:00',
          data: isPlans
            ? [{ taskId: 'TL-GY000101', planId: 'PLN-01', version: 'v1', cargo: '螺纹钢', plannedQty: 20, unit: '捆' }]
            : [{ taskId: 'TL-GY000101', version: 16, status: '等待仓储', progress: 64, completedQty: 12, receivedQty: 5, unit: '捆' }],
        }),
        { status: 200 },
      )
    }
    if (mode === 'mismatch') {
      return new Response(
        JSON.stringify({ ok: true, revision: isPlans ? 63 : 64, data: [] }),
        { status: 200 },
      )
    }
    if (mode === 'forbidden') {
      return new Response(
        JSON.stringify({ ok: false, errorCode: 'UPSTREAM_FORBIDDEN', errorMessage: 'HTTP 403' }),
        { status: 502 },
      )
    }
    if (mode === 'empty') {
      return new Response(
        JSON.stringify({ ok: true, revision: 65, lastSuccessAt: '2026-12-22T09:25:00+08:00', data: [] }),
        { status: 200 },
      )
    }
    throw Object.assign(new Error('timeout'), { name: 'AbortError' })
  }

  const poller = new PsmsProcessPoller({
    apiBaseUrl: '/api/v1',
    transportMode: 'paired',
    maxRevisionRetries: 1,
    fetchImpl: fakeFetch,
  })

  // 正常拉取 rev=62
  const s1 = await poller.pollOnce()
  assert.equal(s1.ok, true)
  assert.equal(s1.stale, false)
  assert.equal(s1.revision, 62)
  assert.equal(s1.items.length, 1)

  // 验证浏览器请求不含任何 Authorization / Bearer / GY_DTS_READ_TOKEN
  for (const h of seenHeaders) {
    const keys = Object.keys(h.headers).map((k) => k.toLowerCase())
    assert.equal(keys.includes('authorization'), false)
    assert.equal(String(h.url).includes('token'), false)
  }

  // revision 持续不一致 -> 保留 rev=62 快照并标 stale
  mode = 'mismatch'
  const beforeCalls = callCount
  const s2 = await poller.pollOnce()
  assert.equal(s2.ok, false)
  assert.equal(s2.stale, true)
  assert.equal(s2.errorCode, 'REVISION_MISMATCH')
  assert.equal(s2.revision, 62)
  assert.equal(s2.items.length, 1)
  assert.equal(callCount - beforeCalls, 4) // 2 attempts * 2 endpoints

  // 上游 403 -> 保留 rev=62 快照，不切模拟值
  mode = 'forbidden'
  const s3 = await poller.pollOnce()
  assert.equal(s3.ok, false)
  assert.equal(s3.stale, true)
  assert.equal(s3.errorCode, 'UPSTREAM_FORBIDDEN')
  assert.equal(s3.revision, 62)
  assert.equal(s3.items.length, 1)

  // 客户端超时 -> 保留 rev=62 快照并保留 lastSuccessAt
  mode = 'timeout'
  const s4 = await poller.pollOnce()
  assert.equal(s4.ok, false)
  assert.equal(s4.stale, true)
  assert.equal(s4.errorCode, 'CLIENT_TIMEOUT')
  assert.equal(s4.lastSuccessAt, '2026-12-22T09:20:00+08:00')
  assert.equal(s4.items.length, 1)

  // 空列表 rev=65 -> 诚实清空，不回退模拟值
  mode = 'empty'
  const s5 = await poller.pollOnce()
  assert.equal(s5.ok, true)
  assert.equal(s5.stale, false)
  assert.equal(s5.revision, 65)
  assert.equal(s5.items.length, 0)

  poller.stop()
})

test('5. 乱序旧请求绝不覆盖新响应，卸载 stop() 立即中止在途请求并停止轮询', async () => {
  const resolvers = []
  let abortedCount = 0

  const fakeFetch = (_url, init) =>
    new Promise((resolve, reject) => {
      init?.signal?.addEventListener('abort', () => {
        abortedCount += 1
        reject(Object.assign(new Error('Aborted'), { name: 'AbortError' }))
      })
      resolvers.push(resolve)
    })

  const poller = new PsmsProcessPoller({
    apiBaseUrl: '/api/v1',
    transportMode: 'aggregated',
    timeoutMs: 5000,
    fetchImpl: fakeFetch,
  })

  // 同时发出 req1(慢) 和 req2(快)
  const p1 = poller.pollOnce()
  const p2 = poller.pollOnce()
  assert.equal(resolvers.length, 2)

  // 先返回 req2 (rev=80)
  resolvers[1](
    new Response(
      JSON.stringify({
        ok: true,
        stale: false,
        revision: 80,
        lastSuccessAt: '2026-12-22T10:00:00+08:00',
        items: [{ taskId: 'TL-NEW', isArchived: false }],
      }),
      { status: 200 },
    ),
  )
  await p2
  assert.equal(poller.getState().revision, 80)

  // 后返回旧 req1 (rev=70) -> 必须被丢弃，绝不覆盖 rev=80！
  resolvers[0](
    new Response(
      JSON.stringify({
        ok: true,
        stale: false,
        revision: 70,
        lastSuccessAt: '2026-12-22T09:50:00+08:00',
        items: [{ taskId: 'TL-OLD', isArchived: false }],
      }),
      { status: 200 },
    ),
  )
  await p1
  assert.equal(poller.getState().revision, 80)
  assert.equal(poller.getState().items[0].taskId, 'TL-NEW')

  // 卸载 stop() 必须立即中止在途请求
  const p3 = poller.pollOnce()
  poller.stop()
  await p3
  assert.equal(abortedCount, 1)
})

test('6. 对齐 S1 实测报文：WMS 仅有 eventId/locationCode 但无正式 exceptionId 时绝不生成任何链接，且 UTC 时间转北京时间', () => {
  const plansRes = {
    revision: 33,
    data: [
      {
        taskId: 'TL-GY000001',
        planId: 'P-9acde3be-fbf2-43dc-ba87-1453f912c5cb',
        version: '1',
        lineId: '01',
        route: '钢材铁路卸车入库',
        cargo: '钢筋',
        spec: 'HRB400E Φ16',
        plannedQty: 12,
        unit: '捆',
        area: 'ST-01',
        startAt: '2026-12-17T00:00:00.000Z',
        endAt: '2026-12-17T10:00:00.000Z',
      },
    ],
  }
  const execsRes = {
    revision: 33,
    data: [
      {
        taskId: 'TL-GY000001',
        version: 32,
        stage: '核对仓储入账',
        step: 4,
        node: '仓储实收',
        status: '等待仓储',
        progress: 58,
        completedQty: 12,
        receivedQty: 5,
        unit: '捆',
        device: 'EQ01',
        workPosition: 'ST-01',
        location: '01-03',
        track: '货3道',
        storage: '1号库位 / 01-03',
        waitReason: '请回查仓储实绩和异常，全部记账后再核验',
        blocked: false,
        exceptionOwner: 'WMS',
        exceptionId: null,
        exception: [
          {
            owner: 'WMS',
            message: '仓储冻结或盘点差异',
            exceptionId: null,
            eventId: 'WMS-EVT-999',
            locationCode: '01-03',
            countId: null,
          },
        ],
        updatedAt: '2026-12-22T03:01:42.456Z',
      },
    ],
  }

  const merged = mergePsmsPlansAndExecutions(plansRes, execsRes)
  assert.equal(merged.matched, true)
  const item = merged.items[0]
  assert.equal(item.exceptionOwner, 'WMS')
  assert.equal(item.exceptionId, null)
  assert.equal(item.exceptions[0].locationCode, '01-03')
  assert.equal(item.exceptions[0].eventId, 'WMS-EVT-999')
  assert.equal(item.exceptions[0].exceptionId, null)

  // WMS 无正式 exceptionId（即使有 eventId 与 locationCode）绝不拼工艺链接，也绝不拼仓储异常链接
  assert.equal(buildPsmsExceptionJumpUrl('https://psms.example.test', item.exceptions[0].exceptionId, item.exceptions[0].owner), null)
  assert.equal(
    buildWmsExceptionJumpUrl('https://wms.example.test', {
      exceptionId: item.exceptions[0].exceptionId,
      storage: item.exceptions[0].locationCode,
      taskId: item.taskId,
    }),
    null,
  )
  // UTC 时间转北京时间 (+08)
  assert.equal(formatPsmsTimestamp('2026-12-22T03:01:42.456Z'), '2026-12-22 11:01:42 (+08)')
})

test('7. 对齐 S1 状态枚举分栏、closeReason 及数值 0 与 null 严格区分', () => {
  // 在途枚举（全部必须为非归档）
  for (const st of ['待核对', '异常挂起', '待恢复', '等待仓储', '办理中', '任务接收', '任务分解', '工序组织', '设备协同', '执行跟踪', '结果反馈', '异常处置', '任务恢复']) {
    assert.equal(isArchivedPsmsStatus(st), false, `Expected active status: ${st}`)
  }
  // 归档栏严格接收 已归档 / 已关闭 / 已取消
  for (const st of ['已归档', '已关闭', '已取消']) {
    assert.equal(isArchivedPsmsStatus(st), true, `Expected archived status: ${st}`)
  }

  // 0 值与 null 严格区分，绝不混用
  assert.equal(formatEmptyablePercent(0), '0%')
  assert.equal(formatEmptyablePercent(null), EMPTY_DATA_LABEL)
  assert.equal(formatEmptyableQuantity(0, '捆'), '0 捆')
  assert.equal(formatEmptyableQuantity(null, '捆'), EMPTY_DATA_LABEL)

  // 已关闭 / 已取消保留 closeReason 且不等于进度 100%
  const merged = mergePsmsPlansAndExecutions(
    { revision: 40, data: [] },
    {
      revision: 40,
      data: [
        {
          taskId: 'TL-CLOSED-1',
          version: 2,
          status: '已关闭',
          closeReason: '原单已被新版本替代',
          progress: 0,
          completedQty: 0,
          receivedQty: null,
          unit: '捆',
          route: '钢材铁路卸车入库',
          cargo: '钢筋',
          spec: 'HRB400E Φ16',
        },
      ],
    },
  )
  assert.equal(merged.matched, true)
  const closed = merged.items[0]
  assert.equal(closed.isArchived, true)
  assert.equal(closed.closeReason, '原单已被新版本替代')
  assert.equal(closed.progress, 0)
  assert.equal(closed.receivedQty, null)
  assert.equal(closed.cargo, '钢筋')
})

test('8. 对齐 2026-12-23 PSMS 确认：两次挂起的 exceptionId 在恢复后均保留可复核，WMS 异常绝不混入', () => {
  // Simulated poller state in aggregated mode with backend observedExceptions payload
  const mergedItems1 = [
    { taskId: 'TL-1', isArchived: false, exceptionId: 'YC-1', exception: '堵料A', exceptionOwner: 'PSMS',
      exceptions: [{ exceptionId: 'YC-1', summary: '堵料A', owner: 'PSMS' }] },
  ]
  let obs = mergeObservedPsmsExceptions([], undefined, mergedItems1)
  assert.equal(obs.length, 1)
  assert.equal(obs[0].isCurrent, true)

  const mergedItems2 = [
    { taskId: 'TL-1', isArchived: false, exceptionId: 'YC-2', exception: '错位B', exceptionOwner: 'PSMS',
      exceptions: [{ exceptionId: 'YC-2', summary: '错位B', owner: 'PSMS' }] },
  ]
  obs = mergeObservedPsmsExceptions(obs, undefined, mergedItems2)
  assert.equal(obs.length, 2)
  assert.equal(obs.find((x) => x.exceptionId === 'YC-1').isCurrent, false)
  assert.equal(obs.find((x) => x.exceptionId === 'YC-2').isCurrent, true)

  // WMS exception mixed in never enters observed PSMS exceptions
  const mergedItemsWms = [
    { taskId: 'TL-1', isArchived: false, exceptionId: null, exception: null, exceptionOwner: null,
      exceptions: [{ exceptionId: 'WMS-EX-9', summary: '仓储差异', owner: 'WMS' }] },
  ]
  obs = mergeObservedPsmsExceptions(obs, undefined, mergedItemsWms)
  assert.deepEqual(obs.map((x) => x.exceptionId).sort(), ['YC-1', 'YC-2'])
  assert.ok(obs.every((x) => x.isCurrent === false))
  assert.equal(buildPsmsExceptionJumpUrl('https://psms.bpoc.internal', 'YC-1', 'PSMS'),
    'https://psms.bpoc.internal/process/exceptions?exceptionId=YC-1&from=dts')
})
