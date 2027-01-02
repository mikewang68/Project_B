/**
 * DTS V6.3 数据驱动三维覆盖层控制器（防穿模分层 + 增量脏检查差量更新）
 *
 * 三大独立图层（可在左侧 F-D01 面板按需勾选）：
 * 1. S2 仓储料位与库容层 (`storageVisible`)：
 *    - 40 座 3000T 筒仓贴壁料位指示筒（R=6.16m/6.26m，相邻仓保留 ≥1.48m 净空防擦碰）
 *    - 13 跨钢筋仓库动态库容包络（底面 Z=0.24m 防地坪 Z-fighting）
 * 2. S3 设备健康态势层 (`healthVisible`)：
 *    - 彻底消除旧版切穿铁轨/桥吊主梁/机电库屋顶/筒仓 12 柱的实心大圆盘；
 *    - 正常/待机态采用紧凑顶部净空状态指示点（零穿模、低 DrawCall）；仅故障/风险/关注态显示高可见外扩光环/灯塔。
 * 3. S4 立体电子围栏与监控视场锥层 (`safetyVisible`)：
 *    - 4 处 CAD 实测轮廓 3D 半透明激光围栏墙（底沿 Z=0.43m 高于轨顶防共面闪烁）
 *    - 监控点位与地面 FOV 投影锥（Z=0.33m 独立分层）
 */
import * as Cesium from 'cesium'
import { cadToCartesian3 } from './geo'
import { SITE_LAYOUT_V4 } from './siteLayoutV4'
import { MOCK_EQUIPMENT } from './mock/mockData'
import { SCENE_Z_LAYERS, SILO_OVERLAY_RADII } from './sceneGeometryGuard'
import {
  formatProvenanceBadge,
  type DeviceHealthOverlayItemV6,
  type SafetyTwinSnapshotV6,
  type StorageLocationStateV6,
  type SurveillanceCameraStateV6,
} from '@/services/twinIntegrationContracts'

const EQUIP_POS_MAP = new Map(MOCK_EQUIPMENT.map((e) => [e.id, e]))
const SILO_POS_MAP = new Map(SITE_LAYOUT_V4.ash.silos.map((s) => [s.id, s]))
const BAY_POS_MAP = new Map(SITE_LAYOUT_V4.rebar.bays.map((b) => [b.id, b]))

export interface OverlayRuntimeThresholds {
  siloHighLevelAlertPct: number
  siloLowLevelAlertPct: number
  healthWarningScore: number
  healthCriticalScore: number
}

const DEFAULT_OVERLAY_THRESHOLDS: OverlayRuntimeThresholds = {
  siloHighLevelAlertPct: 85,
  siloLowLevelAlertPct: 15,
  healthWarningScore: 75,
  healthCriticalScore: 50,
}

function storageColor(item: StorageLocationStateV6, thresholds: OverlayRuntimeThresholds): Cesium.Color {
  if (item.dataSource === 'REGION_ISOLATED') return Cesium.Color.fromCssColorString('#64748B')
  const pct = item.fillRatio * 100
  if (item.highLevelWarning || pct >= thresholds.siloHighLevelAlertPct) {
    return Cesium.Color.fromCssColorString('#EF4444')
  }
  if (item.locationId.startsWith('SILO-') && pct <= thresholds.siloLowLevelAlertPct) {
    return Cesium.Color.fromCssColorString('#F59E0B')
  }
  const midWarnPct = Math.max(thresholds.siloLowLevelAlertPct + 10, thresholds.siloHighLevelAlertPct - 13)
  if (pct >= midWarnPct) return Cesium.Color.fromCssColorString('#F59E0B')
  return item.category === 'CEMENT_SILO'
    ? Cesium.Color.fromCssColorString('#10B981')
    : item.category === 'FLYASH_SILO'
      ? Cesium.Color.fromCssColorString('#38BDF8')
      : Cesium.Color.fromCssColorString('#60A5FA')
}

