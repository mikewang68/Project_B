import test from 'node:test'
import assert from 'node:assert/strict'

import {
  DEFAULT_DTS_RUNTIME_CONFIG,
  fetchDtsRuntimeConfig,
  normalizeDtsRuntimeConfig,
  normalizeQualityPreset,
  resolveQualityRenderParams,
} from '../src/services/runtimeConfigApi.ts'
import {
  clampGantryPose,
  getGantryAntiCollisionSpacing,
  setGantryAntiCollisionSpacing,
} from '../src/twin3d/sceneGeometryGuard.ts'

test('resolveQualityRenderParams maps HIGH/BALANCED/PERFORMANCE deterministically', () => {
  assert.deepEqual(resolveQualityRenderParams('HIGH'), { resolutionScale: 1.25, fxaaEnabled: true })
  assert.deepEqual(resolveQualityRenderParams('BALANCED'), { resolutionScale: 1.0, fxaaEnabled: true })
  assert.deepEqual(resolveQualityRenderParams('PERFORMANCE'), { resolutionScale: 0.75, fxaaEnabled: false })
  assert.equal(normalizeQualityPreset('performance'), 'PERFORMANCE')
  assert.equal(normalizeQualityPreset('unknown'), 'BALANCED')
})

test('normalizeDtsRuntimeConfig enforces cross-key bounds and preserves valid SYS payload', () => {
  const normalized = normalizeDtsRuntimeConfig({
    ok: true,
    source: 'SYS_CONFIG',
    configVersion: 1735800000000,
    dts: {
      pollIntervalMs: 3000,
      renderQualityPreset: 'PERFORMANCE',
      defaultLayerVisibility: {
        storage: true,
        health: true,
        safety: true,
        routeGuides: true,
        plannedZones: false,
        cadOverlay: true,
      },
    },
    wms: {
      steelSpanCount: 15,
      steelSlotsPerSpan: 10,
      steelMaxStackLayers: 6,
      siloTotalCount: 40,
      siloHighLevelAlertPct: 72,
      siloLowLevelAlertPct: 20,
    },
    ehms: {
      healthWarningScore: 80,
      healthCriticalScore: 55,
    },
    scs: {
      gantryMinWarningSpacingM: 18,
      gantryMinHardSpacingM: 8,
    },
    publicCatalogs: {
      cargoTypesCount: 5,
      workstationsCount: 6,
      equipmentTypesCount: 7,
      waitReasonsCount: 5,
    },
  })

  assert.equal(normalized.source, 'SYS_CONFIG')
  assert.equal(normalized.configVersion, 1735800000000)
  assert.equal(normalized.dts.renderQualityPreset, 'PERFORMANCE')
  assert.equal(normalized.dts.defaultLayerVisibility.storage, true)
  assert.equal(normalized.dts.defaultLayerVisibility.plannedZones, false)
  assert.equal(normalized.wms.steelSpanCount, 15)
  assert.equal(normalized.wms.siloHighLevelAlertPct, 72)
  assert.equal(normalized.wms.siloLowLevelAlertPct, 20)
  assert.equal(normalized.ehms.healthWarningScore, 80)
  assert.equal(normalized.ehms.healthCriticalScore, 55)
  assert.equal(normalized.scs.gantryMinWarningSpacingM, 18)
  assert.equal(normalized.scs.gantryMinHardSpacingM, 8)
  assert.equal(normalized.publicCatalogs.cargoTypesCount, 5)
})

test('fetchDtsRuntimeConfig falls back cleanly when endpoint fails', async () => {
  const calls = []
  const okRes = await fetchDtsRuntimeConfig({
    apiBaseUrl: 'https://dts.bproject.de5.net',
    regionId: 'SHEN_TIE',
    refresh: true,
    fetchImpl: async (url) => {
      calls.push(String(url))
      return {
        ok: true,
        async json() {
          return {
            ok: true,
            source: 'SYS_CONFIG',
            configVersion: 42,
            dts: { renderQualityPreset: 'HIGH' },
            wms: { siloHighLevelAlertPct: 78 },
          }
        },
      }
    },
  })
  assert.equal(calls.length, 1)
  assert.match(calls[0], /\/api\/v1\/dts\/runtime-config\?regionId=SHEN_TIE&refresh=1$/)
  assert.equal(okRes.dts.renderQualityPreset, 'HIGH')
  assert.equal(okRes.wms.siloHighLevelAlertPct, 78)

  // Verify API_BASE_URL='/api/v1' does NOT double-prefix /api/v1/api/v1!
  const apiPrefixCalls = []
  await fetchDtsRuntimeConfig({
    apiBaseUrl: '/api/v1',
    regionId: 'SHEN_TIE',
    fetchImpl: async (url) => {
      apiPrefixCalls.push(String(url))
      return { ok: true, async json() { return { ok: true, source: 'SYS_CONFIG' } } }
    },
  })
  assert.equal(apiPrefixCalls[0], '/api/v1/dts/runtime-config?regionId=SHEN_TIE')

  const fallbackRes = await fetchDtsRuntimeConfig({
    apiBaseUrl: 'https://dts.bproject.de5.net',
    fetchImpl: async () => {
      throw new Error('network down')
    },
  })
  assert.deepEqual(fallbackRes, DEFAULT_DTS_RUNTIME_CONFIG)
})

test('setGantryAntiCollisionSpacing dynamically adjusts clampGantryPose separation and restores default', () => {
  const orig = getGantryAntiCollisionSpacing()
  try {
    const updated = setGantryAntiCollisionSpacing(20.0, 10.0)
    assert.equal(updated.warnDistanceM, 20.0)
    assert.equal(updated.hardStopDistanceM, 10.0)
    assert.equal(updated.minCenterSpacingM, 26.0) // 2 * 8m + 10m

    const clamped = clampGantryPose(
      'CR-02',
      { gantryX: 3650, gantryY: 1648, trolleyOffset: 0, hoistHeight: 12 },
      { 'CR-01': 3640, 'CR-03': 3800 },
    )
    assert.equal(clamped.gantryX, 3666) // 3640 + 26
  } finally {
    setGantryAntiCollisionSpacing(orig.warnDistanceM, orig.hardStopDistanceM)
  }
})
