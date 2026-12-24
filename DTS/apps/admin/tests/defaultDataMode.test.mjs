/**
 * 默认数据源防回归单测：防止构建漏传 VITE_DEFAULT_DATA_MODE 时线上退回 offline_sim 仿真数据。
 * 运行：node --test tests/defaultDataMode.test.mjs
 */
import assert from 'node:assert/strict'
import test from 'node:test'

import { resolveDefaultDataMode } from '../src/services/dataSourceMode.ts'

test('未传 VITE_DEFAULT_DATA_MODE 时默认 realtime_readonly（2026-12-25 回归修复）', () => {
  assert.equal(resolveDefaultDataMode(undefined), 'realtime_readonly')
  assert.equal(resolveDefaultDataMode(''), 'realtime_readonly')
})

test('显式传 realtime_readonly 或未知值时均保持 realtime_readonly', () => {
  assert.equal(resolveDefaultDataMode('realtime_readonly'), 'realtime_readonly')
  assert.equal(resolveDefaultDataMode('mock'), 'realtime_readonly')
})

test('仅显式指定 offline_sim 时才默认离线仿真', () => {
  assert.equal(resolveDefaultDataMode('offline_sim'), 'offline_sim')
})