function resolveHealthSeverity(
  item: DeviceHealthOverlayItemV6,
  thresholds: OverlayRuntimeThresholds,
): 'critical' | 'risk' | 'attention' | 'stale' | 'unknown' | 'normal' {
  if (item.status === 'fault') return 'critical'
  if (item.healthLevel === 'stale' || item.summaryStatus === 'STALE') return 'stale'
  if (item.healthLevel === 'unknown' || item.summaryStatus === 'UNKNOWN') return 'unknown'
  if (item.healthScore != null && Number.isFinite(item.healthScore)) {
    if (item.healthScore <= thresholds.healthCriticalScore) return 'critical'
    if (item.healthScore <= thresholds.healthWarningScore) return 'attention'
    return 'normal'
  }
  if (item.healthLevel === 'critical') return 'critical'
  if (item.healthLevel === 'risk') return 'risk'
  if (item.status === 'maintenance' || item.healthLevel === 'attention') return 'attention'
  return item.healthScore == null ? 'unknown' : 'normal'
}

function healthColor(item: DeviceHealthOverlayItemV6, thresholds: OverlayRuntimeThresholds): Cesium.Color {
  const sev = resolveHealthSeverity(item, thresholds)
  if (sev === 'critical') return Cesium.Color.fromCssColorString('#EF4444')
  if (sev === 'risk') return Cesium.Color.fromCssColorString('#F97316')
  if (sev === 'attention') return Cesium.Color.fromCssColorString('#F59E0B')
  if (sev === 'stale') return Cesium.Color.fromCssColorString('#94A3B8')
  if (sev === 'unknown') return Cesium.Color.fromCssColorString('#64748B')
  if (item.status === 'standby') return Cesium.Color.fromCssColorString('#38BDF8')
  if (item.status === 'offline') return Cesium.Color.fromCssColorString('#64748B')
  return Cesium.Color.fromCssColorString('#34D399')
}

function fenceColor(status: string): Cesium.Color {
  if (status === 'BREACHED') return Cesium.Color.fromCssColorString('#EF4444')
  if (status === 'WARN') return Cesium.Color.fromCssColorString('#F59E0B')
  if (status === 'BYPASSED') return Cesium.Color.fromCssColorString('#94A3B8')
  return Cesium.Color.fromCssColorString('#10B981')
}

/** 计算设备无穿模健康指示高度（严格位于主体顶部安全净空处，机电库桥吊绝不顶穿 14.5m 屋顶） */
function computeSafeHealthBeaconZ(def: (typeof MOCK_EQUIPMENT)[number]): number {
  if (def.id.startsWith('BC-MECH-')) return 12.1
  switch (def.type) {
    case 'gantry_crane':
      return (def.height ?? 22) + 3.4
    case 'bridge_crane':
      return (def.height ?? 13) + 2.9
    case 'mobile_tipper':
      return 6.2
    case 'silo_loader':
      return 6.8
    case 'elevator':
      return (def.height ?? 40) + 1.4
    case 'weighbridge':
      return 2.6
    default:
      return (def.height ?? 6) + 1.6
  }
}

export class DataDrivenOverlayController {
  private readonly viewer: Cesium.Viewer
  private readonly dataSource = new Cesium.CustomDataSource('dt-v6-data-overlay')

  private readonly storageEntities = new Map<string, Cesium.Entity[]>()
  private readonly healthEntities = new Map<string, Cesium.Entity>()
  private readonly safetyEntities = new Map<string, Cesium.Entity[]>()
  private readonly cameraDataById = new Map<string, SurveillanceCameraStateV6>()

  private readonly storageSignature = new Map<string, string>()
  private readonly healthSignature = new Map<string, string>()
  private readonly safetySignature = new Map<string, string>()

  private thresholds: OverlayRuntimeThresholds = { ...DEFAULT_OVERLAY_THRESHOLDS }
  private lastStorageItems: StorageLocationStateV6[] = []
  private lastHealthItems: DeviceHealthOverlayItemV6[] = []

  private storageVisible = false
  private healthVisible = true
  private safetyVisible = false

