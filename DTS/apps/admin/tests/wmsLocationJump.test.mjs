/**
 * WMS-EX13 三维点击跳 WMS 深链 URL 契约单测（2026-12-24 与周绪敬最终定稿口径）
 * 运行：node --test tests/wmsLocationJump.test.mjs
 */
import assert from 'node:assert/strict'
import test from 'node:test'

import { buildWmsLocationUrl } from '../src/services/wmsJumpUrl.ts'

test('WMS-EX13: 筒仓跳 /silos?locationCode=SILO-xx&from=dts', () => {
  assert.equal(
    buildWmsLocationUrl('https://wms.bpoc.internal/', 'SILO-01'),
    'https://wms.bpoc.internal/silos?locationCode=SILO-01&from=dts',
  )
})

test('WMS-EX13: 筒仓带批次号仍落 /silos 并追加 batchNo', () => {
  assert.equal(
    buildWmsLocationUrl('https://wms.bpoc.internal', 'SILO-09', 'LOT-20261224-A05'),
    'https://wms.bpoc.internal/silos?locationCode=SILO-09&from=dts&batchNo=LOT-20261224-A05',
  )
})

test('WMS-EX13: 钢材跨统一落 /spans（有无批次号均为跨位页）', () => {
  assert.equal(
    buildWmsLocationUrl('https://wms.bpoc.internal/', 'REBAR-BAY-03', 'LOT-001'),
    'https://wms.bpoc.internal/spans?locationCode=REBAR-BAY-03&from=dts&batchNo=LOT-001',
  )
  assert.equal(
    buildWmsLocationUrl('https://wms.bpoc.internal/', 'REBAR-BAY-03'),
    'https://wms.bpoc.internal/spans?locationCode=REBAR-BAY-03&from=dts',
  )
})

test('WMS-EX13: 别名 A01/B20/STEEL-BAY 与 BC-xx 归一化为正式编码并分流', () => {
  assert.equal(
    buildWmsLocationUrl('https://wms.bpoc.internal/', 'A01'),
    'https://wms.bpoc.internal/silos?locationCode=SILO-01&from=dts',
  )
  assert.equal(
    buildWmsLocationUrl('https://wms.bpoc.internal/', 'B20'),
    'https://wms.bpoc.internal/silos?locationCode=SILO-40&from=dts',
  )
  assert.equal(
    buildWmsLocationUrl('https://wms.bpoc.internal/', 'STEEL-BAY-07'),
    'https://wms.bpoc.internal/spans?locationCode=REBAR-BAY-07&from=dts',
  )
  assert.equal(
    buildWmsLocationUrl('https://wms.bpoc.internal/', 'BC-03'),
    'https://wms.bpoc.internal/spans?locationCode=REBAR-BAY-03&from=dts',
  )
})

test('WMS-EX13: 可选 exceptionId / taskId 有值才拼且正确编码，绝不带凭据参数', () => {
  const url = buildWmsLocationUrl(
    'https://wms.bpoc.internal/?token=LEAK&password=LEAK#old',
    'REBAR-BAY-03',
    '批次/01',
    { exceptionId: 'EX-01', taskId: 'TL-GY000101' },
  )
  assert.ok(url.startsWith('https://wms.bpoc.internal/spans?'))
  assert.ok(!url.includes('LEAK'))
  assert.ok(!url.includes('token='))
  assert.ok(!url.includes('password='))
  assert.equal(
    url,
    'https://wms.bpoc.internal/spans?locationCode=REBAR-BAY-03&from=dts&batchNo=%E6%89%B9%E6%AC%A1%2F01&exceptionId=EX-01&taskId=TL-GY000101',
  )
})

test('WMS-EX13: 无 targetId 时落到 /inventory（不带空 locationCode）', () => {
  assert.equal(
    buildWmsLocationUrl('https://wms.bpoc.internal/'),
    'https://wms.bpoc.internal/inventory?from=dts',
  )
})
