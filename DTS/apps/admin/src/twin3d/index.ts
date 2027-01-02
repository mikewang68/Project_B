import * as Cesium from 'cesium'
import { STATUS_COLORS, STATUS_NAMES, type EquipmentDef } from './constants'
import { cadToCartesian3, cadToLonLat, cartesian3ToCad } from './geo'
import { MOCK_EQUIPMENT } from './mock/mockData'
import { SITE_LAYOUT_V4 } from './siteLayoutV4'
import cadBuildingsV54 from './cadBuildingsV54.json'
import {
  buildEquipment,
  type BridgeCranePose,
  type BuiltEquipment,
  type CranePose,
  type SiloLoaderPose,
  type TipperPose,
} from './models/buildEquipment'
import { GltfModelProvider, type StaticSiteAsset } from './models/gltfModelProvider'
import { VehicleRouteAnimator, type VehiclePose } from './vehicleAnimator'
import { BLUE_FLYASH_ROUTE_POINTS, VEHICLE_ROUTES, YELLOW_STEEL_ROUTE_POINTS } from './vehicleRoutes'
import type { ProcessHighlightState } from './processTypes'
import { DataDrivenOverlayController, type OverlayRuntimeThresholds } from './dataDrivenOverlay'
import {
  SCENE_Z_LAYERS,
  SILO_OVERLAY_RADII,
  clampBridgeCranePose,
  clampGantryPose,
  clampTipperPose,
  getGantryAntiCollisionSpacing,
} from './sceneGeometryGuard'
import {
  formatPhysicalLevelText,
  formatProvenanceBadge,
  type DeviceHealthOverlayItemV6,
  type SafetyTwinSnapshotV6,
  type StorageLocationStateV6,
  type SurveillanceCameraStateV6,
} from '@/services/twinIntegrationContracts'

export interface SelectedInfo {
  id: string
  name: string
  type: string
  statusName: string
  params: Record<string, string>
}

export interface Twin3dControllerOptions {
  onSelect?: (info: SelectedInfo | null) => void
  onSelectCamera?: (camera: SurveillanceCameraStateV6) => void
  useProceduralFallback?: boolean
}

export class Twin3dController {
  private viewer: Cesium.Viewer
  private dataSource: Cesium.CustomDataSource
  private equipmentMap = new Map<string, BuiltEquipment>()
  private mockTimer: ReturnType<typeof setInterval> | null = null
  private options: Twin3dControllerOptions
  private allEquipment: EquipmentDef[]
  private readonly useProceduralFallback: boolean
  private readonly staticAssetMap = new Map<string, StaticSiteAsset>()
  private vehicleAnimator: VehicleRouteAnimator | null = null
  private gltfProvider: GltfModelProvider | null = null
  private overlayController: DataDrivenOverlayController
  private pickHandler: Cesium.ScreenSpaceEventHandler | null = null
  private gantryPositionsX: Record<string, number> = {}
  private replayExcHaloEntity: Cesium.Entity | null = null
  private replayExcBeamEntity: Cesium.Entity | null = null
  private replayExcLabelEntity: Cesium.Entity | null = null
  private suctionPoints: Array<[number, number, number]> = []
  private dustLoopPoints: Array<[number, number, number]> = []
  private beltPoints: Array<[number, number, number]> = []
  private airSlidePoints: Array<[number, number, number]> = []
  private elevBasePos = { cadX: 3851.04, southFaceY: 1543.27 }
  private hopperRefPos = { cadX: 3851.04, southY: 1523.85 }
  private latestStorageMap = new Map<string, StorageLocationStateV6>()
  private latestSafetySnapshot: SafetyTwinSnapshotV6 | null = null
  private dustPuffEntities: Cesium.Entity[] = []

  // Dynamic process visualizers (overhead suction duct, workroom belt conveyor, elevator, air-slide stream, silo spout stream, laser safety beam, electronic fences, weighbridge, active vehicle beacon & bay alerts)
  private suctionFlowEntity: Cesium.Entity | null = null
  private suctionPulseEntity: Cesium.Entity | null = null
  private dustReturnFlowEntity: Cesium.Entity | null = null
  private dustReturnPulseEntity: Cesium.Entity | null = null
  private beltFlowEntity: Cesium.Entity | null = null
  private beltPulseEntity: Cesium.Entity | null = null
  private elevFlowEntity: Cesium.Entity | null = null
  private elevPulseEntity: Cesium.Entity | null = null
  private slideFlowEntity: Cesium.Entity | null = null
  private slidePulseEntity: Cesium.Entity | null = null
  private dynamicBeamCollection: Cesium.PolylineCollection | null = null
  private spoutBeamLine: Cesium.Polyline | null = null
  private laserBeamLine: Cesium.Polyline | null = null
  private gapIndicatorEntity: Cesium.Entity | null = null
  private loadingFenceEntity: Cesium.Entity | null = null
  private underSiloFenceEntity: Cesium.Entity | null = null
  private wbInHighlightEntity: Cesium.Entity | null = null
  private wbOutHighlightEntity: Cesium.Entity | null = null
  private bayWarningEntity: Cesium.Entity | null = null
  private activeVehicleBadgeEntity: Cesium.Entity | null = null
  private siloHighlightEntity: Cesium.Entity | null = null
  private routeGuidesVisible = false
  private routeGuideEntities: Cesium.Entity[] = []
  private renderPumpRaf: number | null = null
  private renderPumpTimers: Array<ReturnType<typeof setTimeout>> = []
  private startupPumpTimer: ReturnType<typeof setTimeout> | null = null
  private startupPumpActive = false
  private lastLabelTexts = {
    gap: '',
    gapColor: '',
    fence: '',
    underFence: '',
    wbIn: '',
    wbOut: '',
    bayWarn: '',
    vehicleBadge: '',
  }
  private selectedSiloPos = { cadX: SITE_LAYOUT_V4.ash.silos[8].cadX, cadY: SITE_LAYOUT_V4.ash.silos[8].cadY }
  private processHighlight: ProcessHighlightState = {
    suctionPipeActive: false,
    dustReturnActive: false,
    beltConveyorActive: false,
    elevatorActive: false,
    airSlideActive: false,
    activeSiloId: null,
    spoutActive: false,
    spoutX: SITE_LAYOUT_V4.ash.silos[8].cadX,
    spoutY: SITE_LAYOUT_V4.ash.silos[8].cadY,
    antiCollisionActive: false,
    gapLabelPos: { cadX: 3800, cadY: 1525 },
    gapDistanceM: 28.5,
    laserFromPos: null,
    laserTargetPos: null,
    fenceActive: false,
    fencePos: { cadX: SITE_LAYOUT_V4.rebar.bays[6].cadX, cadY: SITE_LAYOUT_V4.rebar.truckLoadingY },
    fenceLabel: '',
    underSiloFenceActive: false,
    underSiloFencePos: { cadX: SITE_LAYOUT_V4.ash.silos[0].cadX, cadY: SITE_LAYOUT_V4.ash.silos[0].cadY },
    underSiloFenceText: '',
    wbInText: '',
    wbOutText: '',
    bayWarningPos: null,
    bayWarningText: '',
    activeVehicleBadge: null,
  }

  constructor(viewer: Cesium.Viewer, options: Twin3dControllerOptions = {}) {
    this.viewer = viewer
    this.options = options
    this.useProceduralFallback = options.useProceduralFallback ?? false
    this.dataSource = new Cesium.CustomDataSource('dt-twin3d-v4')
    this.allEquipment = [...MOCK_EQUIPMENT]
    viewer.dataSources.add(this.dataSource)

    if (!this.useProceduralFallback) {
      this.gltfProvider = new GltfModelProvider(this.dataSource, viewer.scene)
    }

    for (const g of [...SITE_LAYOUT_V4.rebar.gantries, ...SITE_LAYOUT_V4.ash.bulkGantries]) {
      this.gantryPositionsX[g.id] = g.cadX
    }

    this.loadAll()
    if (!this.useProceduralFallback && this.gltfProvider) {
      for (const staticAsset of this.gltfProvider.loadEnvironment()) {
        this.staticAssetMap.set(staticAsset.placement.id, staticAsset)
      }
    }
    this.overlayController = new DataDrivenOverlayController(viewer)
    this.initProcessVisualizers()
    this.startStartupDracoPump()
    this.vehicleAnimator = new VehicleRouteAnimator(
      VEHICLE_ROUTES,
      (vehicleId, pose, height) => this.setVehiclePose(vehicleId, pose, height),
      () => this.viewer.scene.requestRender(),
    )
    this.setupPickHandler()
  }

  private loadAll() {
    for (const def of this.allEquipment) {
      const built = !this.useProceduralFallback && this.gltfProvider
        ? this.gltfProvider.buildEquipment(def) ?? buildEquipment(this.dataSource, def)
        : buildEquipment(this.dataSource, def)
      this.equipmentMap.set(def.id, built)
    }
    this.viewer.scene.requestRender()
  }