  constructor(viewer: Cesium.Viewer) {
    this.viewer = viewer
    viewer.dataSources.add(this.dataSource)
  }

  applyRuntimeThresholds(next: Partial<OverlayRuntimeThresholds>) {
    const updated: OverlayRuntimeThresholds = {
      siloHighLevelAlertPct:
        typeof next.siloHighLevelAlertPct === 'number' && Number.isFinite(next.siloHighLevelAlertPct)
          ? next.siloHighLevelAlertPct
          : this.thresholds.siloHighLevelAlertPct,
      siloLowLevelAlertPct:
        typeof next.siloLowLevelAlertPct === 'number' && Number.isFinite(next.siloLowLevelAlertPct)
          ? next.siloLowLevelAlertPct
          : this.thresholds.siloLowLevelAlertPct,
      healthWarningScore:
        typeof next.healthWarningScore === 'number' && Number.isFinite(next.healthWarningScore)
          ? next.healthWarningScore
          : this.thresholds.healthWarningScore,
      healthCriticalScore:
        typeof next.healthCriticalScore === 'number' && Number.isFinite(next.healthCriticalScore)
          ? next.healthCriticalScore
          : this.thresholds.healthCriticalScore,
    }
    const storageChanged =
      updated.siloHighLevelAlertPct !== this.thresholds.siloHighLevelAlertPct ||
      updated.siloLowLevelAlertPct !== this.thresholds.siloLowLevelAlertPct
    const healthChanged =
      updated.healthWarningScore !== this.thresholds.healthWarningScore ||
      updated.healthCriticalScore !== this.thresholds.healthCriticalScore
    this.thresholds = updated
    if (storageChanged && this.lastStorageItems.length > 0) {
      this.storageSignature.clear()
      this.syncStorage(this.lastStorageItems)
    }
    if (healthChanged && this.lastHealthItems.length > 0) {
      this.healthSignature.clear()
      this.syncDeviceHealth(this.lastHealthItems)
    }
  }

  getCameraById(cameraId: string): SurveillanceCameraStateV6 | null {
    return this.cameraDataById.get(cameraId) ?? null
  }

  getAllCameras(): SurveillanceCameraStateV6[] {
    return Array.from(this.cameraDataById.values())
  }

  setStorageVisible(visible: boolean) {
    if (this.storageVisible === visible) return
    this.storageVisible = visible
    for (const list of this.storageEntities.values()) {
      for (const e of list) e.show = visible
    }
    this.viewer.scene.requestRender()
  }

  setHealthVisible(visible: boolean) {
    if (this.healthVisible === visible) return
    this.healthVisible = visible
    for (const e of this.healthEntities.values()) e.show = visible
    this.viewer.scene.requestRender()
  }

  setSafetyVisible(visible: boolean) {
    if (this.safetyVisible === visible) return
    this.safetyVisible = visible
    for (const list of this.safetyEntities.values()) {
      for (const e of list) e.show = visible
    }
    this.viewer.scene.requestRender()
  }

