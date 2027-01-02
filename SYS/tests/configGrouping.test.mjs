/**
 * SYS 五大业务系统统一参数配置前端分类与模板契约单测（TDD）
 * 运行：node --test tests/configGrouping.test.mjs
 */
import assert from 'node:assert/strict'
import test from 'node:test'

import {
  CONFIG_TABS,
  DEFAULT_PUBLIC_CARGO_TYPES,
  DEFAULT_VIDEO_CAMERA_MAPPINGS,
  DEFAULT_WMS_SILO_ZONES,
  classifyConfigTab,
  classifyConfigTier,
  filterConfigsForTab,
  getStructuredTableSchema,
  isLongTextConfig,
  isPublicSharedKey,
  numberBoundsForConfig,
  parseDtsLayerVisibilityJson,
  PRESET_TEMPLATES_BY_TAB,
  syncCameraMappingsToTotalCount,
  validateConfigDraftValue,
  validateStructuredJsonText,
  validateVideoCameraMappingsJsonText,
} from '../src/sys/configGrouping.ts'

function c(key, group, type = 'string', value = '1') {
  return {
    id: 'cfg-' + key,
    key,
    label: key,
    group,
    value,
    type,
    scopeKind: 'GLOBAL',
    editable: 1,
  }
}

test('分类 Tab 覆盖五大业务系统（WMS/SCS/PSMS/EHMS/DTS）+ 视频监控 + 大模型 + 平台基础', () => {
  const values = CONFIG_TABS.map((t) => t.value)
  for (const v of ['ALL', 'WMS', 'SCS', 'PSMS', 'EHMS', 'DTS', 'VIDEO', 'AI', 'PLATFORM']) {
    assert.ok(values.includes(v), `缺少 Tab: ${v}`)
  }
})

test('参数键与分组正确归入对应子系统 Tab，各子系统互不串台', () => {
  assert.equal(classifyConfigTab(c('wms.steel.spanCount', '仓储参数(WMS)')), 'WMS')
  assert.equal(classifyConfigTab(c('scs.alarm.pushMinLevel', '安全参数(SCS)', 'select', 'WARNING')), 'SCS')
  assert.equal(classifyConfigTab(c('ehms.check.cycleDays', '设备参数(EHMS)', 'number', '7')), 'EHMS')
  assert.equal(classifyConfigTab(c('psms.plan.batchSize', '工艺参数(PSMS)', 'number', '4')), 'PSMS')
  assert.equal(classifyConfigTab(c('dts.realtime.pollIntervalMs', '孪生参数(DTS)', 'number', '5000')), 'DTS')
  assert.equal(classifyConfigTab(c('video.stream.subBitrateMbps', '视频监控参数(VIDEO)', 'number', '2')), 'VIDEO')
  assert.equal(classifyConfigTab(c('ai.llm.temperature', '大模型参数(AI)', 'number', '0.2')), 'AI')
  assert.equal(classifyConfigTab(c('security.pwdMinLen', '安全策略', 'number', '8')), 'PLATFORM')
  assert.equal(classifyConfigTab(c('monitor.heartbeat.intervalMs', '运行监测', 'number', '5000')), 'PLATFORM')
  assert.equal(classifyConfigTab(c('sys.name', '基础设置', 'string', '智慧平台')), 'PLATFORM')
})

test('filterConfigsForTab 按 Tab 精准过滤，ALL 返回全部', () => {
  const items = [
    c('wms.steel.spanCount', '仓储参数(WMS)', 'number', '13'),
    c('scs.alarm.pushMinLevel', '安全参数(SCS)', 'select', 'WARNING'),
    c('ai.llm.model', '大模型参数(AI)'),
  ]
  assert.equal(filterConfigsForTab(items, 'ALL').length, 3)
  assert.equal(filterConfigsForTab(items, 'WMS').length, 1)
  assert.equal(filterConfigsForTab(items, 'WMS')[0].key, 'wms.steel.spanCount')
  assert.equal(filterConfigsForTab(items, 'SCS').length, 1)
  assert.equal(filterConfigsForTab(items, 'AI').length, 1)
})

test('五大业务系统预置模板齐全（含默认 23 项中各系统专属项），且不含明文密码/apiKey 键', () => {
  for (const tab of ['WMS', 'SCS', 'DTS', 'AI', 'VIDEO']) {
    const tpl = PRESET_TEMPLATES_BY_TAB[tab]
    assert.ok(Array.isArray(tpl) && tpl.length >= 1, `${tab} 缺少预置模板`)
    for (const item of tpl) {
      assert.ok(!/password/i.test(item.key), `禁止预置密码键 ${item.key}`)
      assert.ok(!/apiKey$/i.test(item.key), `禁止预置 apiKey 本体键 ${item.key}`)
      assert.ok(item.group && item.label && item.key && (item.value !== '' || item.key.endsWith('.ai.systemPrompt')))
    }
  }
})