  private initProcessVisualizers() {
    // V6.2 Default Active Bulk Demo Module: Module 2 Fly-Ash I (`BULK-UNLOAD-02`, `ELV-02`, `SILO-09` A05)
    const complex2 = SITE_LAYOUT_V4.ash.unloadingComplexes[1]
    const silo9 = SITE_LAYOUT_V4.ash.silos[8]
    const unloadX = complex2.tipperUnloadX ?? 3856.47
    const southY = complex2.tipperSouthY ?? 1523.85
    const hopperX = complex2.hopperCenterX ?? complex2.elevatorCadX ?? 3851.04

    // Stage 1: CAD A-A剖面 75° Forward-Downward Gravity Dump into Open Hollow Underground 42m³ Hopper
    this.hopperRefPos = { cadX: hopperX, southY }
    this.suctionPoints = [
      [unloadX - 3.05, southY, 2.35],
      [hopperX + 0.55, southY, 0.40],
      [hopperX, southY, -2.75],
    ]

    this.suctionFlowEntity = this.dataSource.entities.add({
      id: 'BULK-FLOW-SUCTION',
      show: false,
      polyline: {
        positions: this.suctionPoints.map(([x, y, z]) => cadToCartesian3(x, y, z)),
        width: 11,
        material: new Cesium.PolylineGlowMaterialProperty({
          glowPower: 0.62,
          color: Cesium.Color.fromCssColorString('#38BDF8'),
        }),
      },
    })

    this.suctionPulseEntity = this.dataSource.entities.add({
      id: 'BULK-FLOW-SUCTION-PULSE',
      show: false,
      position: new Cesium.ConstantPositionProperty(
        cadToCartesian3(this.suctionPoints[0][0], this.suctionPoints[0][1], this.suctionPoints[0][2] + 0.25),
      ),
      point: {
        pixelSize: 12,
        color: Cesium.Color.fromCssColorString('#BAE6FD'),
        outlineColor: Cesium.Color.fromCssColorString('#0284C7'),
        outlineWidth: 2,
        disableDepthTestDistance: 140,
      },
      label: {
        text: '① 75°顺轨前倾重力卸料 → 中空42m³锥斗',
        font: '700 11px Microsoft YaHei',
        fillColor: Cesium.Color.fromCssColorString('#E0F2FE'),
        outlineColor: Cesium.Color.fromCssColorString('#020A17'),
        outlineWidth: 2,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        backgroundColor: Cesium.Color.fromCssColorString('#082F49').withAlpha(0.90),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(6, 3),
        pixelOffset: new Cesium.Cartesian2(0, -18),
        disableDepthTestDistance: 140,
      },
    })

    // Stage 1B: CAD *X71 Upper White Suction Mouth (Z=6.4m) -> Cyan Pulse Baghouse -> 13° Green Screw Return into 42m³ Hopper!
    this.dustLoopPoints = [
      [hopperX - 0.55, southY, 1.35],
      [hopperX - 1.35, southY, 6.25],
      [hopperX - 8.55, southY, 6.65],
      [hopperX - 10.45, southY, 2.65],
      [hopperX - 2.15, southY, 1.18],
    ]

    this.dustReturnFlowEntity = this.dataSource.entities.add({
      id: 'BULK-FLOW-DUST-RETURN',
      show: false,
      polyline: {
        positions: this.dustLoopPoints.map(([x, y, z]) => cadToCartesian3(x, y, z)),
        width: 7,
        material: new Cesium.PolylineGlowMaterialProperty({
          glowPower: 0.50,
          color: Cesium.Color.fromCssColorString('#4ADE80'),
        }),
      },
    })

    this.dustReturnPulseEntity = this.dataSource.entities.add({
      id: 'BULK-FLOW-DUST-RETURN-PULSE',
      show: false,
      position: new Cesium.ConstantPositionProperty(
        cadToCartesian3(this.dustLoopPoints[0][0], this.dustLoopPoints[0][1], this.dustLoopPoints[0][2]),
      ),
      point: {
        pixelSize: 10,
        color: Cesium.Color.fromCssColorString('#BBF7D0'),
        outlineColor: Cesium.Color.fromCssColorString('#16A34A'),
        outlineWidth: 2,
        disableDepthTestDistance: 140,
      },
      label: {
        text: '负压收尘(白斜口罩) → 布袋除尘 → 13°螺旋返灰入斗',
        font: '700 11px Microsoft YaHei',
        fillColor: Cesium.Color.fromCssColorString('#DCFCE7'),
        outlineColor: Cesium.Color.fromCssColorString('#020A17'),
        outlineWidth: 2,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        backgroundColor: Cesium.Color.fromCssColorString('#052E16').withAlpha(0.88),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(6, 3),
        pixelOffset: new Cesium.Cartesian2(0, -16),
        disableDepthTestDistance: 140,
      },
    })

    // Stage 2: Hopper Bottom Rotary Valve -> 18.4m Open-Grating Underground Conveyor Gallery -> Rear ELV-02 Boot!
    this.beltPoints = [
      [hopperX, southY, -2.95],
      [hopperX, 1532.6, 0.18],
      [complex2.elevatorCadX, complex2.elevatorCadY - 1.5, 0.18],
    ]

    this.beltFlowEntity = this.dataSource.entities.add({
      id: 'BULK-FLOW-BELT',
      show: false,
      polyline: {
        positions: this.beltPoints.map(([x, y, z]) => cadToCartesian3(x, y, z)),
        width: 10,
        material: new Cesium.PolylineGlowMaterialProperty({
          glowPower: 0.60,
          color: Cesium.Color.fromCssColorString('#F59E0B'),
        }),
      },
    })

    this.beltPulseEntity = this.dataSource.entities.add({
      id: 'BULK-FLOW-BELT-PULSE',
      show: false,
      position: new Cesium.ConstantPositionProperty(
        cadToCartesian3(this.beltPoints[0][0], this.beltPoints[0][1], 0.45),
      ),
      point: {
        pixelSize: 13,
        color: Cesium.Color.fromCssColorString('#FDE047'),
        outlineColor: Cesium.Color.fromCssColorString('#EA580C'),
        outlineWidth: 2,
        disableDepthTestDistance: 140,
      },
      label: {
        text: '② 斗底给料阀 → 18.4m地下通廊直连后方 ELV-02 底坑',
        font: '700 11px Microsoft YaHei',
        fillColor: Cesium.Color.fromCssColorString('#FEF08A'),
        outlineColor: Cesium.Color.fromCssColorString('#020A17'),
        outlineWidth: 2,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        backgroundColor: Cesium.Color.fromCssColorString('#422006').withAlpha(0.90),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(6, 3),
        pixelOffset: new Cesium.Cartesian2(0, -18),
        disableDepthTestDistance: 140,
      },
    })

    // Stage 3: Rear ELV-02 Exterior-Visible Vertical Lift (0.6m -> +40.51m, placed on South exterior face so casing never occludes!)
    const elevSouthFaceY = complex2.elevatorCadY - 1.78
    this.elevBasePos = { cadX: complex2.elevatorCadX, southFaceY: elevSouthFaceY }
    this.elevFlowEntity = this.dataSource.entities.add({
      id: 'BULK-FLOW-ELEVATOR',
      show: false,
      polyline: {
        positions: [
          cadToCartesian3(complex2.elevatorCadX, elevSouthFaceY, 0.55),
          cadToCartesian3(complex2.elevatorCadX, elevSouthFaceY, 40.55),
        ],
        width: 10,
        material: new Cesium.PolylineGlowMaterialProperty({
          glowPower: 0.58,
          color: Cesium.Color.fromCssColorString('#34D399'),
        }),
      },
    })

    this.elevPulseEntity = this.dataSource.entities.add({
      id: 'BULK-FLOW-ELEVATOR-PULSE',
      show: false,
      position: new Cesium.ConstantPositionProperty(
        cadToCartesian3(complex2.elevatorCadX, elevSouthFaceY - 0.15, 0.8),
      ),
      point: {
        pixelSize: 13,
        color: Cesium.Color.fromCssColorString('#A7F3D0'),
        outlineColor: Cesium.Color.fromCssColorString('#059669'),
        outlineWidth: 2,
        disableDepthTestDistance: 140,
      },
      label: {
        text: '③ ELV-02 斗提机垂直提升中 (180t/h → +40.51m)',
        font: '700 11px Microsoft YaHei',
        fillColor: Cesium.Color.fromCssColorString('#D1FAE5'),
        outlineColor: Cesium.Color.fromCssColorString('#020A17'),
        outlineWidth: 2,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        backgroundColor: Cesium.Color.fromCssColorString('#064E3B').withAlpha(0.90),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(6, 3),
        pixelOffset: new Cesium.Cartesian2(0, -18),
        disableDepthTestDistance: 140,
      },
    })

    // Stage 4: Rooftop Dual-Rule 7.0° Sloped Air Slide (+0.52m above trough cap so 100% unobstructed!) into SILO-09!
    this.airSlidePoints = [
      [complex2.elevatorCadX, complex2.elevatorCadY, 41.02],
      [complex2.elevatorCadX, 1554.05, 39.95],
      [silo9.cadX, 1554.05, 35.65],
      [silo9.cadX, silo9.cadY, 33.92],
    ]

    this.slideFlowEntity = this.dataSource.entities.add({
      id: 'BULK-FLOW-AIRSLIDE',
      show: false,
      polyline: {
        positions: this.airSlidePoints.map(([x, y, z]) => cadToCartesian3(x, y, z)),
        width: 10,
        material: new Cesium.PolylineGlowMaterialProperty({
          glowPower: 0.58,
          color: Cesium.Color.fromCssColorString('#00E5FF'),
        }),
      },
    })

    this.slidePulseEntity = this.dataSource.entities.add({
      id: 'BULK-FLOW-AIRSLIDE-PULSE',
      show: false,
      position: new Cesium.ConstantPositionProperty(
        cadToCartesian3(this.airSlidePoints[0][0], this.airSlidePoints[0][1], this.airSlidePoints[0][2] + 0.15),
      ),
      point: {
        pixelSize: 13,
        color: Cesium.Color.fromCssColorString('#CFFAFE'),
        outlineColor: Cesium.Color.fromCssColorString('#0284C7'),
        outlineWidth: 2,
        disableDepthTestDistance: 140,
      },
      label: {
        text: '④ 7.0°空气斜槽流化输灰 → SILO-09 涨库 (+35t)',
        font: '700 11px Microsoft YaHei',
        fillColor: Cesium.Color.fromCssColorString('#E0F2FE'),
        outlineColor: Cesium.Color.fromCssColorString('#020A17'),
        outlineWidth: 2,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        backgroundColor: Cesium.Color.fromCssColorString('#0C4A6E').withAlpha(0.92),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(6, 3),
        pixelOffset: new Cesium.Cartesian2(0, -18),
        disableDepthTestDistance: 140,
      },
    })

    // CAD Yellow (Steel) & Blue (Fly-Ash) One-Way Truck Loop Ground Guide Lines — 严格 Z 分层防共面 Z-fighting
    const yellowGuide = this.dataSource.entities.add({
      id: 'ROUTE-GUIDE-YELLOW-STEEL',
      show: this.routeGuidesVisible,
      polyline: {
        positions: YELLOW_STEEL_ROUTE_POINTS.map(([x, y]) => cadToCartesian3(x, y, SCENE_Z_LAYERS.ROUTE_GUIDE_YELLOW)),
        width: 3.6,
        material: new Cesium.PolylineDashMaterialProperty({
          color: Cesium.Color.fromCssColorString('#FACC15').withAlpha(0.78),
          dashLength: 20,
        }),
      },
      properties: { parent: 'ENV-SITE-SHELL-01', type: 'route_guide', name: '黄色钢材联吊汽车单向流线' },
    })
    const blueGuide = this.dataSource.entities.add({
      id: 'ROUTE-GUIDE-BLUE-ASH',
      show: this.routeGuidesVisible,
      polyline: {
        positions: BLUE_FLYASH_ROUTE_POINTS.map(([x, y]) => cadToCartesian3(x, y, SCENE_Z_LAYERS.ROUTE_GUIDE_BLUE)),
        width: 3.6,
        material: new Cesium.PolylineDashMaterialProperty({
          color: Cesium.Color.fromCssColorString('#38BDF8').withAlpha(0.82),
          dashLength: 20,
        }),
      },
      properties: { parent: 'ENV-SITE-SHELL-01', type: 'route_guide', name: '蓝色粉煤灰散装罐车单向流线' },
    })
    this.routeGuideEntities = [yellowGuide, blueGuide]

    // 2. Native PolylineCollection for High-Frequency Dynamic Beams (Spout Stream + SCS Anti-Collision Laser)
    // 使用原生 PolylineCollection 替代 Entity Polyline，彻底杜绝每帧重建 CustomDataSource 静态批次导致的卡顿
    const beams = this.viewer.scene.primitives.add(new Cesium.PolylineCollection()) as Cesium.PolylineCollection
    this.dynamicBeamCollection = beams
    this.spoutBeamLine = beams.add({
      show: false,
      positions: [
        cadToCartesian3(this.processHighlight.spoutX, this.processHighlight.spoutY, 5.1),
        cadToCartesian3(this.processHighlight.spoutX, this.processHighlight.spoutY, 3.65),
      ],
      width: 12,
      material: Cesium.Material.fromType('PolylineGlow', {
        glowPower: 0.65,
        color: Cesium.Color.fromCssColorString('#F5B84C'),
      }),
    })
    this.laserBeamLine = beams.add({
      show: false,
      positions: [
        cadToCartesian3(3751.7, 1648.0, 12.0),
        cadToCartesian3(3751.7, 1694.0, 12.0),
      ],
      width: 7,
      material: Cesium.Material.fromType('PolylineGlow', {
        glowPower: 0.65,
        color: Cesium.Color.fromCssColorString('#34D399'),
      }),
    })

    // 2b. V6 Lightweight Animated Bulk Powder / Dust Suppression Mist Puffs (Point sprites — 0 static geometry batch rebuilds)
    for (let i = 0; i < 4; i++) {
      const puff = this.dataSource.entities.add({
        id: `BULK-DUST-PUFF-${i}`,
        show: false,
        position: new Cesium.ConstantPositionProperty(cadToCartesian3(hopperX + 0.4, southY, 1.5)),
        point: {
          pixelSize: 16,
          color: Cesium.Color.fromCssColorString('#E2E8F0').withAlpha(0.42),
          outlineColor: Cesium.Color.fromCssColorString('#CBD5E1').withAlpha(0.25),
          outlineWidth: 2,
          disableDepthTestDistance: 120,
        },
      })
      this.dustPuffEntities.push(puff)
    }

    // 3. Anti-Collision Safety Distance Indicator (SCS Interlock)
    this.gapIndicatorEntity = this.dataSource.entities.add({
      id: 'SCS-SAFETY-GAP-BADGE',
      show: false,
      position: new Cesium.ConstantPositionProperty(
        cadToCartesian3(this.processHighlight.gapLabelPos.cadX, this.processHighlight.gapLabelPos.cadY, 21.0),
      ),
      label: {
        text: '防碰撞测距 28.5 m (安全)',
        font: '600 12px Microsoft YaHei',
        fillColor: Cesium.Color.fromCssColorString('#34D399'),
        outlineColor: Cesium.Color.fromCssColorString('#020A17'),
        outlineWidth: 2,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        backgroundColor: Cesium.Color.fromCssColorString('#051424').withAlpha(0.88),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(8, 4),
        verticalOrigin: Cesium.VerticalOrigin.BOTTOM,
        disableDepthTestDistance: 160,
      },
    })

    // 3c. Loading Bay Electronic Fence Perimeter (ConstantPositionProperty)
    this.loadingFenceEntity = this.dataSource.entities.add({
      id: 'SCS-LOADING-FENCE',
      show: false,
      position: new Cesium.ConstantPositionProperty(
        cadToCartesian3(this.processHighlight.fencePos.cadX, this.processHighlight.fencePos.cadY, 1.85),
      ),
      box: {
        dimensions: new Cesium.Cartesian3(19.0, 6.2, 2.8),
        material: new Cesium.ColorMaterialProperty(Cesium.Color.fromCssColorString('#00E5FF').withAlpha(0.14)),
        outline: true,
        outlineColor: new Cesium.ConstantProperty(Cesium.Color.fromCssColorString('#38BDF8')),
      },
      label: {
        text: '装车电子围栏闭锁 · 司机离车确认',
        font: '700 12px Microsoft YaHei',
        fillColor: Cesium.Color.fromCssColorString('#FDE68A'),
        outlineColor: Cesium.Color.fromCssColorString('#020A17'),
        outlineWidth: 2,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        backgroundColor: Cesium.Color.fromCssColorString('#051424').withAlpha(0.9),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(8, 4),
        verticalOrigin: Cesium.VerticalOrigin.BOTTOM,
        pixelOffset: new Cesium.Cartesian2(0, -36),
        disableDepthTestDistance: 160,
      },
    })

    // 3d. Under-Silo Electronic Fence & Grounding Indicator
    this.underSiloFenceEntity = this.dataSource.entities.add({
      id: 'SILO-UNDER-FENCE',
      show: false,
      position: new Cesium.ConstantPositionProperty(
        cadToCartesian3(this.processHighlight.underSiloFencePos.cadX, this.processHighlight.underSiloFencePos.cadY, 1.9),
      ),
      box: {
        dimensions: new Cesium.Cartesian3(17.5, 5.2, 3.2),
        material: new Cesium.ColorMaterialProperty(Cesium.Color.fromCssColorString('#10B981').withAlpha(0.16)),
        outline: true,
        outlineColor: Cesium.Color.fromCssColorString('#34D399'),
      },
      label: {
        text: '库底电子围栏闭锁 · 静电接地 < 4Ω',
        font: '700 12px Microsoft YaHei',
        fillColor: Cesium.Color.fromCssColorString('#6EE7B7'),
        outlineColor: Cesium.Color.fromCssColorString('#020A17'),
        outlineWidth: 2,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        backgroundColor: Cesium.Color.fromCssColorString('#051424').withAlpha(0.92),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(8, 4),
        verticalOrigin: Cesium.VerticalOrigin.BOTTOM,
        pixelOffset: new Cesium.Cartesian2(0, -42),
        disableDepthTestDistance: 160,
      },
    })

    // 3e. Weighbridge Scale Highlights (WB-TRUCK-02 Inbound & WB-TRUCK-01 Outbound, aligned to real CAD angles)
    const wbOut = SITE_LAYOUT_V4.weighbridges[0]
    const wbIn = SITE_LAYOUT_V4.weighbridges[1]
    const wbInPos = cadToCartesian3(wbIn.cadX, wbIn.cadY, 0.72)
    const wbOutPos = cadToCartesian3(wbOut.cadX, wbOut.cadY, 0.72)
    this.wbInHighlightEntity = this.dataSource.entities.add({
      id: 'WB-IN-HIGHLIGHT',
      show: false,
      position: wbInPos,
      orientation: Cesium.Transforms.headingPitchRollQuaternion(
        wbInPos,
        new Cesium.HeadingPitchRoll(Cesium.Math.toRadians(-(wbIn.angleDeg ?? 0)), 0, 0),
      ),
      box: {
        dimensions: new Cesium.Cartesian3(wbIn.lengthM ?? 20.0, (wbIn.widthM ?? 5.0) + 0.8, 1.5),
        material: new Cesium.ColorMaterialProperty(Cesium.Color.fromCssColorString('#00E5FF').withAlpha(0.24)),
        outline: true,
        outlineColor: Cesium.Color.fromCssColorString('#38BDF8'),
      },
      label: {
        text: 'WB-TRUCK-02 初磅过磅中',
        font: '700 13px Microsoft YaHei',
        fillColor: Cesium.Color.fromCssColorString('#7DD3FC'),
        outlineColor: Cesium.Color.fromCssColorString('#020A17'),
        outlineWidth: 2,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        backgroundColor: Cesium.Color.fromCssColorString('#051424').withAlpha(0.92),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(10, 5),
        verticalOrigin: Cesium.VerticalOrigin.BOTTOM,
        pixelOffset: new Cesium.Cartesian2(0, -86),
        disableDepthTestDistance: Number.POSITIVE_INFINITY,
      },
    })

    this.wbOutHighlightEntity = this.dataSource.entities.add({
      id: 'WB-OUT-HIGHLIGHT',
      show: false,
      position: wbOutPos,
      orientation: Cesium.Transforms.headingPitchRollQuaternion(
        wbOutPos,
        new Cesium.HeadingPitchRoll(Cesium.Math.toRadians(-(wbOut.angleDeg ?? 0)), 0, 0),
      ),
      box: {
        dimensions: new Cesium.Cartesian3(wbOut.lengthM ?? 20.0, (wbOut.widthM ?? 5.0) + 0.8, 1.5),
        material: new Cesium.ColorMaterialProperty(Cesium.Color.fromCssColorString('#10B981').withAlpha(0.26)),
        outline: true,
        outlineColor: Cesium.Color.fromCssColorString('#34D399'),
      },
      label: {
        text: 'WB-TRUCK-01 复磅计量中',
        font: '700 13px Microsoft YaHei',
        fillColor: Cesium.Color.fromCssColorString('#6EE7B7'),
        outlineColor: Cesium.Color.fromCssColorString('#020A17'),
        outlineWidth: 2,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        backgroundColor: Cesium.Color.fromCssColorString('#051424').withAlpha(0.92),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(10, 5),
        verticalOrigin: Cesium.VerticalOrigin.BOTTOM,
        pixelOffset: new Cesium.Cartesian2(0, -86),
        disableDepthTestDistance: Number.POSITIVE_INFINITY,
      },
    })

    // 3f. Active Rebar Bay High-Inventory Warning Volume (ConstantPositionProperty)
    this.bayWarningEntity = this.dataSource.entities.add({
      id: 'REBAR-BAY-WARNING',
      show: false,
      position: new Cesium.ConstantPositionProperty(
        cadToCartesian3(SITE_LAYOUT_V4.rebar.bays[6].cadX, SITE_LAYOUT_V4.rebar.bays[6].cadY, 5.1),
      ),
      box: {
        dimensions: new Cesium.Cartesian3(27.0, 50.0, 9.2),
        material: new Cesium.ColorMaterialProperty(Cesium.Color.fromCssColorString('#EF4444').withAlpha(0.18)),
        outline: true,
        outlineColor: Cesium.Color.fromCssColorString('#FCA5A5'),
      },
      label: {
        text: '库位高库存预警 (≥80%)',
        font: '700 13px Microsoft YaHei',
        fillColor: Cesium.Color.fromCssColorString('#FECACA'),
        outlineColor: Cesium.Color.fromCssColorString('#240505'),
        outlineWidth: 2,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        backgroundColor: Cesium.Color.fromCssColorString('#450A0A').withAlpha(0.92),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(10, 5),
        verticalOrigin: Cesium.VerticalOrigin.BOTTOM,
        pixelOffset: new Cesium.Cartesian2(58, 36),
        disableDepthTestDistance: 160,
      },
    })

    // 3f-2. Floating Active Vehicle Tracker Badge (ConstantPositionProperty)
    this.activeVehicleBadgeEntity = this.dataSource.entities.add({
      id: 'ACTIVE-VEHICLE-BADGE',
      show: false,
      position: new Cesium.ConstantPositionProperty(
        cadToCartesian3(SITE_LAYOUT_V4.siteShellCenter.cadX, 1616.5, 6.0),
      ),
      point: {
        pixelSize: 11,
        color: Cesium.Color.fromCssColorString('#38BDF8'),
        outlineColor: Cesium.Color.fromCssColorString('#FDE047'),
        outlineWidth: 3,
        disableDepthTestDistance: 160,
      },
      label: {
        text: '聚焦跟拍车辆',
        font: '700 13px Microsoft YaHei',
        fillColor: Cesium.Color.fromCssColorString('#F8FAFC'),
        outlineColor: Cesium.Color.fromCssColorString('#020A17'),
        outlineWidth: 2,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        backgroundColor: Cesium.Color.fromCssColorString('#0B3B5E').withAlpha(0.92),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(10, 5),
        verticalOrigin: Cesium.VerticalOrigin.BOTTOM,
        pixelOffset: new Cesium.Cartesian2(0, -18),
        disableDepthTestDistance: 160,
      },
    })

    // 3g. Pre-warm Cesium SDF Glyph TextureAtlas at startup so dynamic process labels never drop glyphs on Frame 1 under requestRenderMode
    const prewarmGlyphChars = [
      ...new Set(
        '0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ·./:-%<>Ω✓…()（），,+→①②③④⑤# ' +
          '防碰撞测距安全预警减速联锁停机装车电子围栏闭锁司机离车确认门吊慢速落钩库底静电接地对位检测中空漏斗直连百叶涨提' +
          '伸缩散装头下落密封定量停料溜管回升复位完成初磅皮重过磅罐车满车复磅计量净重净装高库存余量待机运行吊具下吨' +
          '皮带输送机输灰中斗式提升机并列翻料前轨回轨空箱吊离翻回震动清仓广角跟拍缓速磁吸桥吊精细装车一端直出' +
          '电磁吸盘激合锁定抓钢材垛库位跨汽车鞍座东门缓落释抬退让停稳毛核验防摇稳钩归备准发运载货罐交接区移入自绑定' +
          '顶部负压抽灰送入后方工作室西出绕圈专用空位露天板车平行东西轨聚焦斜道主干环道离场平板车' +
          '顺倾重力地下锥底坑封闭走廊槽螺旋袋脉冲返灰东风双司机室一两箱掉头横向倒逆蓝绿黄红框项粉煤水' +
          '采集除尘收卸阀关趋纯心平穿驶往北服通放行沿向端等待轨位架垂直提横避让建压抬头竖立掀开插销微缝排气' +
          '抱臂蓝爪早严禁波纹旋风料斗接力退回平车单闭完毕复原重型满载前往一外弯' +
          '变电所沉淀池给水场坪堆放维修箱加工司机之家轮胎起重公共卫生间机电停车货运综合楼单身宿舍污水处汽车衡制卫雨棚规划缓建' +
          '最高净空让外伸横梁月台缓缓稳脱钩先升切室接顺越垛推拉远筒务路支重出厂验通过' +
          '剖视越界布防实流待接测兜底隔离钢卷机车巡游监控摄像告警旁检修实',
      ),
    ].join('')
    const prewarmPos = cadToCartesian3(SITE_LAYOUT_V4.siteShellCenter.cadX, 1625, 2.0)
    for (const weight of ['700', '600'] as const) {
      this.dataSource.entities.add({
        id: `PREWARM-GLYPHS-${weight}`,
        show: true,
        position: prewarmPos,
        label: {
          text: prewarmGlyphChars,
          font: `${weight} 12px Microsoft YaHei`,
          fillColor: new Cesium.Color(1, 1, 1, 0.004),
          style: Cesium.LabelStyle.FILL,
          showBackground: false,
          scale: 0.01,
          verticalOrigin: Cesium.VerticalOrigin.BOTTOM,
          disableDepthTestDistance: Number.POSITIVE_INFINITY,
        },
      })
    }
    this.scheduleRenderPump()

    // 4. Individual Silo Selection Highlight Ring (ConstantPositionProperty + 精准防擦碰半径 6.55m)
    this.siloHighlightEntity = this.dataSource.entities.add({
      id: 'SILO-SELECT-HIGHLIGHT',
      show: false,
      position: new Cesium.ConstantPositionProperty(
        cadToCartesian3(this.selectedSiloPos.cadX, this.selectedSiloPos.cadY, 17.5),
      ),
      cylinder: {
        length: 33.5,
        topRadius: SILO_OVERLAY_RADII.SELECT_RING_RADIUS_M,
        bottomRadius: SILO_OVERLAY_RADII.SELECT_RING_RADIUS_M,
        material: new Cesium.ColorMaterialProperty(Cesium.Color.fromCssColorString('#00E5FF').withAlpha(0.18)),
        outline: true,
        outlineColor: Cesium.Color.fromCssColorString('#00E5FF'),
        numberOfVerticalLines: 16,
      },
    })

    // 5. TaskID 回放异常无穿模 3D 高亮套件（顶部外扩光环 + 垂直引导光柱 + 醒目浮标，绝不穿插主体）
    const initExcPos = cadToCartesian3(SITE_LAYOUT_V4.rebar.gantries[1].cadX, SITE_LAYOUT_V4.rebar.gantries[1].cadY, 27.0)
    this.replayExcHaloEntity = this.dataSource.entities.add({
      id: 'REPLAY-EXC-HALO',
      show: false,
      position: new Cesium.ConstantPositionProperty(initExcPos),
      cylinder: {
        length: 1.6,
        topRadius: 5.5,
        bottomRadius: 5.5,
        material: new Cesium.ColorMaterialProperty(Cesium.Color.fromCssColorString('#EF4444').withAlpha(0.28)),
        outline: true,
        outlineColor: Cesium.Color.fromCssColorString('#FCA5A5'),
        numberOfVerticalLines: 12,
      },
    })
    this.replayExcBeamEntity = this.dataSource.entities.add({
      id: 'REPLAY-EXC-BEAM',
      show: false,
      polyline: {
        positions: new Cesium.ConstantProperty([initExcPos, initExcPos]),
        width: 4,
        material: new Cesium.PolylineGlowMaterialProperty({
          glowPower: 0.65,
          color: Cesium.Color.fromCssColorString('#EF4444'),
        }),
      },
    })
    this.replayExcLabelEntity = this.dataSource.entities.add({
      id: 'REPLAY-EXC-LABEL',
      show: false,
      position: new Cesium.ConstantPositionProperty(initExcPos),
      point: {
        pixelSize: 13,
        color: Cesium.Color.fromCssColorString('#EF4444'),
        outlineColor: Cesium.Color.fromCssColorString('#FEE2E2'),
        outlineWidth: 2.5,
        disableDepthTestDistance: Number.POSITIVE_INFINITY,
      },
      label: {
        text: '🚨 回放异常节点',
        font: '700 13px Microsoft YaHei',
        fillColor: Cesium.Color.fromCssColorString('#FEE2E2'),
        outlineColor: Cesium.Color.fromCssColorString('#450A0A'),
        outlineWidth: 2.5,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        backgroundColor: Cesium.Color.fromCssColorString('#991B1B').withAlpha(0.94),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(10, 5),
        verticalOrigin: Cesium.VerticalOrigin.BOTTOM,
        pixelOffset: new Cesium.Cartesian2(0, -18),
        disableDepthTestDistance: Number.POSITIVE_INFINITY,
      },
    })
  }

