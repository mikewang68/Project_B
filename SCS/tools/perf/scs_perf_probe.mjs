#!/usr/bin/env node
/**
 * SCS 性能计时样本采集脚本（本地回环环境，无第三方依赖，需 Node >= 22 的原生 fetch / WebSocket）。
 *
 * 采样项（均读取程序代码记录的时间戳）：
 *  - P01 普通页面操作：逐项请求首页/大屏/告警/围栏/人员/联锁页面加载所用只读接口，
 *    记录客户端 startMs / endMs / durationMs 与后端 X-Trace-Id（对应后端 ACCESS 日志 startMs/endMs/durationMs）。
 *  - P03 告警推送：先建立 /ws/live 连接，POST /api/v1/mobile/hazards 生成一条告警，
 *    记录告警 occurredAt（告警生成）、WS event.ts（推送发出）、客户端 receiveMs（前端可见），
 *    计算端到端推送延迟 e2eMs = receiveMs - occurredAt。
 *
 * 用法：
 *   node tools/perf/scs_perf_probe.mjs --base http://127.0.0.1:8080 --out ../SCS性能测试证据-20261217 --rounds 20 --push-rounds 5
 */

import { mkdirSync, writeFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { randomUUID } from 'node:crypto'

const args = Object.fromEntries(
  process.argv.slice(2).reduce((acc, cur, i, arr) => {
    if (cur.startsWith('--')) acc.push([cur.slice(2), arr[i + 1] && !arr[i + 1].startsWith('--') ? arr[i + 1] : 'true'])
    return acc
  }, []),
)
const BASE = (args.base || 'http://127.0.0.1:8080').replace(/\/$/, '')
const OUT = resolve(args.out || 'perf-evidence')
const ROUNDS = Number(args.rounds || 20)
const PUSH_ROUNDS = Number(args['push-rounds'] || args.pushRounds || 5)
mkdirSync(OUT, { recursive: true })

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

function stats(values) {
  const v = values.filter((x) => Number.isFinite(x)).sort((a, b) => a - b)
  if (!v.length) return null
  const pct = (p) => v[Math.min(v.length - 1, Math.ceil((v.length * p) / 100) - 1)]
  const sum = v.reduce((a, b) => a + b, 0)
  return {
    count: v.length, minMs: v[0], avgMs: Math.round((sum / v.length) * 10) / 10, maxMs: v[v.length - 1],
    p50Ms: pct(50), p95Ms: pct(95),
  }
}

async function timedFetch(path, options = {}) {
  const traceId = options.traceId || `perf-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`
  const headers = { ...(options.headers || {}), 'X-Trace-Id': traceId }
  const startMs = Date.now()
  let response
  try {
    response = await fetch(BASE + path, { ...options, headers })
    const text = await response.text()
    const endMs = Date.now()
    let json = null
    try { json = JSON.parse(text) } catch {}
    return { ok: response.ok, status: response.status, text, json, traceId, startMs, endMs, durationMs: endMs - startMs }
  } catch (err) {
    const endMs = Date.now()
    return { ok: false, status: 0, error: String(err), traceId, startMs, endMs, durationMs: endMs - startMs }
  }
}

const PAGE_OPS = [
  ['P01-home-summary', '首页总览-顶部指标', '/api/v1/overview/summary'],
  ['P01-home-map', '首页总览-二维地图', '/api/v1/overview/map'],
  ['P01-home-feed', '首页总览-告警列表', '/api/v1/overview/alerts/feed'],
  ['P01-home-trend', '首页总览-风险趋势', '/api/v1/overview/risk-trend'],
  ['P01-home-distribution', '首页总览-风险分布', '/api/v1/overview/risk-distribution'],
  ['P01-screen-overview', '安全大屏-综合概况', '/api/v1/screen/overview'],
  ['P01-alert-list', '告警中心-告警列表', '/api/v1/alerts?page=1&pageSize=20'],
  ['P01-alert-metrics', '告警中心-顶部指标', '/api/v1/alerts/metrics'],
  ['P01-fence-list', '电子围栏-围栏列表', '/api/v1/fences'],
  ['P01-personnel-list', '人员定位-人员台账', '/api/v1/personnel'],
  ['P01-personnel-live', '人员定位-实时位置', '/api/v1/personnel/live'],
]

const PIXEL_PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
  'base64',
)

async function collectP01(samples) {
  const summary = []
  for (const [op, label, path] of PAGE_OPS) {
    // 预热 1 次，不计入样本
    await timedFetch(path, { traceId: `perf-warmup-${op}` })
    const rows = []
    for (let i = 0; i < ROUNDS; i++) {
      const r = await timedFetch(path)
      if (r.status < 200 || r.status >= 300) {
        rows.push({ indicator: 'P01', op, label, path, round: i + 1, traceId: r.traceId, startMs: r.startMs, endMs: r.endMs, durationMs: r.durationMs, status: r.status, error: r.error || r.text?.slice(0, 200) })
      } else {
        rows.push({ indicator: 'P01', op, label, path, round: i + 1, traceId: r.traceId, startMs: r.startMs, endMs: r.endMs, durationMs: r.durationMs, status: r.status })
      }
      await sleep(15)
    }
    samples.push(...rows)
    const okRows = rows.filter((x) => x.status >= 200 && x.status < 300)
    const s = stats(okRows.map((x) => x.durationMs))
    summary.push({ indicator: 'P01', op, label, path, status: rows[rows.length - 1].status, ...(s || { count: 0 }) })
  }
  return summary
}