test('长文本提示词判定与数值范围约束元数据合理', () => {
  assert.equal(isLongTextConfig(c('ai.llm.systemPrompt', '大模型参数(AI)', 'string', '你是助手')), true)
  assert.equal(isLongTextConfig(c('custom.promptTemplate', '大模型参数(AI)', 'textarea', '模板')), true)
  assert.equal(isLongTextConfig(c('wms.steel.spanCount', '仓储参数(WMS)', 'number', '13')), false)

  const spanBounds = numberBoundsForConfig(c('wms.steel.spanCount', '仓储参数(WMS)', 'number', '13'))
  assert.equal(spanBounds.min, 1)
  assert.ok(spanBounds.max >= 15)
  assert.equal(spanBounds.precision, 0)

  const slotsBounds = numberBoundsForConfig(c('wms.steel.slotsPerSpan', '仓储参数(WMS)', 'number', '10'))
  assert.equal(slotsBounds.min, 1)

  const tempBounds = numberBoundsForConfig(c('ai.llm.temperature', '大模型参数(AI)', 'number', '0.2'))
  assert.equal(tempBounds.min, 0)
  assert.equal(tempBounds.max, 2)
})

test('第27次组会动态视频监控参数：支持25~64路mappingsJson超4000字、自动补齐与安全防呆', () => {
  const expanded = syncCameraMappingsToTotalCount(JSON.stringify(DEFAULT_VIDEO_CAMERA_MAPPINGS), 25)
  const res = validateVideoCameraMappingsJsonText(expanded)
  assert.equal(res.ok, true)
  assert.equal(res.items.length, 25)
  assert.ok(expanded.length > 4000)
  assert.equal(validateConfigDraftValue(c('video.camera.mappingsJson', '视频监控参数(VIDEO)', 'textarea', expanded), expanded), null)

  // 禁止裸 rtsp:// 或明文凭据
  const badRtsp = JSON.stringify([{ cameraCode: 'CAM-01', nameZh: '东门', url: 'rtsp://admin:123@10.0.0.1/live' }])
  assert.equal(validateVideoCameraMappingsJsonText(badRtsp).ok, false)

  // 命名规范防路径穿越
  assert.ok(validateConfigDraftValue(c('video.record.namingPattern', '视频监控参数(VIDEO)', 'string', ''), '../{cameraCode}.mp4'))
  assert.equal(validateConfigDraftValue(c('video.record.namingPattern', '视频监控参数(VIDEO)', 'string', ''), '{cameraCode}_{startCST}_{endCST}.mp4'), null)

  // 总数与切片周期边界
  const totalBounds = numberBoundsForConfig(c('video.camera.totalCount', '视频监控参数(VIDEO)', 'number', '25'))
  assert.equal(totalBounds.min, 1)
  assert.equal(totalBounds.max, 64)
  const segBounds = numberBoundsForConfig(c('video.record.segmentDurationSec', '视频监控参数(VIDEO)', 'number', '180'))
  assert.equal(segBounds.min, 60)
  assert.equal(segBounds.max, 600)
})

test('T1.2 三级动态配置底座：公共目录 Tab、A/B/C 分级、结构化表格校验与 DTS 图层开关解析', () => {
  const tabs = CONFIG_TABS.map((t) => t.value)
  assert.ok(tabs.includes('PUBLIC'))
  assert.equal(classifyConfigTab(c('public.cargo.typesJson', '公共目录(PUBLIC)', 'textarea', '[]')), 'PUBLIC')
  assert.equal(classifyConfigTab(c('audit.trust.enabledEventTypesJson', '公共目录(PUBLIC)', 'textarea', '[]')), 'PUBLIC')
  assert.equal(isPublicSharedKey('public.cargo.typesJson'), true)
  assert.equal(isPublicSharedKey('wms.silo.totalCount'), false)

  // A/B/C 分级
  assert.equal(classifyConfigTier(c('wms.silo.totalCount', '仓储参数(WMS)', 'number', '40')).tier, 'C')
  assert.equal(classifyConfigTier(c('wms.steel.spanCount', '仓储参数(WMS)', 'number', '15')).tier, 'C')
  assert.equal(classifyConfigTier(c('public.cargo.typesJson', '公共目录(PUBLIC)', 'textarea', '[]')).tier, 'B')
  assert.equal(classifyConfigTier(c('audit.trust.enabledEventTypesJson', '公共目录(PUBLIC)', 'textarea', '[]')).tier, 'B')
  assert.equal(classifyConfigTier(c('dts.render.qualityPreset', '孪生参数(DTS)', 'select', 'BALANCED')).tier, 'A')

  // 结构化 JSON 校验
  assert.ok(getStructuredTableSchema('public.cargo.typesJson'))
  assert.ok(getStructuredTableSchema('wms.silo.zonesJson'))
  assert.ok(getStructuredTableSchema('audit.trust.enabledEventTypesJson'))
  const okCargo = validateStructuredJsonText('public.cargo.typesJson', JSON.stringify(DEFAULT_PUBLIC_CARGO_TYPES))
  assert.equal(okCargo.ok, true)
  assert.equal(okCargo.rows.length, 4)

  const badSiloRange = validateStructuredJsonText(
    'wms.silo.zonesJson',
    JSON.stringify([{ zoneCode: 'Z1', nameZh: '错区', startSiloNo: 20, endSiloNo: 10, capacityTon: 3000 }]),
  )
  assert.equal(badSiloRange.ok, false)

  const okSilo = validateStructuredJsonText('wms.silo.zonesJson', JSON.stringify(DEFAULT_WMS_SILO_ZONES))
  assert.equal(okSilo.ok, true)
  assert.equal(okSilo.rows.length, 3)

  const vis = parseDtsLayerVisibilityJson('{"storage":true,"health":false}')
  assert.equal(vis.storage, true)
  assert.equal(vis.health, false)
  assert.equal(vis.plannedZones, true)
})