  private setupPickHandler() {
    this.pickHandler?.destroy()
    const handler = new Cesium.ScreenSpaceEventHandler(this.viewer.scene.canvas)
    this.pickHandler = handler
    handler.setInputAction((click: { position: Cesium.Cartesian2 }) => {
      const picked = this.viewer.scene.pick(click.position)
      const position = this.viewer.scene.pickPosition(click.position) ?? this.viewer.camera.pickEllipsoid(click.position)

      if (Cesium.defined(picked) && picked.id) {
        const entity = picked.id as Cesium.Entity
        const id = this.resolveRootId(entity)
        const entType = entity.properties?.type?.getValue?.()
        if (entType === 'scs_camera') {
          const cam = this.overlayController.getCameraById(id)
          if (cam) {
            this.options.onSelectCamera?.(cam)
            return
          }
        }
        if (entType === 'silo_level_overlay' && id.startsWith('SILO-')) {
          this.selectSilo(id)
          return
        }
        if (entType === 'rebar_stock_overlay' && id.startsWith('REBAR-BAY-')) {
          this.selectRebarBay(id)
          return
        }
        if (entType === 'scs_fence_wall') {
          const fence = this.latestSafetySnapshot?.fences.find((f) => f.fenceId === id)
          if (fence) {
            const badge = formatProvenanceBadge(fence.dataSource).label
            this.options.onSelect?.({
              id: fence.fenceId,
              name: fence.name,
              type: 'scs_fence',
              statusName: fence.status === 'BREACHED' ? '越界告警' : fence.status === 'WARN' ? '防撞预警' : '电子围栏布防中',
              params: {
                数据溯源: `${badge} (${fence.dataSource})`,
                缓冲安全距: `${fence.bufferDistanceM} m`,
                围栏状态: fence.status,
                触发对象: fence.breachTarget || '无异常闯入',
                更新时间: fence.updatedAt,
              },
            })
            return
          }
        }
        if (this.equipmentMap.has(id)) {
          this.selectEquipment(id)
          return
        }
        if (this.selectSiteBuildingById(id)) {
          return
        }
        // When clicking baked environment meshes, resolve individual 3000T Silos (SILO-01..40), Indoor Steel Bays (REBAR-BAY-01..13) or CAD Site Buildings
        if (id === 'ENV-ASH-LINE-01' || id === 'ENV-REBAR-LINE-01' || id === 'ENV-SITE-SHELL-01') {
          if (position) {
            const { cadX, cadY } = cartesian3ToCad(position)
            const siloId = this.findClickedSilo(cadX, cadY)
            if (siloId) {
              this.selectSilo(siloId)
              return
            }
            const bayId = this.findClickedRebarBay(cadX, cadY)
            if (bayId) {
              this.selectRebarBay(bayId)
              return
            }
          }
          const rayBldgId = this.findClickedSiteBuildingByRay(click.position)
          if (rayBldgId && this.selectSiteBuildingById(rayBldgId)) {
            return
          }
          if (position) {
            const { cadX, cadY } = cartesian3ToCad(position)
            const bldgId = this.findClickedSiteBuilding(cadX, cadY)
            if (bldgId && this.selectSiteBuildingById(bldgId)) {
              return
            }
          }
        }
        if (this.staticAssetMap.has(id)) {
          this.selectStaticAsset(id)
          return
        }
      }
      if (position) {
        const { cadX, cadY } = cartesian3ToCad(position)
        const siloId = this.findClickedSilo(cadX, cadY)
        if (siloId) {
          this.selectSilo(siloId)
          return
        }
      }
      const nearbyId = position ? this.findNearbyEquipment(position, 28) : null
      if (nearbyId) this.selectEquipment(nearbyId)
      else this.clearSelection()
    }, Cesium.ScreenSpaceEventType.LEFT_CLICK)
  }