function connectLive() {
  return new Promise((resolvePromise, reject) => {
    const wsUrl = BASE.replace(/^http/, 'ws') + '/ws/live'
    const ws = new WebSocket(wsUrl)
    const messages = []
    const timer = setTimeout(() => reject(new Error(`WebSocket 连接超时: ${wsUrl}`)), 8000)
    ws.onmessage = (ev) => {
      try {
        const raw = JSON.parse(String(ev.data))
        messages.push({ raw, receiveMs: Date.now() })
      } catch { /* 忽略非 JSON 帧 */ }
    }
    ws.onopen = () => { clearTimeout(timer); resolvePromise({ ws, messages }) }
    ws.onerror = (e) => { clearTimeout(timer); reject(new Error('WebSocket 连接失败: ' + (e?.message || wsUrl))) }
  })
}

async function collectP03(samples) {
  let live
  try {
    live = await connectLive()
  } catch (err) {
    console.error('[P03] ' + err.message)
    return null
  }
  const { ws, messages } = live
  await sleep(200)
  const rows = []
  for (let round = 1; round <= PUSH_ROUNDS; round++) {
    // 1) 上传现场照片（移动端异常填报接口要求至少 1 张照片）
    const form = new FormData()
    form.append('file', new Blob([PIXEL_PNG], { type: 'image/png' }), 'perf-scan.png')
    const upload = await timedFetch('/api/v1/mobile/attachments', { method: 'POST', body: form })
    const photoId = upload.json?.id
    if (!photoId) {
      rows.push({ indicator: 'P03', round, error: `照片上传失败 status=${upload.status} body=${upload.text?.slice(0, 200)}` })
      continue
    }
    const clientReportId = randomUUID()
    const traceId = `perf-push-${Date.now()}-${round}`
    const body = JSON.stringify({
      clientReportId, area: '钢材铁路卸车与转接区', deviceCode: `PERF-PUSH-${round}`,
      eventType: '人员安全隐患', description: `性能测试告警推送计时样本 第${round}条`, photoIds: [photoId],
    })
    const beforeCount = messages.length
    const started = await timedFetch('/api/v1/mobile/hazards', {
      method: 'POST', traceId, headers: { 'Content-Type': 'application/json' }, body,
    })
    const alert = started.json
    if (!started.ok || !alert?.id) {
      rows.push({ indicator: 'P03', round, traceId, error: `建单失败 status=${started.status} body=${started.text?.slice(0, 200)}` })
      continue
    }
    const generatedMs = Date.parse(alert.occurredAt)
    // 2) 等待 /ws/live 收到对应 alert.new 消息（最多 5 秒）
    const deadline = Date.now() + 5000
    let hit = null
    while (Date.now() < deadline) {
      hit = messages.slice(beforeCount).find((m) => m.raw?.type === 'alert.new' && m.raw?.data?.alertId === alert.id)
      if (hit) break
      await sleep(5)
    }
    if (!hit) {
      rows.push({ indicator: 'P03', round, traceId, alertId: alert.id, error: '5 秒内未收到 alert.new 推送', generatedMs, occurredAt: alert.occurredAt })
      continue
    }
    const emitMs = Date.parse(hit.raw.ts)
    rows.push({
      indicator: 'P03', round, traceId, alertId: alert.id, clientReportId,
      sendMs: started.startMs, httpEndMs: started.endMs, httpDurationMs: started.durationMs,
      occurredAt: alert.occurredAt, generatedMs, emitMs, receiveMs: hit.receiveMs,
      e2eMs: hit.receiveMs - generatedMs, wireMs: hit.receiveMs - emitMs,
      publishMs: emitMs - generatedMs,
    })
    await sleep(80)
  }
  try { ws.close() } catch {}
  samples.push(...rows)
  const ok = rows.filter((r) => Number.isFinite(r.e2eMs))
  const s = stats(ok.map((r) => r.e2eMs))
  return { indicator: 'P03', op: 'P03-alert-push', label: '告警推送（告警生成→前端 /ws/live 可见）', ...(s || { count: 0 }) }
}

function toCsv(rows) {
  const cols = ['indicator', 'op', 'label', 'round', 'path', 'traceId', 'status', 'startMs', 'endMs', 'durationMs',
    'alertId', 'occurredAt', 'generatedMs', 'emitMs', 'receiveMs', 'e2eMs', 'wireMs', 'publishMs', 'httpDurationMs', 'error']
  const esc = (v) => v === undefined || v === null ? '' : '"' + String(v).replaceAll('"', '""') + '"'
  return [cols.join(','), ...rows.map((r) => cols.map((c) => esc(r[c])).join(','))].join('\n')
}

const startedAt = new Date()
const samples = []
const p01 = await collectP01(samples)
const p03 = await collectP03(samples)
const finishedAt = new Date()

const result = { base: BASE, startedAt: startedAt.toISOString(), finishedAt: finishedAt.toISOString(), rounds: ROUNDS, pushRounds: PUSH_ROUNDS, p01, p03, samples }
writeFileSync(join(OUT, 'perf_samples.json'), JSON.stringify(result, null, 2), 'utf-8')
writeFileSync(join(OUT, 'perf_samples.csv'), '﻿' + toCsv(samples), 'utf-8')
console.log(JSON.stringify({ out: OUT, p01: p01.map((x) => ({ indicator: x.indicator, op: x.op, label: x.label, count: x.count, avgMs: x.avgMs, maxMs: x.maxMs, p95Ms: x.p95Ms })), p03 }, null, 2))