  /** S2 (WMS): 增量同步 40 座筒仓 + 13 跨钢筋库料位覆盖层（防擦碰、防 Z-fighting） */
  syncStorage(items: StorageLocationStateV6[]) {
    this.lastStorageItems = items
    let dirty = false
    for (const item of items) {
      const pct = Math.round(item.fillRatio * 100)
      const isHighAlert = item.highLevelWarning || pct >= this.thresholds.siloHighLevelAlertPct
      const isLowAlert =
        item.locationId.startsWith('SILO-') && !isHighAlert && pct <= this.thresholds.siloLowLevelAlertPct
      const sig = `${pct}|${Math.round(item.availableTon)}|${isHighAlert ? 1 : 0}|${isLowAlert ? 1 : 0}|${this.thresholds.siloHighLevelAlertPct}|${this.thresholds.siloLowLevelAlertPct}|${item.dataSource}`
      if (this.storageSignature.get(item.locationId) === sig) continue
      this.storageSignature.set(item.locationId, sig)
      dirty = true

      const col = storageColor(item, this.thresholds)
      const badge = formatProvenanceBadge(item.dataSource).label

      if (item.locationId.startsWith('SILO-')) {
        const silo = SILO_POS_MAP.get(item.locationId)
        if (!silo) continue
        const fillH = Math.max(1.2, item.fillRatio * 23.0)
        const baseZ = 7.7
        const centerZ = baseZ + fillH / 2
        const topZ = baseZ + fillH
        let pair = this.storageEntities.get(item.locationId)
        if (!pair) {
          const shell = this.dataSource.entities.add({
            id: `S2-LEVEL-${item.locationId}`,
            show: this.storageVisible,
            position: new Cesium.ConstantPositionProperty(cadToCartesian3(silo.cadX, silo.cadY, centerZ)),
            cylinder: {
              length: fillH,
              topRadius: SILO_OVERLAY_RADII.SHELL_RADIUS_M,
              bottomRadius: SILO_OVERLAY_RADII.SHELL_RADIUS_M,
              material: col.withAlpha(0.28),
              outline: true,
              outlineColor: col.withAlpha(0.9),
              numberOfVerticalLines: 8,
            },
            properties: { parent: item.locationId, type: 'silo_level_overlay' },
          })
          const cap = this.dataSource.entities.add({
            id: `S2-CAP-${item.locationId}`,
            show: this.storageVisible,
            position: new Cesium.ConstantPositionProperty(cadToCartesian3(silo.cadX, silo.cadY, topZ + 0.32)),
            cylinder: {
              length: 0.42,
              topRadius: SILO_OVERLAY_RADII.CAP_RADIUS_M,
              bottomRadius: SILO_OVERLAY_RADII.CAP_RADIUS_M,
              material: col.withAlpha(0.84),
            },
            label: {
              text: `${item.locationCode} ${pct}%`,
              font: '700 11px Microsoft YaHei',
              fillColor: Cesium.Color.WHITE,
              outlineColor: Cesium.Color.fromCssColorString('#030B18'),
              outlineWidth: 2,
              style: Cesium.LabelStyle.FILL_AND_OUTLINE,
              backgroundColor: Cesium.Color.fromCssColorString('#06192C').withAlpha(0.82),
              showBackground: true,
              backgroundPadding: new Cesium.Cartesian2(5, 2),
              pixelOffset: new Cesium.Cartesian2(0, -10),
              distanceDisplayCondition: new Cesium.DistanceDisplayCondition(0, 320),
              disableDepthTestDistance: 95,
            },
            properties: { parent: item.locationId, type: 'silo_level_overlay' },
          })
          pair = [shell, cap]
          this.storageEntities.set(item.locationId, pair)
        } else {
          const [shell, cap] = pair
          ;(shell.position as Cesium.ConstantPositionProperty).setValue(cadToCartesian3(silo.cadX, silo.cadY, centerZ))
          if (shell.cylinder) {
            shell.cylinder.length = new Cesium.ConstantProperty(fillH)
            shell.cylinder.material = new Cesium.ColorMaterialProperty(col.withAlpha(isHighAlert ? 0.42 : isLowAlert ? 0.36 : 0.26))
            shell.cylinder.outlineColor = new Cesium.ConstantProperty(col.withAlpha(0.92))
          }
          ;(cap.position as Cesium.ConstantPositionProperty).setValue(cadToCartesian3(silo.cadX, silo.cadY, topZ + 0.32))
          if (cap.cylinder) {
            cap.cylinder.material = new Cesium.ColorMaterialProperty(col.withAlpha(0.86))
          }
          if (cap.label) {
            cap.label.text = new Cesium.ConstantProperty(
              isHighAlert
                ? `${item.locationCode} ${pct}% 高料位预警`
                : isLowAlert
                  ? `${item.locationCode} ${pct}% 低料位预警`
                  : `${item.locationCode} ${pct}%`,
            )
          }
        }
      } else if (item.locationId.startsWith('REBAR-BAY-')) {
        const bay = BAY_POS_MAP.get(item.locationId)
        if (!bay) continue
        const boxH = Math.max(0.9, item.fillRatio * 6.2)
        const bayW = Math.max(18, bay.maxX - bay.minX - 5.6)
        const bayD = 35.0
        const bayCy = 1696.0
        const baseZ = SCENE_Z_LAYERS.STOCK_ENVELOPE_BASE
        let list = this.storageEntities.get(item.locationId)
        if (!list) {
          const vol = this.dataSource.entities.add({
            id: `S2-BAY-${item.locationId}`,
            show: this.storageVisible,
            position: new Cesium.ConstantPositionProperty(cadToCartesian3(bay.cadX, bayCy, baseZ + boxH / 2)),
            box: {
              dimensions: new Cesium.Cartesian3(bayW, bayD, boxH),
              material: col.withAlpha(0.2),
              outline: true,
              outlineColor: col.withAlpha(0.9),
            },
            label: {
              text: `${String(bay.bayIndex).padStart(2, '0')}跨 ${pct}% (${Math.round(item.availableTon)}t · ${badge})`,
              font: '700 11px Microsoft YaHei',
              fillColor: Cesium.Color.WHITE,
              outlineColor: Cesium.Color.fromCssColorString('#030B18'),
              outlineWidth: 2,
              style: Cesium.LabelStyle.FILL_AND_OUTLINE,
              backgroundColor: Cesium.Color.fromCssColorString('#06192C').withAlpha(0.84),
              showBackground: true,
              backgroundPadding: new Cesium.Cartesian2(5, 2),
              pixelOffset: new Cesium.Cartesian2(0, -14),
              distanceDisplayCondition: new Cesium.DistanceDisplayCondition(0, 380),
              disableDepthTestDistance: 95,
            },
            properties: { parent: item.locationId, type: 'rebar_stock_overlay' },
          })
          list = [vol]
          this.storageEntities.set(item.locationId, list)
        } else {
          const [vol] = list
          ;(vol.position as Cesium.ConstantPositionProperty).setValue(cadToCartesian3(bay.cadX, bayCy, baseZ + boxH / 2))
          if (vol.box) {
            vol.box.dimensions = new Cesium.ConstantProperty(new Cesium.Cartesian3(bayW, bayD, boxH))
            vol.box.material = new Cesium.ColorMaterialProperty(col.withAlpha(item.highLevelWarning ? 0.34 : 0.2))
            vol.box.outlineColor = new Cesium.ConstantProperty(col.withAlpha(0.92))
          }
          if (vol.label) {
            vol.label.text = new Cesium.ConstantProperty(
              `${String(bay.bayIndex).padStart(2, '0')}跨 ${pct}% (${Math.round(item.availableTon)}t)`,
            )
          }
        }
      }
    }
    if (dirty && this.storageVisible) {
      this.viewer.scene.requestRender()
    }
  }