  private findClickedSilo(cadX: number, cadY: number): string | null {
    let bestId: string | null = null
    let bestDist = 7.9
    for (const silo of SITE_LAYOUT_V4.ash.silos) {
      const dist = Math.hypot(cadX - silo.cadX, cadY - silo.cadY)
      if (dist <= bestDist) {
        bestDist = dist
        bestId = silo.id
      }
    }
    return bestId
  }

  private findClickedRebarBay(cadX: number, cadY: number): string | null {
    const wh = SITE_LAYOUT_V4.rebar.warehouse
    if (cadY < wh.minY || cadY > wh.maxY || cadX < wh.minX || cadX > wh.maxX) return null
    for (const bay of SITE_LAYOUT_V4.rebar.bays) {
      if (cadX >= bay.minX && cadX <= bay.maxX) return bay.id
    }
    return null
  }

  private findClickedSiteBuildingByRay(screenPos: Cesium.Cartesian2): string | null {
    const ray = this.viewer.camera.getPickRay(screenPos)
    if (!ray) return null
    const p0 = cartesian3ToCad(ray.origin)
    const p1 = cartesian3ToCad(
      Cesium.Cartesian3.add(
        ray.origin,
        Cesium.Cartesian3.multiplyByScalar(ray.direction, 100, new Cesium.Cartesian3()),
        new Cesium.Cartesian3(),
      ),
    )
    const ox = p0.cadX
    const oy = p0.cadY
    const oz = p0.height
    const dx = (p1.cadX - ox) / 100
    const dy = (p1.cadY - oy) / 100
    const dz = (p1.height - oz) / 100

    const buildings = (cadBuildingsV54.buildings ?? []) as Array<{
      id: string
      heightM: number
      bounds: number[]
    }>
    let bestId: string | null = null
    let bestT = Number.POSITIVE_INFINITY
    for (const b of buildings) {
      const [x0, y0, x1, y1] = b.bounds
      const z0 = -0.5
      const z1 = Math.max(2.5, (b.heightM ?? 5.0) + 1.2)
      let tmin = 0
      let tmax = Number.POSITIVE_INFINITY
      const axes: Array<[number, number, number, number]> = [
        [ox, dx, x0 - 1.5, x1 + 1.5],
        [oy, dy, y0 - 1.5, y1 + 1.5],
        [oz, dz, z0, z1],
      ]
      let hit = true
      for (const [o, d, bmin, bmax] of axes) {
        if (Math.abs(d) < 1e-8) {
          if (o < bmin || o > bmax) {
            hit = false
            break
          }
        } else {
          let t1 = (bmin - o) / d
          let t2 = (bmax - o) / d
          if (t1 > t2) [t1, t2] = [t2, t1]
          tmin = Math.max(tmin, t1)
          tmax = Math.min(tmax, t2)
          if (tmin > tmax) {
            hit = false
            break
          }
        }
      }
      if (hit && tmin < bestT) {
        bestT = tmin
        bestId = b.id
      }
    }
    return bestId
  }

  private findClickedSiteBuilding(cadX: number, cadY: number): string | null {
    const buildings = (cadBuildingsV54.buildings ?? []) as Array<{
      id: string
      bounds: number[]
    }>
    let bestId: string | null = null
    let bestArea = Number.POSITIVE_INFINITY
    for (const b of buildings) {
      const [x0, y0, x1, y1] = b.bounds
      if (cadX >= x0 - 2 && cadX <= x1 + 2 && cadY >= y0 - 2 && cadY <= y1 + 2) {
        const area = (x1 - x0) * (y1 - y0)
        if (area < bestArea) {
          bestArea = area
          bestId = b.id
        }
      }
    }
    return bestId
  }

  private selectSiteBuildingById(rawId: string): boolean {
    const cleanId = rawId.replace(/^BLDG-LABEL-/, '')
    const buildings = (cadBuildingsV54.buildings ?? []) as Array<{
      id: string
      name: string
      category: string
      state: string
      heightM: number
      cadX: number
      cadY: number
      bounds: number[]
      notes: string
    }>
    const b = buildings.find((item) => item.id === cleanId)
    if (!b) return false
    if (this.siloHighlightEntity) this.siloHighlightEntity.show = false
    const w = (b.bounds[2] - b.bounds[0]).toFixed(1)
    const d = (b.bounds[3] - b.bounds[1]).toFixed(1)
    this.options.onSelect?.({
      id: b.id,
      name: b.name,
      type: b.category,
      statusName: b.state === 'planned' ? '规划缓建' : '规划建构筑物',
      params: {
        坐标基准: 'B项目场站平面图.dwg CGCS2000',
        平面尺寸: `${w} m × ${d} m（建筑高约 ${b.heightM.toFixed(1)} m）`,
        CAD中心: `(${b.cadX.toFixed(1)}, ${b.cadY.toFixed(1)})`,
        功能说明: b.notes,
      },
    })
    this.viewer.scene.requestRender()
    return true
  }

  private findNearbyEquipment(position: Cesium.Cartesian3, thresholdM = 40): string | null {
    let bestId: string | null = null
    let bestDistance = thresholdM
    for (const def of this.allEquipment) {
      const center = cadToCartesian3(def.cadX, def.cadY, (def.height ?? 10) / 2)
      const distance = Cesium.Cartesian3.distance(position, center)
      if (distance < bestDistance) {
        bestDistance = distance
        bestId = def.id
      }
    }
    return bestId
  }

  private resolveRootId(entity: Cesium.Entity | undefined): string {
    const raw = entity?.id ?? ''
    if (this.equipmentMap.has(raw) || this.staticAssetMap.has(raw)) return raw
    const propParent = entity?.properties?.parent?.getValue?.()
    if (typeof propParent === 'string' && propParent.length > 0) return propParent
    return raw
  }

  selectEquipment(id: string): SelectedInfo | null {
    if (id.startsWith('SILO-')) return this.selectSilo(id)
    if (id.startsWith('REBAR-BAY-')) return this.selectRebarBay(id)
    const built = this.equipmentMap.get(id)
    if (!built) return null
    if (this.siloHighlightEntity) this.siloHighlightEntity.show = false
    const info: SelectedInfo = {
      id: built.def.id,
      name: built.def.name,
      type: built.def.type,
      statusName: STATUS_NAMES[built.def.status] ?? built.def.status,
      params: { ...built.def.params },
    }
    this.options.onSelect?.(info)
    this.viewer.scene.requestRender()
    return info
  }

  selectSilo(siloId: string): SelectedInfo | null {
    const silo = SITE_LAYOUT_V4.ash.silos.find((s) => s.id === siloId)
    if (!silo) return null
    this.selectedSiloPos = { cadX: silo.cadX, cadY: silo.cadY }
    if (this.siloHighlightEntity) {
      ;(this.siloHighlightEntity.position as Cesium.ConstantPositionProperty).setValue(
        cadToCartesian3(silo.cadX, silo.cadY, 17.5),
      )
      this.siloHighlightEntity.show = true
    }
    const idx = SITE_LAYOUT_V4.ash.silos.indexOf(silo)
    const isCement = silo.material === 'cement'
    const live = this.latestStorageMap.get(silo.id)
    const fillPct = live ? Math.round(live.fillRatio * 100) : 62 + ((idx * 7) % 29)
    const currentTons = live ? Math.round(live.availableTon) : Math.round((silo.capacityT * fillPct) / 100)
    const physicalLevelText = live ? formatPhysicalLevelText(live) : '未接入物理料位计（X09）'
    const highWarn = live ? live.highLevelWarning : fillPct >= 86
    const highLevelInterlock = highWarn ? '高料位预警（备切相邻仓）' : '正常（联锁使能）'
    const provenanceLabel = live ? `${formatProvenanceBadge(live.dataSource).label} (${live.sourceSystem})` : 'S2-WMS 预留直连'
    const info: SelectedInfo = {
      id: silo.id,
      name: `${silo.code} 3000T ${isCement ? '散装水泥筒仓' : '粉煤灰筒仓'}`,
      type: 'silo',
      statusName: highWarn ? '高料位预警' : live?.dataSource === 'REGION_ISOLATED' ? '区域隔离' : '正常运行',
      params: {
        数据溯源: provenanceLabel,
        仓位编码: `${silo.id}（${silo.row}排-${String(silo.col).padStart(2, '0')}列）`,
        存储物料: live?.materialName || (isCement ? '散装水泥（堆积密度 1.3 t/m³）' : 'I级粉煤灰（堆积密度 1.1 t/m³）'),
        批次号: live?.batchNo || '待 S2 同步',
        结构尺寸: `Φ${silo.diameterM}m × 高 ${silo.totalHeightM}m（单仓 3,000 t）`,
        'S2账面库存(X08)': `${currentTons.toLocaleString()} t（账面满仓比 ${fillPct}%）`,
        '物理料位(X09)': physicalLevelText,
        仓顶除尘压差: `${(1.15 + (idx % 5) * 0.08).toFixed(2)} kPa（脉冲反吹正常）`,
        料位联锁状态: highLevelInterlock,
      },
    }
    this.options.onSelect?.(info)
    this.viewer.scene.requestRender()
    return info
  }

  selectRebarBay(bayId: string): SelectedInfo | null {
    const bay = SITE_LAYOUT_V4.rebar.bays.find((b) => b.id === bayId)
    if (!bay) return null
    if (this.siloHighlightEntity) this.siloHighlightEntity.show = false
    const live = this.latestStorageMap.get(bay.id)
    const stockTons = live ? Math.round(live.availableTon) : 1420 + bay.bayIndex * 165
    const fillPct = live ? Math.round(live.fillRatio * 100) : Math.round((stockTons / 1800) * 100)
    const bayAreaM2 = Math.round((bay.maxX - bay.minX) * (bay.maxY - bay.minY))
    const provenanceLabel = live ? `${formatProvenanceBadge(live.dataSource).label} (${live.sourceSystem})` : 'S2-WMS 预留直连'
    const info: SelectedInfo = {
      id: bay.id,
      name: `钢筋仓库第 ${bay.bayIndex} 跨（配属 ${bay.bridgeCraneId}）`,
      type: 'rebar_bay',
      statusName: live?.highLevelWarning ? '高库存预警' : live?.dataSource === 'REGION_ISOLATED' ? '区域隔离' : '在用库跨',
      params: {
        数据溯源: provenanceLabel,
        跨位编号: `第 ${bay.bayIndex} 跨（图纸设备号 ${bay.cadEquipmentCode}）`,
        单跨面积: `${bayAreaM2.toLocaleString()} m²（跨度 ${bay.craneSpanM}m）`,
        配属桥吊: `${bay.bridgeCraneId}（Q=${bay.craneCapacityT}t ${bay.bridgeType === 'chook_32t' ? 'C型卷材吊具' : '电磁吸盘吊具'}）`,
        当前库存: `${stockTons.toLocaleString()} t（${fillPct}%${live?.stackLayers != null ? ` · ${live.stackLayers} 层` : ''}）`,
        批次号: live?.batchNo || '待 S2 同步',
        主存品类: live?.materialName || (bay.bridgeType === 'chook_32t' ? '盘螺 / 热轧卷板（HRB400E）' : '定尺螺纹钢 / 型钢（Φ16~Φ32）'),
        安全联锁: '跨间光电防撞 + 库位电子围栏正常',
      },
    }
    this.options.onSelect?.(info)
    this.viewer.scene.requestRender()
    return info
  }