  /**
   * S3 (EHMS): 无穿模紧凑设备健康态势指示层
   * - 彻底移除旧版切穿铁轨/桥吊主梁/机电库屋顶/筒仓支腿的巨大地面/空中实心圆盘；
   * - 正常/待机态仅在设备安全净空顶部显示紧凑清晰的状态灯点；
   * - 故障/风险/预警态自动升级为高醒目外扩脉冲指示光柱（绝不穿模遮挡主体）。
   */
  syncDeviceHealth(items: DeviceHealthOverlayItemV6[]) {
    this.lastHealthItems = items
    let dirty = false
    for (const item of items) {
      const def = EQUIP_POS_MAP.get(item.deviceId)
      if (!def) continue
      const sev = resolveHealthSeverity(item, this.thresholds)
      const isRisk = sev === 'critical' || sev === 'risk'
      const isWarn = sev === 'attention'
      const sig = `${item.status}|${item.healthLevel}|${sev}|${item.summaryStatus ?? ''}|${item.healthScore ?? ''}|${this.thresholds.healthWarningScore}|${this.thresholds.healthCriticalScore}`
      if (this.healthSignature.get(item.deviceId) === sig) continue
      this.healthSignature.set(item.deviceId, sig)
      dirty = true

      const col = healthColor(item, this.thresholds)
      const beaconZ = computeSafeHealthBeaconZ(def)
      const riskBeaconH = def.id.startsWith('BC-MECH-') ? 1.8 : 4.2
      const riskRadius = def.type === 'gantry_crane' ? 2.6 : 1.8

      let entity = this.healthEntities.get(item.deviceId)
      if (!entity) {
        entity = this.dataSource.entities.add({
          id: `S3-HALO-${item.deviceId}`,
          show: this.healthVisible,
          position: new Cesium.ConstantPositionProperty(cadToCartesian3(def.cadX, def.cadY, isRisk ? beaconZ + riskBeaconH / 2 : beaconZ)),
          point: {
            show: !isRisk,
            pixelSize: isWarn ? 10 : 7,
            color: col.withAlpha(isWarn ? 0.96 : 0.85),
            outlineColor: Cesium.Color.fromCssColorString('#030B18'),
            outlineWidth: 1.5,
            distanceDisplayCondition: new Cesium.DistanceDisplayCondition(0, isWarn ? 780 : 480),
          },
          cylinder: isRisk
            ? {
                show: true,
                length: riskBeaconH,
                topRadius: riskRadius * 0.45,
                bottomRadius: riskRadius,
                material: col.withAlpha(0.32),
                outline: true,
                outlineColor: col.withAlpha(0.95),
                numberOfVerticalLines: 8,
              }
            : undefined,
          properties: { parent: item.deviceId, type: 'ehms_health_halo' },
        })
        this.healthEntities.set(item.deviceId, entity)
      } else {
        ;(entity.position as Cesium.ConstantPositionProperty).setValue(
          cadToCartesian3(def.cadX, def.cadY, isRisk ? beaconZ + riskBeaconH / 2 : beaconZ),
        )
        if (entity.point) {
          entity.point.show = new Cesium.ConstantProperty(!isRisk)
          entity.point.pixelSize = new Cesium.ConstantProperty(isWarn ? 10 : 7)
          entity.point.color = new Cesium.ConstantProperty(col.withAlpha(isWarn ? 0.96 : 0.85))
        }
        if (isRisk) {
          if (!entity.cylinder) {
            entity.cylinder = new Cesium.CylinderGraphics({
              show: true,
              length: riskBeaconH,
              topRadius: riskRadius * 0.45,
              bottomRadius: riskRadius,
              material: col.withAlpha(0.32),
              outline: true,
              outlineColor: col.withAlpha(0.95),
              numberOfVerticalLines: 8,
            })
          } else {
            entity.cylinder.show = new Cesium.ConstantProperty(true)
            entity.cylinder.material = new Cesium.ColorMaterialProperty(col.withAlpha(0.32))
            entity.cylinder.outlineColor = new Cesium.ConstantProperty(col.withAlpha(0.95))
          }
        } else if (entity.cylinder) {
          entity.cylinder.show = new Cesium.ConstantProperty(false)
        }
      }
    }
    if (dirty && this.healthVisible) {
      this.viewer.scene.requestRender()
    }
  }