  focusEquipment(id: string, select = true): SelectedInfo | null {
    let targetX: number | null = null
    let targetY: number | null = null
    let targetZ = 10
    let viewDistY = 95
    let viewHeight = 52
    let pitchDeg = -26

    const eq = this.equipmentMap.get(id)
    if (eq) {
      targetX = eq.def.cadX
      targetY = eq.def.cadY
      targetZ = Math.min(20, (eq.def.height ?? 12) * 0.5)
      if (eq.def.type === 'bridge_crane') {
        viewDistY = 78
        viewHeight = 42
      } else if (eq.def.type === 'mobile_tipper' || eq.def.type === 'silo_loader') {
        viewDistY = 58
        viewHeight = 30
        pitchDeg = -22
      }
    } else if (id.startsWith('SILO-')) {
      const silo = SITE_LAYOUT_V4.ash.silos.find((s) => s.id === id)
      if (silo) {
        targetX = silo.cadX
        targetY = silo.cadY
        targetZ = 16
        viewDistY = 85
        viewHeight = 48
      }
    } else if (id.startsWith('REBAR-BAY-')) {
      const bay = SITE_LAYOUT_V4.rebar.bays.find((b) => b.id === id)
      if (bay) {
        targetX = bay.cadX
        targetY = bay.cadY
        targetZ = 8
        viewDistY = 90
        viewHeight = 46
      }
    }

    if (targetX !== null && targetY !== null) {
      if (eq?.def.type === 'silo_loader') {
        this.viewer.camera.cancelFlight()
        this.viewer.camera.flyToBoundingSphere(
          new Cesium.BoundingSphere(cadToCartesian3(targetX - 1, targetY, 4.0), 18),
          {
            duration: 1.05,
            offset: new Cesium.HeadingPitchRange(
              Cesium.Math.toRadians(110),
              Cesium.Math.toRadians(-12),
              64,
            ),
          },
        )
      } else {
        const [lon, lat] = cadToLonLat(targetX, targetY - viewDistY)
        this.viewer.camera.flyTo({
          destination: Cesium.Cartesian3.fromDegrees(lon, lat, viewHeight + targetZ * 0.4),
          orientation: {
            heading: Cesium.Math.toRadians(0),
            pitch: Cesium.Math.toRadians(pitchDeg),
            roll: 0,
          },
          duration: 1.05,
        })
      }
    }
    if (!select) {
      this.viewer.scene.requestRender()
      return null
    }
    return this.selectEquipment(id)
  }

  setLightingAccentMode(preset: 'daylight' | 'dusk' | 'night') {
    this.gltfProvider?.setLightingAccentMode(preset)
    this.scheduleRenderPump()
  }

  setStorageOverlayVisible(visible: boolean) {
    this.overlayController.setStorageVisible(visible)
  }

  setHealthOverlayVisible(visible: boolean) {
    this.overlayController.setHealthVisible(visible)
  }

  setSafetyOverlayVisible(visible: boolean) {
    this.overlayController.setSafetyVisible(visible)
  }

  syncStorageOverlay(items: StorageLocationStateV6[]) {
    this.latestStorageMap.clear()
    for (const item of items) this.latestStorageMap.set(item.locationId, item)
    this.overlayController.syncStorage(items)
  }

  syncHealthOverlay(items: DeviceHealthOverlayItemV6[]) {
    this.overlayController.syncDeviceHealth(items)
  }

  syncSafetyOverlay(snapshot: SafetyTwinSnapshotV6) {
    this.latestSafetySnapshot = snapshot
    this.overlayController.syncSafety(snapshot)
  }

  applyRuntimeThresholds(next: Partial<OverlayRuntimeThresholds>) {
    this.overlayController.applyRuntimeThresholds(next)
  }

  getSurveillanceCameras(): SurveillanceCameraStateV6[] {
    return this.overlayController.getAllCameras()
  }

  setPlannedZonesVisible(visible: boolean) {
    for (const [id, asset] of this.staticAssetMap.entries()) {
      if (asset.placement.state === 'planned') {
        this.gltfProvider?.setStaticVisible(id, visible)
      }
    }
    this.viewer.scene.requestRender()
  }

  setRouteGuidesVisible(visible: boolean) {
    this.routeGuidesVisible = visible
    for (const ent of this.routeGuideEntities) {
      ent.show = visible
    }
    if (this.activeVehicleBadgeEntity) {
      const badge = this.processHighlight.activeVehicleBadge
      this.activeVehicleBadgeEntity.show = visible && Boolean(badge && badge.text)
    }
    this.scheduleRenderPump()
  }

  private selectStaticAsset(id: string) {
    const asset = this.staticAssetMap.get(id)
    if (!asset) return
    if (this.siloHighlightEntity) this.siloHighlightEntity.show = false
    const { placement } = asset
    this.options.onSelect?.({
      id: placement.id,
      name: placement.name,
      type: placement.type,
      statusName: placement.state === 'planned' ? '规划缓建' : '现建实景',
      params: {
        坐标基准: 'B项目场站平面图.dwg CGCS2000',
        CAD坐标: `(${placement.cadX.toFixed(1)}, ${placement.cadY.toFixed(1)})`,
        备注: placement.notes,
      },
    })
    this.viewer.scene.requestRender()
  }

  private clearSelection() {
    if (this.siloHighlightEntity) this.siloHighlightEntity.show = false
    this.options.onSelect?.(null)
    this.viewer.scene.requestRender()
  }

  setStatus(id: string, status: EquipmentDef['status']) {
    const built = this.equipmentMap.get(id)
    if (built && built.def.status !== status) {
      built.setStatus(status)
      this.viewer.scene.requestRender()
    }
  }

  private lastEquipmentLabels = new Map<string, string>()
  private lastSpoutKey = ''
  private lastLaserKey = ''
  private lastLaserColor = ''
  private lastFenceWarn: boolean | null = null
  private lastLoadingFencePosKey = ''
  private lastUnderFencePosKey = ''
  private lastBayWarnPosKey = ''
  private lastGapPosKey = ''

  setEquipmentLabel(id: string, text: string) {
    if (this.lastEquipmentLabels.get(id) === text) return
    this.lastEquipmentLabels.set(id, text)
    this.equipmentMap.get(id)?.setLabelText?.(text)
    this.viewer.scene.requestRender()
  }

  setCranePose(id: string, pose: CranePose) {
    const safePose = clampGantryPose(id, pose, this.gantryPositionsX)
    this.gantryPositionsX[id] = safePose.gantryX
    this.equipmentMap.get(id)?.updatePose?.(safePose)
    this.viewer.scene.requestRender()
  }

  setBridgeCranePose(id: string, pose: BridgeCranePose) {
    const safePose = clampBridgeCranePose(id, pose)
    this.equipmentMap.get(id)?.updateBridgePose?.(safePose)
    this.viewer.scene.requestRender()
  }

  setTipperPose(id: string, pose: TipperPose) {
    const safePose = clampTipperPose(id, pose)
    this.equipmentMap.get(id)?.updateTipperPose?.(safePose)
    this.viewer.scene.requestRender()
  }

  /**
   * 设置或清除 TaskID 回放异常节点的无穿模三维高亮（顶部安全净空光环 + 垂直引导线 + 悬浮告警牌）
   */
  setReplayExceptionHighlight(
    exc: {
      deviceCode?: string | null
      cadX?: number | null
      cadY?: number | null
      actionCode?: string | null
      message?: string | null
      fenceCode?: string | null
    } | null,
  ) {
    if (!this.replayExcHaloEntity || !this.replayExcBeamEntity || !this.replayExcLabelEntity) return
    if (!exc) {
      this.replayExcHaloEntity.show = false
      this.replayExcBeamEntity.show = false
      this.replayExcLabelEntity.show = false
      this.viewer.scene.requestRender()
      return
    }

    let x = typeof exc.cadX === 'number' && Number.isFinite(exc.cadX) ? exc.cadX : NaN
    let y = typeof exc.cadY === 'number' && Number.isFinite(exc.cadY) ? exc.cadY : NaN
    let topClearZ = 27.5
    let ringRadius = 5.5

    if (exc.deviceCode) {
      const eq = this.equipmentMap.get(exc.deviceCode)
      if (eq) {
        if (!Number.isFinite(x)) x = this.gantryPositionsX[exc.deviceCode] ?? eq.def.cadX
        if (!Number.isFinite(y)) y = eq.def.cadY
        if (eq.def.type === 'gantry_crane') {
          topClearZ = (eq.def.height ?? 22) + 5.8
          ringRadius = 6.2
        } else if (eq.def.type === 'bridge_crane') {
          topClearZ = (eq.def.height ?? 13) + 5.4
          ringRadius = 4.6
        } else if (eq.def.type === 'mobile_tipper') {
          topClearZ = 10.5
          ringRadius = 4.2
        } else if (eq.def.type === 'elevator') {
          topClearZ = (eq.def.height ?? 40) + 3.5
          ringRadius = 3.8
        } else {
          topClearZ = (eq.def.height ?? 8) + 4.5
          ringRadius = 4.2
        }
      }
    }
    if (!Number.isFinite(x) || !Number.isFinite(y)) {
      x = SITE_LAYOUT_V4.rebar.gantries[1].cadX
      y = SITE_LAYOUT_V4.rebar.gantries[1].cadY
    }

    const haloPos = cadToCartesian3(x, y, topClearZ)
    const labelPos = cadToCartesian3(x, y, topClearZ + 3.2)
    const beamBotPos = cadToCartesian3(x, y, Math.max(SCENE_Z_LAYERS.REPLAY_ALERT_RING_BASE, topClearZ - 4.8))

    ;(this.replayExcHaloEntity.position as Cesium.ConstantPositionProperty).setValue(haloPos)
    if (this.replayExcHaloEntity.cylinder) {
      this.replayExcHaloEntity.cylinder.topRadius = new Cesium.ConstantProperty(ringRadius)
      this.replayExcHaloEntity.cylinder.bottomRadius = new Cesium.ConstantProperty(ringRadius)
    }
    if (this.replayExcBeamEntity.polyline) {
      this.replayExcBeamEntity.polyline.positions = new Cesium.ConstantProperty([beamBotPos, labelPos])
    }
    ;(this.replayExcLabelEntity.position as Cesium.ConstantPositionProperty).setValue(labelPos)
    const title = [exc.deviceCode || '异常节点', exc.actionCode || 'EXCEPTION'].filter(Boolean).join(' · ')
    const desc = (exc.message || '').slice(0, 34)
    if (this.replayExcLabelEntity.label) {
      this.replayExcLabelEntity.label.text = new Cesium.ConstantProperty(`🚨 ${title}${desc ? `\n${desc}` : ''}`)
    }

    this.replayExcHaloEntity.show = true
    this.replayExcBeamEntity.show = true
    this.replayExcLabelEntity.show = true
    this.viewer.scene.requestRender()
  }

  setLoaderPose(id: string, pose: SiloLoaderPose) {
    this.equipmentMap.get(id)?.updateLoaderPose?.(pose)
    this.viewer.scene.requestRender()
  }

  setVehiclePose(
    id: string,
    pose: VehiclePose,
    height = 0,
    pitchDeg = 0,
    rollDeg = 0,
  ) {
    this.gltfProvider?.updateStaticPose(id, pose.cadX, pose.cadY, pose.headingDeg, height, pitchDeg, rollDeg)
  }

  setActorVisible(id: string, visible: boolean) {
    this.gltfProvider?.setStaticVisible(id, visible)
  }

  private finishStartupDracoPump() {
    this.startupPumpActive = false
    if (this.startupPumpTimer) {
      clearTimeout(this.startupPumpTimer)
      this.startupPumpTimer = null
    }
    if (!this.viewer.isDestroyed()) {
      this.viewer.scene.requestRender()
    }
  }

  private startStartupDracoPump() {
    // 无 55ms 死睡，用轻量 rAF 推进异步 Draco/WebP 解码队列，全部 ready 后即刻停泵实现静态 0 空转
    this.finishStartupDracoPump()
    if (this.viewer.isDestroyed()) return
    this.startupPumpActive = true

    let ticks = 0
    let readySettleTicks = 0

    const inspectVisibleModels = (col: unknown): { total: number; pending: number } => {
      let total = 0
      let pending = 0
      const c = col as { length?: number; get?: (i: number) => unknown } | null | undefined
      if (!c || typeof c.length !== 'number' || typeof c.get !== 'function') return { total, pending }
      for (let i = 0; i < c.length; i += 1) {
        const item = c.get(i) as { ready?: unknown; show?: unknown; length?: number; get?: (j: number) => unknown } | null | undefined
        if (!item) continue
        if (typeof item.ready === 'boolean') {
          if (item.show === false) continue
          total += 1
          if (!item.ready) pending += 1
        } else if (typeof item.length === 'number' && typeof item.get === 'function') {
          const sub = inspectVisibleModels(item)
          total += sub.total
          pending += sub.pending
        }
      }
      return { total, pending }
    }

    const step = () => {
      if (!this.startupPumpActive || this.viewer.isDestroyed()) {
        this.finishStartupDracoPump()
        return
      }
      ticks += 1
      this.viewer.scene.requestRender()

      if (ticks >= 4 && ticks % 2 === 0) {
        const { total, pending } = inspectVisibleModels(this.viewer.scene.primitives)
        if (total >= 15 && pending === 0) {
          readySettleTicks += 1
        } else {
          readySettleTicks = 0
        }
      }

      if (readySettleTicks >= 2 || ticks >= 240) {
        this.finishStartupDracoPump()
        return
      }

      this.startupPumpTimer = setTimeout(() => {
        if (!this.startupPumpActive) return
        requestAnimationFrame(step)
      }, 16)
    }

    requestAnimationFrame(step)
  }

  private scheduleRenderPump() {
    this.viewer.scene.requestRender()
    if (this.renderPumpRaf === null) {
      this.renderPumpRaf = requestAnimationFrame(() => {
        this.renderPumpRaf = null
        this.viewer.scene.requestRender()
      })
    }
    for (const timer of this.renderPumpTimers) clearTimeout(timer)
    this.renderPumpTimers = [45, 110, 220].map((delay) =>
      setTimeout(() => {
        this.viewer.scene.requestRender()
      }, delay),
    )
  }

  private samplePolyline3D(pts: Array<[number, number, number]>, phase01: number, zOffset = 0, minZ = -999): Cesium.Cartesian3 {
    const phase = phase01 * (pts.length - 1)
    const seg = Math.min(pts.length - 2, Math.floor(phase))
    const frac = phase - seg
    const a = pts[seg]
    const b = pts[seg + 1]
    const z = Math.max(minZ, a[2] + (b[2] - a[2]) * frac + zOffset)
    return cadToCartesian3(a[0] + (b[0] - a[0]) * frac, a[1] + (b[1] - a[1]) * frac, z)
  }