  /** S4 (SCS): 同步 3D 电子围栏墙（底沿 Z=0.43m 高于轨顶防闪烁）与监控视场锥（Z=0.33m） */
  syncSafety(snapshot: SafetyTwinSnapshotV6) {
    let dirty = false
    for (const fence of snapshot.fences) {
      const sig = `F|${fence.status}|${fence.breachTarget ?? ''}|${fence.bufferDistanceM}|${fence.dataSource}`
      if (this.safetySignature.get(fence.fenceId) === sig) continue
      this.safetySignature.set(fence.fenceId, sig)
      dirty = true

      const col = fenceColor(fence.status)
      const ring = [...fence.polygonCad, fence.polygonCad[0]]
      const baseZ = SCENE_Z_LAYERS.FENCE_BASE
      const topZ = baseZ + (fence.heightM || 3.6)
      const positions = ring.map(([x, y]) => cadToCartesian3(x, y, baseZ))
      const topHeights = ring.map(() => topZ)
      const botHeights = ring.map(() => baseZ)
      const cx = fence.polygonCad.reduce((s, p) => s + p[0], 0) / fence.polygonCad.length
      const cy = fence.polygonCad.reduce((s, p) => s + p[1], 0) / fence.polygonCad.length
      const statusTxt =
        fence.status === 'BREACHED'
          ? `越界告警${fence.breachTarget ? ` · ${fence.breachTarget}` : ''}`
          : fence.status === 'WARN'
            ? '防撞预警'
            : fence.status === 'BYPASSED'
              ? '检修旁路'
              : '布防正常'
      const badge = formatProvenanceBadge(fence.dataSource).label

      let pair = this.safetyEntities.get(fence.fenceId)
      if (!pair) {
        const wall = this.dataSource.entities.add({
          id: `S4-WALL-${fence.fenceId}`,
          show: this.safetyVisible,
          wall: {
            positions,
            maximumHeights: topHeights,
            minimumHeights: botHeights,
            material: col.withAlpha(fence.status === 'BREACHED' ? 0.42 : 0.24),
            outline: true,
            outlineColor: col.withAlpha(0.95),
          },
          polyline: {
            positions: ring.map(([x, y]) => cadToCartesian3(x, y, topZ + 0.05)),
            width: 3,
            material: new Cesium.PolylineGlowMaterialProperty({ glowPower: 0.45, color: col }),
          },
          properties: { parent: fence.fenceId, type: 'scs_fence_wall', name: fence.name },
        })
        const tag = this.dataSource.entities.add({
          id: `S4-FENCE-TAG-${fence.fenceId}`,
          show: this.safetyVisible,
          position: new Cesium.ConstantPositionProperty(cadToCartesian3(cx, cy, topZ + 1.4)),
          label: {
            text: `${fence.name}\n${statusTxt} · 缓冲 ${fence.bufferDistanceM}m (${badge})`,
            font: '700 11px Microsoft YaHei',
            fillColor: Cesium.Color.WHITE,
            outlineColor: Cesium.Color.fromCssColorString('#030B18'),
            outlineWidth: 2,
            style: Cesium.LabelStyle.FILL_AND_OUTLINE,
            backgroundColor: col.withAlpha(0.32),
            showBackground: true,
            backgroundPadding: new Cesium.Cartesian2(6, 3),
            distanceDisplayCondition: new Cesium.DistanceDisplayCondition(0, 620),
            disableDepthTestDistance: 120,
          },
          properties: { parent: fence.fenceId, type: 'scs_fence_wall', name: fence.name },
        })
        pair = [wall, tag]
        this.safetyEntities.set(fence.fenceId, pair)
      } else {
        const [wall, tag] = pair
        if (wall.wall) {
          wall.wall.material = new Cesium.ColorMaterialProperty(col.withAlpha(fence.status === 'BREACHED' ? 0.42 : 0.2))
          wall.wall.outlineColor = new Cesium.ConstantProperty(col.withAlpha(0.95))
        }
        if (tag.label) {
          tag.label.text = new Cesium.ConstantProperty(`${fence.name}\n${statusTxt} · 缓冲 ${fence.bufferDistanceM}m (${badge})`)
        }
      }
    }

    for (const cam of snapshot.cameras) {
      this.cameraDataById.set(cam.cameraId, cam)
      const sig = `C|${cam.status}|${cam.streamUrl ?? ''}|${cam.streamProtocol ?? ''}`
      if (this.safetySignature.get(cam.cameraId) === sig) continue
      this.safetySignature.set(cam.cameraId, sig)
      dirty = true

      const isAlert = cam.status === 'ALERT'
      const col = isAlert
        ? Cesium.Color.fromCssColorString('#EF4444')
        : cam.streamUrl
          ? Cesium.Color.fromCssColorString('#10B981')
          : Cesium.Color.fromCssColorString('#38BDF8')

      const halfFov = ((cam.fovDeg || 52) / 2) * (Math.PI / 180)
      const hRad = (cam.headingDeg || 0) * (Math.PI / 180)
      const r = Math.min(70, Math.max(24, cam.rangeM || 52))
      const pLeft: [number, number] = [cam.cadX + Math.cos(hRad - halfFov) * r, cam.cadY + Math.sin(hRad - halfFov) * r]
      const pMid: [number, number] = [cam.cadX + Math.cos(hRad) * (r * 1.04), cam.cadY + Math.sin(hRad) * (r * 1.04)]
      const pRight: [number, number] = [cam.cadX + Math.cos(hRad + halfFov) * r, cam.cadY + Math.sin(hRad + halfFov) * r]

      const fovZ = SCENE_Z_LAYERS.FOV_CONE
      const fovPts = [
        cadToCartesian3(cam.cadX, cam.cadY, fovZ),
        cadToCartesian3(pLeft[0], pLeft[1], fovZ),
        cadToCartesian3(pMid[0], pMid[1], fovZ),
        cadToCartesian3(pRight[0], pRight[1], fovZ),
      ]
      const statusTag = cam.streamUrl ? `${cam.streamProtocol} 实流` : isAlert ? 'AI告警' : '待接流'

      let pair = this.safetyEntities.get(cam.cameraId)
      if (!pair) {
        const marker = this.dataSource.entities.add({
          id: `S4-CAM-${cam.cameraId}`,
          show: this.safetyVisible,
          position: new Cesium.ConstantPositionProperty(cadToCartesian3(cam.cadX, cam.cadY, cam.cadZ || 10)),
          point: {
            pixelSize: 11,
            color: col,
            outlineColor: Cesium.Color.WHITE,
            outlineWidth: 2,
          },
          label: {
            text: `${cam.cameraId} · ${statusTag}`,
            font: '700 11px Microsoft YaHei',
            fillColor: Cesium.Color.fromCssColorString('#E0F2FE'),
            outlineColor: Cesium.Color.fromCssColorString('#030B18'),
            outlineWidth: 2,
            style: Cesium.LabelStyle.FILL_AND_OUTLINE,
            backgroundColor: Cesium.Color.fromCssColorString('#082F49').withAlpha(0.88),
            showBackground: true,
            backgroundPadding: new Cesium.Cartesian2(6, 3),
            pixelOffset: new Cesium.Cartesian2(0, -16),
            distanceDisplayCondition: new Cesium.DistanceDisplayCondition(0, 680),
            disableDepthTestDistance: 120,
          },
          properties: { parent: cam.cameraId, type: 'scs_camera', name: cam.name },
        })
        const cone = this.dataSource.entities.add({
          id: `S4-FOV-${cam.cameraId}`,
          show: this.safetyVisible,
          polygon: {
            hierarchy: new Cesium.PolygonHierarchy(fovPts),
            height: fovZ,
            material: col.withAlpha(isAlert ? 0.34 : 0.2),
            outline: true,
            outlineColor: col.withAlpha(0.88),
          },
          properties: { parent: cam.cameraId, type: 'scs_camera', name: cam.name },
        })
        pair = [marker, cone]
        this.safetyEntities.set(cam.cameraId, pair)
      } else {
        const [marker, cone] = pair
        if (marker.point) marker.point.color = new Cesium.ConstantProperty(col)
        if (marker.label) marker.label.text = new Cesium.ConstantProperty(`${cam.cameraId} · ${statusTag}`)
        if (cone.polygon) {
          cone.polygon.material = new Cesium.ColorMaterialProperty(col.withAlpha(isAlert ? 0.3 : 0.16))
          cone.polygon.outlineColor = new Cesium.ConstantProperty(col.withAlpha(0.75))
        }
      }
    }

    if (dirty && this.safetyVisible) {
      this.viewer.scene.requestRender()
    }
  }

  destroy() {
    this.viewer.dataSources.remove(this.dataSource)
  }
}