  setProcessHighlight(patch: Partial<ProcessHighlightState>) {
    Object.assign(this.processHighlight, patch)
    let labelUpdated = false
    const nowMs = performance.now()

    if (this.suctionFlowEntity) this.suctionFlowEntity.show = this.processHighlight.suctionPipeActive
    if (this.suctionPulseEntity) {
      const nextSuction = this.processHighlight.suctionPipeActive
      if (this.suctionPulseEntity.show !== nextSuction) labelUpdated = true
      this.suctionPulseEntity.show = nextSuction
      if (nextSuction && this.suctionPoints.length >= 2) {
        ;(this.suctionPulseEntity.position as Cesium.ConstantPositionProperty).setValue(
          this.samplePolyline3D(this.suctionPoints, (nowMs * 0.00085) % 1, 0.25),
        )
      }
    }
    const nextDustReturn = Boolean(this.processHighlight.dustReturnActive)
    if (this.dustReturnFlowEntity) this.dustReturnFlowEntity.show = nextDustReturn
    if (this.dustReturnPulseEntity) {
      if (this.dustReturnPulseEntity.show !== nextDustReturn) labelUpdated = true
      this.dustReturnPulseEntity.show = nextDustReturn
      if (nextDustReturn && this.dustLoopPoints.length >= 2) {
        ;(this.dustReturnPulseEntity.position as Cesium.ConstantPositionProperty).setValue(
          this.samplePolyline3D(this.dustLoopPoints, (nowMs * 0.00052) % 1),
        )
      }
    }
    if (this.beltFlowEntity) this.beltFlowEntity.show = this.processHighlight.beltConveyorActive
    if (this.beltPulseEntity) {
      const nextBelt = this.processHighlight.beltConveyorActive
      if (this.beltPulseEntity.show !== nextBelt) labelUpdated = true
      this.beltPulseEntity.show = nextBelt
      if (nextBelt && this.beltPoints.length >= 2) {
        ;(this.beltPulseEntity.position as Cesium.ConstantPositionProperty).setValue(
          this.samplePolyline3D(this.beltPoints, (nowMs * 0.00068) % 1, 0.35, 0.45),
        )
      }
    }
    if (this.elevFlowEntity) this.elevFlowEntity.show = this.processHighlight.elevatorActive
    if (this.elevPulseEntity) {
      const nextElev = this.processHighlight.elevatorActive
      if (this.elevPulseEntity.show !== nextElev) labelUpdated = true
      this.elevPulseEntity.show = nextElev
      if (nextElev) {
        const u = (nowMs * 0.00058) % 1
        ;(this.elevPulseEntity.position as Cesium.ConstantPositionProperty).setValue(
          cadToCartesian3(this.elevBasePos.cadX, this.elevBasePos.southFaceY - 0.15, 0.8 + u * 39.7),
        )
      }
    }
    if (this.slideFlowEntity) this.slideFlowEntity.show = this.processHighlight.airSlideActive
    if (this.slidePulseEntity) {
      const nextSlide = this.processHighlight.airSlideActive
      if (this.slidePulseEntity.show !== nextSlide) labelUpdated = true
      this.slidePulseEntity.show = nextSlide
      if (nextSlide && this.airSlidePoints.length >= 2) {
        ;(this.slidePulseEntity.position as Cesium.ConstantPositionProperty).setValue(
          this.samplePolyline3D(this.airSlidePoints, (nowMs * 0.00062) % 1, 0.15),
        )
      }
    }
    if ('activeSiloId' in patch && this.siloHighlightEntity) {
      const sid = this.processHighlight.activeSiloId
      if (sid) {
        const sObj = SITE_LAYOUT_V4.ash.silos.find((s) => s.id === sid)
        if (sObj) {
          this.selectedSiloPos = { cadX: sObj.cadX, cadY: sObj.cadY }
          ;(this.siloHighlightEntity.position as Cesium.ConstantPositionProperty).setValue(
            cadToCartesian3(sObj.cadX, sObj.cadY, 17.5),
          )
          this.siloHighlightEntity.show = true
        }
      } else {
        this.siloHighlightEntity.show = false
      }
    }
    if (this.spoutBeamLine) {
      this.spoutBeamLine.show = this.processHighlight.spoutActive
      if (this.processHighlight.spoutActive) {
        const spoutKey = `${this.processHighlight.spoutX.toFixed(2)},${this.processHighlight.spoutY.toFixed(2)}`
        if (spoutKey !== this.lastSpoutKey) {
          this.lastSpoutKey = spoutKey
          this.spoutBeamLine.positions = [
            cadToCartesian3(this.processHighlight.spoutX, this.processHighlight.spoutY, 5.1),
            cadToCartesian3(this.processHighlight.spoutX, this.processHighlight.spoutY, 3.65),
          ]
        }
      }
    }
    const dustActive = this.processHighlight.suctionPipeActive || this.processHighlight.spoutActive
    for (let idx = 0; idx < this.dustPuffEntities.length; idx++) {
      const puff = this.dustPuffEntities[idx]
      puff.show = dustActive
      if (dustActive) {
        const t = (nowMs * 0.0012 + idx * 0.25) % 1
        const isSpout = this.processHighlight.spoutActive
        const bx = isSpout ? this.processHighlight.spoutX : this.hopperRefPos.cadX + 0.4
        const by = isSpout ? this.processHighlight.spoutY : this.hopperRefPos.southY
        const bz = isSpout ? 4.8 - t * 1.15 : 1.1 + t * 2.2
        const spread = Math.sin(t * Math.PI) * 0.55
        const ang = idx * 1.57 + t * 2.4
        ;(puff.position as Cesium.ConstantPositionProperty).setValue(
          cadToCartesian3(bx + Math.cos(ang) * spread, by + Math.sin(ang) * spread, bz),
        )
      }
    }
    if (this.gapIndicatorEntity) {
      const nextShow = this.processHighlight.antiCollisionActive
      this.gapIndicatorEntity.show = nextShow
      if (nextShow) {
        const gx = this.processHighlight.gapLabelPos.cadX
        const gy = this.processHighlight.gapLabelPos.cadY
        const gapPosKey = `${gx.toFixed(1)},${gy.toFixed(1)}`
        if (gapPosKey !== this.lastGapPosKey) {
          this.lastGapPosKey = gapPosKey
          ;(this.gapIndicatorEntity.position as Cesium.ConstantPositionProperty).setValue(
            cadToCartesian3(gx, gy, 21.0),
          )
        }
      }
      const { warnDistanceM, hardStopDistanceM } = getGantryAntiCollisionSpacing()
      const quantGap = (Math.round(this.processHighlight.gapDistanceM * 2) / 2).toFixed(1)
      const gapText = `防碰撞测距 ${quantGap} m (${
        this.processHighlight.gapDistanceM <= hardStopDistanceM
          ? '联锁停机'
          : this.processHighlight.gapDistanceM <= warnDistanceM
            ? '预警减速'
            : '安全'
      })`
      const gapColorCss =
        this.processHighlight.gapDistanceM <= hardStopDistanceM
          ? '#EF4444'
          : this.processHighlight.gapDistanceM <= warnDistanceM
            ? '#F5B84C'
            : '#34D399'
      if (gapText !== this.lastLabelTexts.gap && this.gapIndicatorEntity.label) {
        this.lastLabelTexts.gap = gapText
        this.gapIndicatorEntity.label.text = new Cesium.ConstantProperty(gapText)
      }
      if (gapColorCss !== this.lastLabelTexts.gapColor && this.gapIndicatorEntity.label) {
        this.lastLabelTexts.gapColor = gapColorCss
        this.gapIndicatorEntity.label.fillColor = new Cesium.ConstantProperty(Cesium.Color.fromCssColorString(gapColorCss))
      }
    }
    if (this.laserBeamLine) {
      const laserShow =
        this.processHighlight.antiCollisionActive &&
        Boolean(this.processHighlight.laserFromPos) &&
        Boolean(this.processHighlight.laserTargetPos)
      this.laserBeamLine.show = laserShow
      if (laserShow && this.processHighlight.laserFromPos && this.processHighlight.laserTargetPos) {
        const from = this.processHighlight.laserFromPos
        const to = this.processHighlight.laserTargetPos
        const laserKey = `${from.cadX.toFixed(1)},${from.cadY.toFixed(1)},${(from.cadZ ?? 12.0).toFixed(1)}->${to.cadX.toFixed(1)},${to.cadY.toFixed(1)},${(to.cadZ ?? 3.5).toFixed(1)}`
        if (laserKey !== this.lastLaserKey) {
          this.lastLaserKey = laserKey
          this.laserBeamLine.positions = [
            cadToCartesian3(from.cadX, from.cadY, from.cadZ ?? 12.0),
            cadToCartesian3(to.cadX, to.cadY, to.cadZ ?? 3.5),
          ]
        }
        const beamColorCss =
          this.processHighlight.gapDistanceM <= 6 ? '#EF4444' : this.processHighlight.gapDistanceM <= 15 ? '#F5B84C' : '#34D399'
        if (beamColorCss !== this.lastLaserColor && this.laserBeamLine.material?.uniforms) {
          this.lastLaserColor = beamColorCss
          this.laserBeamLine.material.uniforms.color = Cesium.Color.fromCssColorString(beamColorCss)
        }
      }
    }
    if (this.loadingFenceEntity) {
      const nextShow = Boolean(this.processHighlight.fenceActive)
      this.loadingFenceEntity.show = nextShow
      if (nextShow) {
        const fx = this.processHighlight.fencePos.cadX
        const fy = this.processHighlight.fencePos.cadY
        const fKey = `${fx.toFixed(2)},${fy.toFixed(2)}`
        if (fKey !== this.lastLoadingFencePosKey) {
          this.lastLoadingFencePosKey = fKey
          ;(this.loadingFenceEntity.position as Cesium.ConstantPositionProperty).setValue(
            cadToCartesian3(fx, fy, 1.85),
          )
        }
        if (this.loadingFenceEntity.box) {
          const warn = this.processHighlight.gapDistanceM <= 15
          if (warn !== this.lastFenceWarn) {
            this.lastFenceWarn = warn
            this.loadingFenceEntity.box.material = new Cesium.ColorMaterialProperty(
              Cesium.Color.fromCssColorString(warn ? '#F5B84C' : '#00E5FF').withAlpha(0.14),
            )
            this.loadingFenceEntity.box.outlineColor = new Cesium.ConstantProperty(
              Cesium.Color.fromCssColorString(warn ? '#FBBF24' : '#38BDF8'),
            )
          }
        }
      }
      const fenceText = this.processHighlight.fenceLabel || '装车电子围栏闭锁 · 司机离车确认'
      if (fenceText !== this.lastLabelTexts.fence && this.loadingFenceEntity.label) {
        this.lastLabelTexts.fence = fenceText
        this.loadingFenceEntity.label.text = new Cesium.ConstantProperty(fenceText)
      }
    }
    if (this.underSiloFenceEntity) {
      const nextShow = Boolean(this.processHighlight.underSiloFenceActive)
      this.underSiloFenceEntity.show = nextShow
      if (nextShow) {
        const ux = this.processHighlight.underSiloFencePos.cadX
        const uy = this.processHighlight.underSiloFencePos.cadY
        const uKey = `${ux.toFixed(2)},${uy.toFixed(2)}`
        if (uKey !== this.lastUnderFencePosKey) {
          this.lastUnderFencePosKey = uKey
          ;(this.underSiloFenceEntity.position as Cesium.ConstantPositionProperty).setValue(
            cadToCartesian3(ux, uy, 1.9),
          )
        }
      }
      const underText = this.processHighlight.underSiloFenceText || '库底电子围栏闭锁 · 静电接地 < 4Ω'
      if (underText !== this.lastLabelTexts.underFence && this.underSiloFenceEntity.label) {
        this.lastLabelTexts.underFence = underText
        this.underSiloFenceEntity.label.text = new Cesium.ConstantProperty(underText)
      }
    }
    if (this.wbInHighlightEntity) {
      const nextShow = Boolean(this.processHighlight.wbInText)
      this.wbInHighlightEntity.show = nextShow
      const wbInText = this.processHighlight.wbInText || 'WB-TRUCK-02 初磅过磅中'
      if (wbInText !== this.lastLabelTexts.wbIn && this.wbInHighlightEntity.label) {
        this.lastLabelTexts.wbIn = wbInText
        this.wbInHighlightEntity.label.text = new Cesium.ConstantProperty(wbInText)
      }
    }
    if (this.wbOutHighlightEntity) {
      const nextShow = Boolean(this.processHighlight.wbOutText)
      this.wbOutHighlightEntity.show = nextShow
      const wbOutText = this.processHighlight.wbOutText || 'WB-TRUCK-01 复磅计量中'
      if (wbOutText !== this.lastLabelTexts.wbOut && this.wbOutHighlightEntity.label) {
        this.lastLabelTexts.wbOut = wbOutText
        this.wbOutHighlightEntity.label.text = new Cesium.ConstantProperty(wbOutText)
      }
    }
    if (this.bayWarningEntity) {
      const nextShow = Boolean(this.processHighlight.bayWarningPos)
      this.bayWarningEntity.show = nextShow
      if (nextShow && this.processHighlight.bayWarningPos) {
        const bx = this.processHighlight.bayWarningPos.cadX
        const by = this.processHighlight.bayWarningPos.cadY
        const bKey = `${bx.toFixed(2)},${by.toFixed(2)}`
        if (bKey !== this.lastBayWarnPosKey) {
          this.lastBayWarnPosKey = bKey
          ;(this.bayWarningEntity.position as Cesium.ConstantPositionProperty).setValue(
            cadToCartesian3(bx, by, 5.1),
          )
        }
      }
      const bayWarnText = this.processHighlight.bayWarningText || '库位高库存预警 (≥80%)'
      if (bayWarnText !== this.lastLabelTexts.bayWarn && this.bayWarningEntity.label) {
        this.lastLabelTexts.bayWarn = bayWarnText
        this.bayWarningEntity.label.text = new Cesium.ConstantProperty(bayWarnText)
      }
    }
    if (this.activeVehicleBadgeEntity) {
      const badge = this.processHighlight.activeVehicleBadge
      const nextShow = this.routeGuidesVisible && Boolean(badge && badge.text)
      this.activeVehicleBadgeEntity.show = nextShow
      if (nextShow && badge) {
        ;(this.activeVehicleBadgeEntity.position as Cesium.ConstantPositionProperty).setValue(
          cadToCartesian3(badge.cadX, badge.cadY, (badge.cadZ ?? 0) + 5.6),
        )
      }
      const badgeText = badge?.text || ''
      if (badgeText && badgeText !== this.lastLabelTexts.vehicleBadge && this.activeVehicleBadgeEntity.label) {
        this.lastLabelTexts.vehicleBadge = badgeText
        this.activeVehicleBadgeEntity.label.text = new Cesium.ConstantProperty(badgeText)
      }
    }
    if (labelUpdated) {
      this.viewer.scene.requestRender()
    } else {
      this.viewer.scene.requestRender()
    }
  }

  setVehicleRouteAnimation(enabled: boolean) {
    if (!this.vehicleAnimator) return
    if (enabled) this.vehicleAnimator.start()
    else this.vehicleAnimator.stop()
  }

  getStatusSummary() {
    const counts: Record<string, number> = { ok: 0, standby: 0, fault: 0, offline: 0, maintenance: 0 }
    for (const eq of this.equipmentMap.values()) {
      counts[eq.def.status] = (counts[eq.def.status] ?? 0) + 1
    }
    return { total: this.equipmentMap.size, counts }
  }

  startMockSimulation(intervalMs = 3000) {
    this.stopMockSimulation()
    const statuses: Array<EquipmentDef['status']> = ['ok', 'ok', 'ok', 'standby', 'fault', 'maintenance']
    const ids = Array.from(this.equipmentMap.keys())
    this.mockTimer = setInterval(() => {
      if (!ids.length) return
      const id = ids[Math.floor(Math.random() * ids.length)]
      const st = statuses[Math.floor(Math.random() * statuses.length)]
      this.setStatus(id, st)
    }, intervalMs)
  }

  stopMockSimulation() {
    if (this.mockTimer) {
      clearInterval(this.mockTimer)
      this.mockTimer = null
    }
  }

  destroy() {
    this.stopMockSimulation()
    this.finishStartupDracoPump()
    if (this.renderPumpRaf !== null) cancelAnimationFrame(this.renderPumpRaf)
    for (const timer of this.renderPumpTimers) clearTimeout(timer)
    this.renderPumpTimers = []
    this.vehicleAnimator?.stop()
    this.pickHandler?.destroy()
    this.pickHandler = null
    if (this.dynamicBeamCollection && !this.viewer.isDestroyed()) {
      this.viewer.scene.primitives.remove(this.dynamicBeamCollection)
    }
    this.dynamicBeamCollection = null
    this.spoutBeamLine = null
    this.laserBeamLine = null
    this.gltfProvider?.destroy()
    this.overlayController.destroy()
    this.viewer.dataSources.remove(this.dataSource)
  }
}

export { STATUS_COLORS, STATUS_NAMES }
