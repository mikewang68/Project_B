import * as Cesium from 'cesium'
import { STATUS_COLORS, STATUS_NAMES, type DeviceStatusCode, type EquipmentDef } from '../constants'
import { cadToCartesian3 } from '../geo'
import { SITE_LAYOUT_V4 } from '../siteLayoutV4'
import cadBuildingsV54 from '../cadBuildingsV54.json'
import {
  CORE_PLACEMENTS,
  STATION_PLACEMENTS,
  getPlacement,
  getZone,
  type AssetPlacement,
  type PlacementType,
} from '../placements'
import { SCENE_Z_LAYERS } from '../sceneGeometryGuard'
import { getModel } from './modelManifest'
import type {
  BridgeCranePose,
  BuiltEquipment,
  CranePose,
  SiloLoaderPose,
  TipperPose,
} from './buildEquipment'

const STATUS_COLOR_CACHE = new Map<string, Cesium.Color>()
function statusColor(status: DeviceStatusCode): Cesium.Color {
  const hex = STATUS_COLORS[status] ?? '#64748B'
  let cached = STATUS_COLOR_CACHE.get(hex)
  if (!cached) {
    cached = Cesium.Color.fromCssColorString(hex)
    STATUS_COLOR_CACHE.set(hex, cached)
  }
  return cached
}

const BRIGHT_STATUS_COLOR_CACHE = new Map<string, Cesium.Color>()
function brightStatusColor(status: DeviceStatusCode): Cesium.Color {
  const hex = STATUS_COLORS[status] ?? '#64748B'
  let cached = BRIGHT_STATUS_COLOR_CACHE.get(hex)
  if (!cached) {
    cached = statusColor(status).brighten(0.35, new Cesium.Color())
    BRIGHT_STATUS_COLOR_CACHE.set(hex, cached)
  }
  return cached
}

const CAD_X_TO_CESIUM_HEADING_DEG = 90
const SCRATCH_HPR = new Cesium.HeadingPitchRoll()
const SCRATCH_SWING_QUAT = new Cesium.Quaternion()

function orientation(
  position: Cesium.Cartesian3,
  headingDeg: number,
  pitchDeg = 0,
  rollDeg = 0,
): Cesium.Quaternion {
  SCRATCH_HPR.heading = Cesium.Math.toRadians(headingDeg + CAD_X_TO_CESIUM_HEADING_DEG)
  SCRATCH_HPR.pitch = Cesium.Math.toRadians(pitchDeg)
  SCRATCH_HPR.roll = Cesium.Math.toRadians(rollDeg)
  return Cesium.Transforms.headingPitchRollQuaternion(position, SCRATCH_HPR, undefined, undefined, new Cesium.Quaternion())
}

const DEFAULT_IBL_FACTOR = new Cesium.Cartesian2(1.0, 1.0)
// 适配非 HDR 渲染管线的 PBR 亮色校准（保留通透工业质感且避免过曝）
const DEFAULT_MODEL_LIGHT_COLOR = new Cesium.Color(1.48, 1.52, 1.58, 1.0)
const PICKBOX_IDLE_MATERIAL = new Cesium.ColorMaterialProperty(new Cesium.Color(1, 1, 1, 0.004))

interface CachedEntityPose {
  x: number
  y: number
  z: number
  h: number
  p: number
  r: number
}

interface CachedDoorPose extends CachedEntityPose {
  s: number
}

const ENTITY_POSE_CACHE = new WeakMap<Cesium.Entity, CachedEntityPose>()
const DOOR_POSE_CACHE = new WeakMap<Cesium.Entity, CachedDoorPose>()

function modelEntity(
  dataSource: Cesium.CustomDataSource,
  id: string,
  modelKey: string,
  placement: AssetPlacement,
  height = placement.height ?? 0,
  parentId?: string,
): Cesium.Entity {
  const descriptor = getModel(modelKey)
  const position = cadToCartesian3(placement.cadX, placement.cadY, height)
  const quat = orientation(position, placement.headingDeg)
  const entity = dataSource.entities.add({
    id,
    position: new Cesium.ConstantPositionProperty(position),
    orientation: new Cesium.ConstantProperty(quat),
    model: {
      uri: descriptor.modelUrl,
      scale: placement.scale ?? 1,
      minimumPixelSize: descriptor.minimumPixelSize ?? 0,
      maximumScale: descriptor.maximumScale ?? 1,
      imageBasedLightingFactor: DEFAULT_IBL_FACTOR,
      lightColor: DEFAULT_MODEL_LIGHT_COLOR,
    },
    properties: {
      parent: parentId ?? placement.id,
      type: placement.type,
      name: placement.name,
      source: placement.source,
      confidence: placement.confidence,
      state: placement.state,
    },
  })
  ENTITY_POSE_CACHE.set(entity, {
    x: placement.cadX,
    y: placement.cadY,
    z: height,
    h: placement.headingDeg,
    p: 0,
    r: 0,
  })
  return entity
}

function updateEntityPosition(
  entity: Cesium.Entity,
  placement: AssetPlacement,
  cadX: number,
  cadY: number,
  height: number,
  headingDeg = placement.headingDeg,
  pitchDeg = 0,
  rollDeg = 0,
): boolean {
  const prev = ENTITY_POSE_CACHE.get(entity)
  if (
    prev &&
    Math.abs(prev.x - cadX) < 1e-4 &&
    Math.abs(prev.y - cadY) < 1e-4 &&
    Math.abs(prev.z - height) < 1e-4 &&
    Math.abs(prev.h - headingDeg) < 1e-3 &&
    Math.abs(prev.p - pitchDeg) < 1e-3 &&
    Math.abs(prev.r - rollDeg) < 1e-3
  ) {
    return false
  }
  if (prev) {
    prev.x = cadX
    prev.y = cadY
    prev.z = height
    prev.h = headingDeg
    prev.p = pitchDeg
    prev.r = rollDeg
  } else {
    ENTITY_POSE_CACHE.set(entity, { x: cadX, y: cadY, z: height, h: headingDeg, p: pitchDeg, r: rollDeg })
  }

  const position = cadToCartesian3(cadX, cadY, height)
  const quat = orientation(position, headingDeg, pitchDeg, rollDeg)
  if (entity.position instanceof Cesium.ConstantPositionProperty) {
    entity.position.setValue(position)
  } else {
    entity.position = new Cesium.ConstantPositionProperty(position)
  }
  if (entity.orientation instanceof Cesium.ConstantProperty) {
    entity.orientation.setValue(quat)
  } else {
    entity.orientation = new Cesium.ConstantProperty(quat)
  }
  return true
}

export interface StaticSiteAsset {
  placement: AssetPlacement
  entities: Cesium.Entity[]
}

interface StatusBillboardHandle {
  entity: Cesium.Entity
  setOverride: (txt: string) => void
  sync: (cadX: number, cadY: number, height: number, text: string, status: DeviceStatusCode) => void
}

const MODEL_KEY_BY_TYPE: Partial<Record<PlacementType, string>> = {
  wagon: 'wagon',
  bulk_container: 'bulk-container',
  tank_truck: 'tank-truck',
  road_truck: 'road-truck',
  rebar_bay: 'core-environment',
  site_shell: 'site-shell',
}

const RAIL_TOP_Z = SCENE_Z_LAYERS.RAIL_TOP

/**
 * V6.3 高性能零 CallbackProperty GLB 模型供给器：
 * - 全部钢丝绳迁入单一原生 PolylineCollection（同步 GPU 顶点更新，0 Web Worker 几何重建，0 CallbackProperty）；
 * - 全部设备状态标牌静态化 ConstantProperty + 脏检查差量更新（防穿仓叠字、0 每帧回调）；
 * - 提升机/汽车衡拾取盒默认隐形不穿模（彻底根治半透明绿/橙方框遮挡精模与 Z-fighting）。
 */
export class GltfModelProvider {
  private readonly dataSource: Cesium.CustomDataSource
  private readonly scene: Cesium.Scene | null
  private readonly cableCollection: Cesium.PolylineCollection | null
  private readonly cableMaterial: Cesium.Material
  private readonly staticAssets = new Map<string, StaticSiteAsset>()
  private readonly nightAccentEntities: Array<{ entity: Cesium.Entity; baseRadius: number; nightRadius: number; isNightPool?: boolean }> = []
  private activeContainerDoors = { leftDoorDeg: 0, rightDoorDeg: 0 }

  constructor(dataSource: Cesium.CustomDataSource, scene?: Cesium.Scene) {
    this.dataSource = dataSource
    this.scene = scene ?? null
    this.cableMaterial = Cesium.Material.fromType('Color', {
      color: Cesium.Color.fromCssColorString('#CBD5E1'),
    })
    if (this.scene) {
      this.cableCollection = new Cesium.PolylineCollection()
      this.scene.primitives.add(this.cableCollection)
    } else {
      this.cableCollection = null
    }
  }

  destroy(): void {
    if (this.scene && this.cableCollection && !this.scene.isDestroyed()) {
      this.scene.primitives.remove(this.cableCollection)
    }
  }

  loadEnvironment(): StaticSiteAsset[] {
    const rebarEnvironment = getPlacement('ENV-REBAR-LINE-01')
    const ashEnvironment = getPlacement('ENV-ASH-LINE-01')
    if (!rebarEnvironment || !ashEnvironment) {
      throw new Error('Missing V4 confirmed rail-line environment placement')
    }
    const result: StaticSiteAsset[] = []
    const siteShell = getPlacement('ENV-SITE-SHELL-01')

    for (const placement of CORE_PLACEMENTS.filter(
      (item) =>
        item.type === 'wagon' ||
        item.type === 'bulk_container' ||
        item.type === 'tank_truck' ||
        item.type === 'road_truck',
    )) {
      const modelKey = placement.modelKey ?? MODEL_KEY_BY_TYPE[placement.type]
      if (modelKey) result.push(this.registerStatic(placement, modelKey))
    }

    result.push(
      this.registerStatic(
        {
          id: 'CARGO-STEEL-ACTIVE',
          name: '钢材吊运货捆',
          type: 'bulk_container',
          zone: 'rebar_corridor',
          state: 'existing',
          cadX: SITE_LAYOUT_V4.rebar.bays[6].cadX,
          cadY: SITE_LAYOUT_V4.rebar.tracks[0].cadY,
          height: 2.16,
          headingDeg: 0,
          source: 'simulation-route',
          confidence: 'confirmed',
          notes: '双级联合吊装活动钢材货捆（直接露天板车装运，无集装箱）',
        },
        'steel-cargo',
      ),
    )

    result.push(
      this.registerStatic(
        {
          id: 'CARGO-COIL-ACTIVE',
          name: '32t 热轧钢卷（03跨 C型钩专用）',
          type: 'bulk_container',
          zone: 'rebar_corridor',
          state: 'existing',
          cadX: SITE_LAYOUT_V4.rebar.bays[2].cadX,
          cadY: SITE_LAYOUT_V4.rebar.tracks[0].cadY,
          height: 2.16,
          headingDeg: 0,
          source: 'simulation-route',
          confidence: 'confirmed',
          notes: '32t 卧式热轧钢卷与 V 型防滑鞍座，专供 03 跨 C 型吊具联合吊装演示',
        },
        'steel-coil',
      ),
    )
    this.setStaticVisible('CARGO-COIL-ACTIVE', false)

    const steelTrackY = SITE_LAYOUT_V4.rebar.tracks[0].cadY
    const bulkTrackY = SITE_LAYOUT_V4.ash.tracks[1]?.cadY ?? SITE_LAYOUT_V4.ash.tracks[0].cadY
    const bulkWaitX = SITE_LAYOUT_V4.ash.unloadingComplexes[1]?.tipperWaitX ?? 3869.2
    result.push(
      this.registerStatic(
        {
          id: 'LOCO-STEEL-01',
          name: '东风4D双司机室内燃机车（钢材专列牵引）',
          type: 'wagon',
          zone: 'rebar_corridor',
          state: 'existing',
          cadX: SITE_LAYOUT_V4.rebar.bays[6].cadX + 3 * 16.36 + 18.73,
          cadY: steelTrackY,
          height: RAIL_TOP_Z,
          headingDeg: 0,
          source: 'simulation-route',
          confidence: 'confirmed',
          notes: '牵引货4线 7 节露天钢材平车编组进站的国产双司机室内燃机车',
        },
        'df7g-locomotive',
      ),
    )
    result.push(
      this.registerStatic(
        {
          id: 'LOCO-BULK-01',
          name: '东风4D双司机室内燃机车（散料专列牵引）',
          type: 'wagon',
          zone: 'ash_corridor',
          state: 'existing',
          cadX: bulkWaitX - 3.26 + 2 * 14.36 + 17.73,
          cadY: bulkTrackY,
          height: RAIL_TOP_Z,
          headingDeg: 0,
          source: 'simulation-route',
          confidence: 'confirmed',
          notes: '牵引货2线 8 节一车双箱（共16箱）粉煤灰集装箱专列的国产双司机室内燃机车',
        },
        'df7g-locomotive',
      ),
    )

    this.addNightSceneAccents()
    this.addSiteBuildingLabels()
    for (const planned of STATION_PLACEMENTS.filter((item) => item.state === 'planned')) {
      const entities: Cesium.Entity[] = []
      if (planned.modelKey) {
        entities.push(modelEntity(this.dataSource, planned.id, planned.modelKey, planned, 0, planned.id))
      }
      entities.push(...this.addPlannedOverlay(planned))
      const asset = { placement: planned, entities }
      this.staticAssets.set(planned.id, asset)
      result.push(asset)
    }

    // 核心大环境 GLB 最后注册，利用 CesiumJS LIFO 队列优先解码呈现全站底座、筒仓与钢筋库
    result.push(this.registerStatic(ashEnvironment, 'ash-environment'))
    result.push(this.registerStatic(rebarEnvironment, 'core-environment'))
    if (siteShell) result.push(this.registerStatic(siteShell, 'site-shell'))

    return result
  }

  getStaticAssets(): StaticSiteAsset[] {
    return [...this.staticAssets.values()]
  }

  updateStaticPose(
    id: string,
    cadX: number,
    cadY: number,
    headingDeg: number,
    height = 0,
    pitchDeg = 0,
    rollDeg = 0,
  ) {
    const asset = this.staticAssets.get(id)
    if (!asset) return
    updateEntityPosition(asset.entities[0], asset.placement, cadX, cadY, height, headingDeg, pitchDeg, rollDeg)
    if (asset.entities.length >= 3 && (id === 'CONT-BULK-01' || id === 'CONT-BULK-02' || id === 'CONT-STEEL-BUFFER-01')) {
      const isBulkActive = id === 'CONT-BULK-01'
      const leftDeg = isBulkActive ? this.activeContainerDoors.leftDoorDeg : 0
      const rightDeg = isBulkActive ? this.activeContainerDoors.rightDoorDeg : 0
      this.updateArticulatedContainerDoors(
        asset.entities[1],
        asset.entities[2],
        cadX,
        cadY,
        height,
        headingDeg,
        pitchDeg,
        rollDeg,
        leftDeg,
        rightDeg,
      )
    }
  }

  private updateArticulatedContainerDoors(
    doorLeft: Cesium.Entity,
    doorRight: Cesium.Entity,
    cadX: number,
    cadY: number,
    height: number,
    headingDeg: number,
    pitchDeg: number,
    rollDeg: number,
    leftDoorDeg: number,
    rightDoorDeg: number,
  ) {
    const rollRad = Cesium.Math.toRadians(rollDeg)
    const headRad = Cesium.Math.toRadians(headingDeg)
    const dxLocal = -3.029 * Math.cos(rollRad)
    const dzLocal = -3.029 * Math.sin(rollRad)

    const placeDoor = (doorEntity: Cesium.Entity, hingeYLocal: number, swingDeg: number) => {
      const hx = cadX + dxLocal * Math.cos(headRad) + hingeYLocal * Math.sin(headRad)
      const hy = cadY - dxLocal * Math.sin(headRad) + hingeYLocal * Math.cos(headRad)
      const hz = height + dzLocal
      const prev = DOOR_POSE_CACHE.get(doorEntity)
      if (
        prev &&
        Math.abs(prev.x - hx) < 1e-4 &&
        Math.abs(prev.y - hy) < 1e-4 &&
        Math.abs(prev.z - hz) < 1e-4 &&
        Math.abs(prev.h - headingDeg) < 1e-3 &&
        Math.abs(prev.p - pitchDeg) < 1e-3 &&
        Math.abs(prev.r - rollDeg) < 1e-3 &&
        Math.abs(prev.s - swingDeg) < 1e-3
      ) {
        return
      }
      if (prev) {
        prev.x = hx
        prev.y = hy
        prev.z = hz
        prev.h = headingDeg
        prev.p = pitchDeg
        prev.r = rollDeg
        prev.s = swingDeg
      } else {
        DOOR_POSE_CACHE.set(doorEntity, { x: hx, y: hy, z: hz, h: headingDeg, p: pitchDeg, r: rollDeg, s: swingDeg })
      }
      const pos = cadToCartesian3(hx, hy, hz)
      const qBase = orientation(pos, headingDeg, pitchDeg, rollDeg)
      Cesium.Quaternion.fromAxisAngle(Cesium.Cartesian3.UNIT_Z, Cesium.Math.toRadians(swingDeg), SCRATCH_SWING_QUAT)
      const qFinal = Cesium.Quaternion.multiply(qBase, SCRATCH_SWING_QUAT, new Cesium.Quaternion())
      if (doorEntity.position instanceof Cesium.ConstantPositionProperty) {
        doorEntity.position.setValue(pos)
      } else {
        doorEntity.position = new Cesium.ConstantPositionProperty(pos)
      }
      if (doorEntity.orientation instanceof Cesium.ConstantProperty) {
        doorEntity.orientation.setValue(qFinal)
      } else {
        doorEntity.orientation = new Cesium.ConstantProperty(qFinal)
      }
    }

    placeDoor(doorLeft, -1.219, leftDoorDeg)
    placeDoor(doorRight, 1.219, -rightDoorDeg)
  }

  setStaticVisible(id: string, visible: boolean) {
    const asset = this.staticAssets.get(id)
    if (!asset) return
    for (const entity of asset.entities) entity.show = visible
  }

  buildEquipment(definition: EquipmentDef): BuiltEquipment | null {
    const placement = getPlacement(definition.id)
    if (!placement) return null
    const def: EquipmentDef = {
      ...definition,
      cadX: placement.cadX,
      cadY: placement.cadY,
      height: placement.height ?? definition.height,
    }

    switch (placement.type) {
      case 'gantry_crane':
        return this.buildGantry(def, placement)
      case 'bridge_crane':
        return this.buildBridgeCrane(def, placement)
      case 'mobile_tipper':
        return this.buildMobileTipper(def, placement)
      case 'silo_loader':
        return this.buildSiloLoader(def, placement)
      case 'elevator':
      case 'weighbridge':
        return this.buildBeaconOnlyEquipment(def, placement, placement.height ?? 3.5)
      default:
        return null
    }
  }

  private addNativeCables(
    offsets: Array<[number, number]>,
    baseX: number,
    baseY: number,
    topZ: number,
    botZ: number,
    width: number,
  ): Cesium.Polyline[] {
    if (!this.cableCollection) return []
    return offsets.map(([dx, dy]) =>
      this.cableCollection!.add({
        positions: [
          cadToCartesian3(baseX + dx, baseY + dy, topZ),
          cadToCartesian3(baseX + dx, baseY + dy, botZ),
        ],
        width,
        material: this.cableMaterial,
      }),
    )
  }

  private updateNativeCables(
    cables: Cesium.Polyline[],
    offsets: Array<[number, number]>,
    baseX: number,
    baseY: number,
    topZ: number,
    botZ: number,
  ) {
    for (let i = 0; i < cables.length; i++) {
      const [dx, dy] = offsets[i]
      cables[i].positions = [
        cadToCartesian3(baseX + dx, baseY + dy, topZ),
        cadToCartesian3(baseX + dx, baseY + dy, botZ),
      ]
    }
  }

  private buildGantry(def: EquipmentDef, placement: AssetPlacement): BuiltEquipment {
    const frame = modelEntity(this.dataSource, `${def.id}-frame`, 'gantry-frame', placement, 0, def.id)
    const craneHeight = placement.height ?? 22
    const trolleyZ = craneHeight + 2.0
    const hoist = modelEntity(this.dataSource, `${def.id}-hoist`, 'gantry-hoist', placement, 14, def.id)
    const trolley = modelEntity(this.dataSource, `${def.id}-trolley`, 'gantry-trolley', placement, trolleyZ, def.id)
    let pose: CranePose = { gantryX: placement.cadX, gantryY: placement.cadY, trolleyOffset: 0, hoistHeight: 14 }

    const formatText = () =>
      `${def.id} · ${STATUS_NAMES[def.status] ?? def.status}\n吊具下 ${(pose.payloadTons ?? 0).toFixed(1)} t`

    const billboard = this.addStatusBillboard(
      def,
      placement.cadX,
      placement.cadY,
      trolleyZ + 6.5,
      formatText(),
      540,
    )

    const cableOffsets: Array<[number, number]> = [
      [-2.2, -0.24],
      [-2.2, 0.24],
      [2.2, -0.24],
      [2.2, 0.24],
    ]
    const topZ = trolleyZ + 0.55
    const cables = this.addNativeCables(
      cableOffsets,
      pose.gantryX,
      pose.gantryY + pose.trolleyOffset,
      topZ,
      Math.min(topZ - 0.35, pose.hoistHeight + 0.52),
      2.0,
    )

    const updatePose = (nextPose: CranePose) => {
      const changed =
        Math.abs(pose.gantryX - nextPose.gantryX) > 1e-4 ||
        Math.abs(pose.gantryY - nextPose.gantryY) > 1e-4 ||
        Math.abs(pose.trolleyOffset - nextPose.trolleyOffset) > 1e-4 ||
        Math.abs(pose.hoistHeight - nextPose.hoistHeight) > 1e-4 ||
        pose.payloadTons !== nextPose.payloadTons
      if (!changed) return
      pose = nextPose
      updateEntityPosition(frame, placement, pose.gantryX, pose.gantryY, 0)
      updateEntityPosition(trolley, placement, pose.gantryX, pose.gantryY + pose.trolleyOffset, trolleyZ)
      updateEntityPosition(hoist, placement, pose.gantryX, pose.gantryY + pose.trolleyOffset, pose.hoistHeight)
      this.updateNativeCables(
        cables,
        cableOffsets,
        pose.gantryX,
        pose.gantryY + pose.trolleyOffset,
        topZ,
        Math.min(topZ - 0.35, pose.hoistHeight + 0.52),
      )
      billboard.sync(pose.gantryX, pose.gantryY + pose.trolleyOffset * 0.4, trolleyZ + 6.5, formatText(), def.status)
    }

    return {
      def,
      entities: [frame, trolley, hoist, billboard.entity],
      setStatus: (status) => {
        if (def.status === status) return
        def.status = status
        billboard.sync(pose.gantryX, pose.gantryY + pose.trolleyOffset * 0.4, trolleyZ + 6.5, formatText(), status)
      },
      setLabelText: (text) => {
        billboard.setOverride(text)
        billboard.sync(pose.gantryX, pose.gantryY + pose.trolleyOffset * 0.4, trolleyZ + 6.5, formatText(), def.status)
      },
      updatePose,
    }
  }

  private buildBridgeCrane(def: EquipmentDef, placement: AssetPlacement): BuiltEquipment {
    const railZ = placement.height ?? 13.0
    const isChook = placement.modelKey === 'bridge-crane-chook'
    const isMech = def.id.startsWith('BC-MECH-')
    const scaleFactor = placement.scale ?? 1
    const hoistKey = isChook ? 'bridge-hoist-chook' : 'bridge-hoist-magnet'
    const frame = modelEntity(this.dataSource, `${def.id}-frame`, 'bridge-frame', placement, railZ, def.id)
    const trolleyZ = railZ + 2.2 * scaleFactor
    const initHoistZ = isMech ? 6.2 : 7.5
    const trolley = modelEntity(this.dataSource, `${def.id}-trolley`, 'bridge-trolley', placement, trolleyZ, def.id)
    const hoist = modelEntity(this.dataSource, `${def.id}-hoist`, hoistKey, placement, initHoistZ, def.id)
    const jawFront = !isChook
      ? modelEntity(
          this.dataSource,
          `${def.id}-jaw-front`,
          'bridge-jaw-front',
          { ...placement, cadY: placement.cadY - 0.44 },
          initHoistZ - 0.22,
          def.id,
        )
      : null
    const jawRear = !isChook
      ? modelEntity(
          this.dataSource,
          `${def.id}-jaw-rear`,
          'bridge-jaw-rear',
          { ...placement, cadY: placement.cadY + 0.44 },
          initHoistZ - 0.22,
          def.id,
        )
      : null

    let pose: BridgeCranePose = {
      cadX: placement.cadX,
      bridgeY: placement.cadY,
      trolleyOffsetX: 0,
      hoistHeight: initHoistZ,
      grabOpen: 0,
    }

    const formatText = () =>
      `${def.id} · ${STATUS_NAMES[def.status] ?? def.status}\n${
        pose.payloadTons && pose.payloadTons > 0
          ? `抱爪抓取 ${pose.payloadTons.toFixed(1)}t`
          : isChook
            ? isMech
              ? '50t 机电库桥吊'
              : '32t C型卷材抓具'
            : (pose.grabOpen ?? 0) > 0.35
              ? '20t 抱爪张开对位'
              : '20t 液压抱爪抓具'
      }`

    const showTag = def.id === 'BC-01' || def.id === 'BC-03' || def.id === 'BC-07' || def.id === 'BC-13'
    const labelZ = isMech ? railZ + 2.8 : railZ + 4.8
    const billboard = this.addStatusBillboard(
      def,
      placement.cadX,
      placement.cadY,
      labelZ,
      formatText(),
      showTag ? 420 : isMech ? 140 : 180,
    )

    const bcCableOffsets: Array<[number, number]> = isChook
      ? [
          [-0.35 * scaleFactor, -0.22 * scaleFactor],
          [0.35 * scaleFactor, 0.22 * scaleFactor],
        ]
      : [
          [-2.1, -0.18],
          [-2.1, 0.18],
          [2.1, -0.18],
          [2.1, 0.18],
        ]
    const topZ = railZ + 2.55 * scaleFactor
    const cables = this.addNativeCables(
      bcCableOffsets,
      pose.cadX + pose.trolleyOffsetX,
      pose.bridgeY,
      topZ,
      Math.min(topZ - 0.3, pose.hoistHeight + 0.5),
      1.8,
    )

    const updateBridgePose = (nextPose: BridgeCranePose) => {
      const changed =
        Math.abs(pose.cadX - nextPose.cadX) > 1e-4 ||
        Math.abs(pose.bridgeY - nextPose.bridgeY) > 1e-4 ||
        Math.abs(pose.trolleyOffsetX - nextPose.trolleyOffsetX) > 1e-4 ||
        Math.abs(pose.hoistHeight - nextPose.hoistHeight) > 1e-4 ||
        Math.abs((pose.grabOpen ?? 0) - (nextPose.grabOpen ?? 0)) > 1e-3 ||
        pose.payloadTons !== nextPose.payloadTons
      if (!changed) return
      pose = nextPose
      const hx = pose.cadX + pose.trolleyOffsetX
      const openDeg = Math.max(0, Math.min(1, pose.grabOpen ?? 0)) * 32
      updateEntityPosition(frame, placement, pose.cadX, pose.bridgeY, railZ)
      updateEntityPosition(trolley, placement, hx, pose.bridgeY, trolleyZ)
      updateEntityPosition(hoist, placement, hx, pose.bridgeY, pose.hoistHeight)
      if (jawFront && jawRear) {
        updateEntityPosition(jawFront, placement, hx, pose.bridgeY - 0.44, pose.hoistHeight - 0.22, placement.headingDeg, openDeg, 0)
        updateEntityPosition(jawRear, placement, hx, pose.bridgeY + 0.44, pose.hoistHeight - 0.22, placement.headingDeg, -openDeg, 0)
      }
      this.updateNativeCables(
        cables,
        bcCableOffsets,
        hx,
        pose.bridgeY,
        topZ,
        Math.min(topZ - 0.3, pose.hoistHeight + 0.5),
      )
      billboard.sync(hx, pose.bridgeY, labelZ, formatText(), def.status)
    }

    const extraJawEntities = jawFront && jawRear ? [jawFront, jawRear] : []
    return {
      def,
      entities: [frame, trolley, hoist, ...extraJawEntities, billboard.entity],
      setStatus: (status) => {
        if (def.status === status) return
        def.status = status
        billboard.sync(pose.cadX + pose.trolleyOffsetX, pose.bridgeY, labelZ, formatText(), status)
      },
      setLabelText: (text) => {
        billboard.setOverride(text)
        billboard.sync(pose.cadX + pose.trolleyOffsetX, pose.bridgeY, labelZ, formatText(), def.status)
      },
      updateBridgePose,
    }
  }

  private buildMobileTipper(def: EquipmentDef, placement: AssetPlacement): BuiltEquipment {
    const frame = modelEntity(this.dataSource, `${def.id}-frame`, 'tipper-frame', placement, 0, def.id)
    const pivotX = placement.cadX - 3.029
    const pivotY = placement.cadY
    const pivotZ = 1.76
    const pivotPos = cadToCartesian3(pivotX, pivotY, pivotZ)
    const pivotQuat = orientation(pivotPos, placement.headingDeg)
    const cradle = this.dataSource.entities.add({
      id: `${def.id}-cradle`,
      position: new Cesium.ConstantPositionProperty(pivotPos),
      orientation: new Cesium.ConstantProperty(pivotQuat),
      model: {
        uri: getModel('tipper-cradle').modelUrl,
        scale: 1,
        minimumPixelSize: 18,
        maximumScale: 1,
        imageBasedLightingFactor: DEFAULT_IBL_FACTOR,
        lightColor: DEFAULT_MODEL_LIGHT_COLOR,
      },
      properties: { parent: def.id, type: def.type, name: def.name },
    })
    const claws = this.dataSource.entities.add({
      id: `${def.id}-claws`,
      position: new Cesium.ConstantPositionProperty(pivotPos),
      orientation: new Cesium.ConstantProperty(pivotQuat),
      model: {
        uri: getModel('tipper-claws').modelUrl,
        scale: 1,
        minimumPixelSize: 14,
        maximumScale: 1,
        imageBasedLightingFactor: DEFAULT_IBL_FACTOR,
        lightColor: DEFAULT_MODEL_LIGHT_COLOR,
      },
      properties: { parent: def.id, type: def.type, name: `${def.name}·西端门解锁机构` },
    })

    let pose: TipperPose = {
      cadX: placement.cadX,
      cadY: placement.cadY,
      tiltDeg: 0,
      clampLocked: true,
      pinExtracted: false,
      leftDoorDeg: 0,
      rightDoorDeg: 0,
    }
    const isPrimaryTipper = Number(def.id.slice(-2)) <= 4
    // 南轨(01..04)与北轨(05..08)标牌高度错开，彻底消除近景标签叠字
    const labelZ = isPrimaryTipper ? 8.0 : 11.4
    const labelYOffset = isPrimaryTipper ? -2.8 : 2.2

    const formatText = () => {
      if (pose.stageLabel) return `${def.id} · ${pose.stageLabel}`
      const tiltInfo =
        pose.tiltDeg > 0.5
          ? `\n顺轨前倾 ${Math.round(pose.tiltDeg)}°${
              (pose.leftDoorDeg ?? 0) > 20
                ? ' · 西端门开启卸入42m³料斗'
                : pose.clampLocked !== false
                  ? ' · 液压锁紧'
                  : ''
            }${pose.vibrating ? ' · 助流清仓' : ''}`
          : ''
      return `${def.id} · ${STATUS_NAMES[def.status] ?? def.status}${tiltInfo}`
    }

    const billboard = this.addStatusBillboard(
      def,
      placement.cadX,
      placement.cadY + labelYOffset,
      labelZ,
      formatText(),
      isPrimaryTipper ? 380 : 165,
    )

    const updateTipperPose = (nextPose: TipperPose) => {
      pose = nextPose
      const vibDeg = pose.vibrating ? Math.sin(performance.now() * 0.06) * 0.65 : 0
      const effTilt = pose.tiltDeg + vibDeg
      const rad = Cesium.Math.toRadians(effTilt)
      updateEntityPosition(frame, placement, pose.cadX, pose.cadY, 0)
      updateEntityPosition(cradle, placement, pose.cadX - 3.029, pose.cadY, pivotZ, placement.headingDeg, 0, effTilt)

      const clawReleaseOffset = pose.clampLocked === false ? -0.18 : 0
      const clawX = pose.cadX - 3.029 + clawReleaseOffset * Math.cos(rad)
      const clawZ = pivotZ + clawReleaseOffset * Math.sin(rad)
      updateEntityPosition(claws, placement, clawX, pose.cadY, clawZ, placement.headingDeg, 0, effTilt)

      billboard.sync(pose.cadX, pose.cadY + labelYOffset, labelZ, formatText(), def.status)

      if (def.id === 'TIPPER-02' || def.id === 'TIPPER-01') {
        if (def.id === 'TIPPER-02' || (pose.leftDoorDeg ?? 0) > 0 || (pose.rightDoorDeg ?? 0) > 0) {
          this.activeContainerDoors = {
            leftDoorDeg: pose.leftDoorDeg ?? 0,
            rightDoorDeg: pose.rightDoorDeg ?? 0,
          }
        }
      }
    }

    return {
      def,
      entities: [frame, cradle, claws, billboard.entity],
      setStatus: (status) => {
        if (def.status === status) return
        def.status = status
        billboard.sync(pose.cadX, pose.cadY + labelYOffset, labelZ, formatText(), status)
      },
      setLabelText: (text) => {
        billboard.setOverride(text)
        billboard.sync(pose.cadX, pose.cadY + labelYOffset, labelZ, formatText(), def.status)
      },
      updateTipperPose,
    }
  }

  private buildSiloLoader(def: EquipmentDef, placement: AssetPlacement): BuiltEquipment {
    const spoutZ = placement.height ?? 5.5
    const head = modelEntity(this.dataSource, `${def.id}-head`, 'silo-loader-head', placement, spoutZ, def.id)
    let pose: SiloLoaderPose = { cadX: placement.cadX, cadY: placement.cadY, spoutHeight: spoutZ, active: false }

    const formatText = () =>
      `${def.id} · ${
        pose.active && pose.targetTons
          ? `定量装车 ${(pose.loadedTons ?? 0).toFixed(1)}/${pose.targetTons}t`
          : STATUS_NAMES[def.status] ?? def.status
      }`

    const billboard = this.addStatusBillboard(def, placement.cadX, placement.cadY, 14.5, formatText(), 280)

    const updateLoaderPose = (nextPose: SiloLoaderPose) => {
      const changed =
        Math.abs(pose.cadX - nextPose.cadX) > 1e-4 ||
        Math.abs(pose.cadY - nextPose.cadY) > 1e-4 ||
        Math.abs(pose.spoutHeight - nextPose.spoutHeight) > 1e-4 ||
        pose.active !== nextPose.active ||
        pose.loadedTons !== nextPose.loadedTons
      if (!changed) return
      pose = nextPose
      updateEntityPosition(head, placement, pose.cadX, pose.cadY, pose.spoutHeight)
      billboard.sync(pose.cadX, pose.cadY, 14.5, formatText(), def.status)
    }

    return {
      def,
      entities: [head, billboard.entity],
      setStatus: (status) => {
        if (def.status === status) return
        def.status = status
        billboard.sync(pose.cadX, pose.cadY, 14.5, formatText(), status)
      },
      setLabelText: (text) => {
        billboard.setOverride(text)
        billboard.sync(pose.cadX, pose.cadY, 14.5, formatText(), def.status)
      },
      updateLoaderPose,
    }
  }

  private buildBeaconOnlyEquipment(def: EquipmentDef, placement: AssetPlacement, height: number): BuiltEquipment {
    // 精模 ash-core / site-shell 已自带 40m 提升机与 100t 汽车衡实体；
    // 拾取体常态设为极低透明无边框（彻底消除套在精模外面的半透明大绿盒穿模与 Z-fighting），仅故障时显示外扩红线框。
    const isElevator = placement.type === 'elevator'
    const boxDims = isElevator ? new Cesium.Cartesian3(4.5, 4.5, height) : new Cesium.Cartesian3(18.6, 4.8, 1.4)
    const boxCenterZ = isElevator ? height / 2 : 0.72
    const boxPos = cadToCartesian3(placement.cadX, placement.cadY, boxCenterZ)
    const isFault = def.status === 'fault'
    const pickVolume = this.dataSource.entities.add({
      id: `${def.id}-pickbox`,
      position: new Cesium.ConstantPositionProperty(boxPos),
      orientation: new Cesium.ConstantProperty(
        Cesium.Transforms.headingPitchRollQuaternion(
          boxPos,
          new Cesium.HeadingPitchRoll(Cesium.Math.toRadians(placement.headingDeg), 0, 0),
        ),
      ),
      box: {
        dimensions: boxDims,
        material: isFault ? new Cesium.ColorMaterialProperty(statusColor(def.status).withAlpha(0.16)) : PICKBOX_IDLE_MATERIAL,
        outline: isFault,
        outlineColor: new Cesium.ConstantProperty(statusColor(def.status).withAlpha(0.88)),
      },
      properties: { parent: def.id, type: def.type, name: def.name },
    })

    const labelZ = isElevator ? height + 2.6 : 4.2
    const formatText = () => `${def.id} · ${STATUS_NAMES[def.status] ?? def.status}`
    const billboard = this.addStatusBillboard(def, placement.cadX, placement.cadY, labelZ, formatText(), 340)

    return {
      def,
      entities: [pickVolume, billboard.entity],
      setStatus: (status) => {
        if (def.status === status) return
        def.status = status
        const fault = status === 'fault'
        if (pickVolume.box) {
          pickVolume.box.material = fault
            ? new Cesium.ColorMaterialProperty(statusColor(status).withAlpha(0.16))
            : PICKBOX_IDLE_MATERIAL
          pickVolume.box.outline = new Cesium.ConstantProperty(fault)
          if (fault) {
            pickVolume.box.outlineColor = new Cesium.ConstantProperty(statusColor(status).withAlpha(0.88))
          }
        }
        billboard.sync(placement.cadX, placement.cadY, labelZ, formatText(), status)
      },
      setLabelText: (text) => {
        billboard.setOverride(text)
        billboard.sync(placement.cadX, placement.cadY, labelZ, formatText(), def.status)
      },
    }
  }

  private addStatusBillboard(
    def: EquipmentDef,
    initCadX: number,
    initCadY: number,
    initHeight: number,
    initText: string,
    maxDistance = 540,
  ): StatusBillboardHandle {
    let overrideText: string | null = null
    let lastX = initCadX
    let lastY = initCadY
    let lastZ = initHeight
    let lastText = initText
    let lastStatus: DeviceStatusCode = def.status

    const entity = this.dataSource.entities.add({
      id: `${def.id}-billboard`,
      position: new Cesium.ConstantPositionProperty(cadToCartesian3(initCadX, initCadY, initHeight)),
      label: {
        text: new Cesium.ConstantProperty(initText),
        font: '600 12px Microsoft YaHei',
        fillColor: new Cesium.ConstantProperty(brightStatusColor(def.status)),
        backgroundColor: Cesium.Color.fromCssColorString('#061529').withAlpha(0.84),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(8, 5),
        outlineColor: Cesium.Color.fromCssColorString('#020A17'),
        outlineWidth: 2,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        verticalOrigin: Cesium.VerticalOrigin.BOTTOM,
        // 合理深度测试距离（85m），近景不遮挡、远景不穿透 33m 筒仓造成前景叠字
        disableDepthTestDistance: 85,
        distanceDisplayCondition: new Cesium.DistanceDisplayCondition(0, maxDistance),
      },
      properties: { parent: def.id, type: def.type },
    })

    return {
      entity,
      setOverride: (txt: string) => {
        overrideText = txt || null
      },
      sync: (cadX: number, cadY: number, height: number, defaultText: string, status: DeviceStatusCode) => {
        if (Math.abs(cadX - lastX) > 0.02 || Math.abs(cadY - lastY) > 0.02 || Math.abs(height - lastZ) > 0.02) {
          lastX = cadX
          lastY = cadY
          lastZ = height
          if (entity.position instanceof Cesium.ConstantPositionProperty) {
            entity.position.setValue(cadToCartesian3(cadX, cadY, height))
          } else {
            entity.position = new Cesium.ConstantPositionProperty(cadToCartesian3(cadX, cadY, height))
          }
        }
        const nextText = overrideText ?? defaultText
        if (nextText !== lastText && entity.label) {
          lastText = nextText
          if (entity.label.text instanceof Cesium.ConstantProperty) {
            entity.label.text.setValue(nextText)
          } else {
            entity.label.text = new Cesium.ConstantProperty(nextText)
          }
        }
        if (status !== lastStatus && entity.label) {
          lastStatus = status
          const nextColor = brightStatusColor(status)
          if (entity.label.fillColor instanceof Cesium.ConstantProperty) {
            entity.label.fillColor.setValue(nextColor)
          } else {
            entity.label.fillColor = new Cesium.ConstantProperty(nextColor)
          }
        }
      },
    }
  }

  private registerStatic(placement: AssetPlacement, modelKey: string): StaticSiteAsset {
    const defaultH = placement.height ?? (placement.type === 'wagon' ? RAIL_TOP_Z : 0)
    const entities = [modelEntity(this.dataSource, placement.id, modelKey, placement, defaultH)]
    if (modelKey === 'bulk-container') {
      const doorLeft = modelEntity(
        this.dataSource,
        `${placement.id}-door-l`,
        'bulk-container-door-l',
        placement,
        defaultH,
        placement.id,
      )
      const doorRight = modelEntity(
        this.dataSource,
        `${placement.id}-door-r`,
        'bulk-container-door-r',
        placement,
        defaultH,
        placement.id,
      )
      entities.push(doorLeft, doorRight)
      this.updateArticulatedContainerDoors(
        doorLeft,
        doorRight,
        placement.cadX,
        placement.cadY,
        defaultH,
        placement.headingDeg,
        0,
        0,
        0,
        0,
      )
    }
    if (placement.state === 'planned') entities.push(...this.addPlannedOverlay(placement))
    const asset = { placement, entities }
    this.staticAssets.set(placement.id, asset)
    return asset
  }

  private addNightSceneAccents(): void {
    const mastLight = Cesium.Color.fromCssColorString('#FFE6A3')
    const accents: Array<{ id: string; cadX: number; cadY: number; height: number; color: Cesium.Color; size?: number; nightSize?: number; pool?: boolean }> = [
      { id: 'NIGHT-MAST-01', cadX: 3515, cadY: 1604, height: 24.4, color: mastLight, size: 0.9, nightSize: 2.8, pool: true },
      { id: 'NIGHT-MAST-02', cadX: 3760, cadY: 1604, height: 24.4, color: mastLight, size: 0.9, nightSize: 2.8, pool: true },
      { id: 'NIGHT-MAST-03', cadX: 4012, cadY: 1602, height: 24.4, color: mastLight, size: 0.9, nightSize: 2.8, pool: true },
      { id: 'NIGHT-MAST-04', cadX: 4280, cadY: 1604, height: 24.4, color: mastLight, size: 0.9, nightSize: 2.8, pool: true },
      { id: 'NIGHT-MAST-05', cadX: 3515, cadY: 1736, height: 24.4, color: mastLight, size: 0.9, nightSize: 2.8, pool: true },
      { id: 'NIGHT-MAST-06', cadX: 3780, cadY: 1736, height: 24.4, color: mastLight, size: 0.9, nightSize: 2.8, pool: true },
      { id: 'NIGHT-MAST-07', cadX: 3985, cadY: 1768, height: 24.4, color: mastLight, size: 0.9, nightSize: 2.8, pool: true },
      { id: 'NIGHT-MAST-08', cadX: 4345, cadY: 1604, height: 24.4, color: mastLight, size: 0.9, nightSize: 2.8, pool: true },
    ]

    for (const accent of accents) {
      const baseR = accent.size ?? 0.44
      const nightR = accent.nightSize ?? baseR * 2.5
      const entity = this.dataSource.entities.add({
        id: accent.id,
        show: false,
        position: cadToCartesian3(accent.cadX, accent.cadY, accent.height),
        ellipsoid: {
          radii: new Cesium.Cartesian3(baseR, baseR, baseR),
          material: new Cesium.ColorMaterialProperty(accent.color.withAlpha(0.92)),
        },
        properties: { type: 'night_light', parent: 'ENV-CORE-01', state: 'existing' },
      })
      this.nightAccentEntities.push({ entity, baseRadius: baseR, nightRadius: nightR })

      if (accent.pool) {
        const poolEntity = this.dataSource.entities.add({
          id: `${accent.id}-POOL`,
          show: false,
          position: cadToCartesian3(accent.cadX, accent.cadY, 0.08),
          cylinder: {
            length: 0.06,
            topRadius: 14,
            bottomRadius: 18,
            material: new Cesium.ColorMaterialProperty(mastLight.withAlpha(0.06)),
          },
          properties: { type: 'night_light_pool', parent: 'ENV-CORE-01', state: 'existing' },
        })
        this.nightAccentEntities.push({ entity: poolEntity, baseRadius: 14, nightRadius: 18, isNightPool: true })
      }
    }
  }

  setLightingAccentMode(preset: 'daylight' | 'dusk' | 'night'): void {
    const isNight = preset === 'night'
    const isDusk = preset === 'dusk'
    for (const item of this.nightAccentEntities) {
      if (item.isNightPool) {
        item.entity.show = isNight || isDusk
        if (item.entity.cylinder) {
          item.entity.cylinder.material = new Cesium.ColorMaterialProperty(
            Cesium.Color.fromCssColorString(isNight ? '#FFE08A' : '#FFB86C').withAlpha(isNight ? 0.075 : 0.04),
          )
        }
      } else if (item.entity.ellipsoid) {
        item.entity.show = isNight || isDusk
        const r = isNight ? item.nightRadius : isDusk ? (item.baseRadius + item.nightRadius) * 0.52 : item.baseRadius
        item.entity.ellipsoid.radii = new Cesium.ConstantProperty(new Cesium.Cartesian3(r, r, r))
      }
    }
  }

  private addSiteBuildingLabels(): void {
    const buildings = (cadBuildingsV54.buildings ?? []) as Array<{
      id: string
      name: string
      state: string
      heightM: number
      cadX: number
      cadY: number
    }>
    for (const b of buildings) {
      if (b.state === 'planned') continue
      const labelZ = Math.max(4.5, (b.heightM ?? 5.0) + 3.2)
      this.dataSource.entities.add({
        id: `BLDG-LABEL-${b.id}`,
        position: cadToCartesian3(b.cadX, b.cadY, labelZ),
        label: {
          text: b.name,
          font: '600 12px Microsoft YaHei',
          fillColor: Cesium.Color.fromCssColorString('#E2F4FF'),
          outlineColor: Cesium.Color.fromCssColorString('#04101E'),
          outlineWidth: 2,
          style: Cesium.LabelStyle.FILL_AND_OUTLINE,
          backgroundColor: Cesium.Color.fromCssColorString('#06192C').withAlpha(0.76),
          showBackground: true,
          backgroundPadding: new Cesium.Cartesian2(6, 3),
          verticalOrigin: Cesium.VerticalOrigin.BOTTOM,
          scaleByDistance: new Cesium.NearFarScalar(160, 1.0, 920, 0.72),
          distanceDisplayCondition: new Cesium.DistanceDisplayCondition(115, 960),
          disableDepthTestDistance: 120,
        },
        properties: { parent: b.id, type: 'site_building', name: b.name },
      })
    }
  }

  private addPlannedOverlay(placement: AssetPlacement): Cesium.Entity[] {
    const zone = getZone(placement.zone)
    const points = [...zone.polygon.points, zone.polygon.points[0]].map(([x, y]) => cadToCartesian3(x, y, 0.5))
    const boundary = this.dataSource.entities.add({
      id: `${placement.id}-boundary`,
      polyline: {
        positions: points,
        width: 2.2,
        material: new Cesium.PolylineDashMaterialProperty({
          color: Cesium.Color.fromCssColorString('#52D9FF').withAlpha(0.92),
          dashLength: 18,
        }),
      },
      properties: { parent: placement.id, type: placement.type, state: 'planned' },
    })
    const label = this.dataSource.entities.add({
      id: `${placement.id}-label`,
      position: cadToCartesian3(placement.cadX, placement.cadY, 17.5),
      label: {
        text: `规划缓建 · ${placement.name.split('（')[0]}`,
        font: '600 12px Microsoft YaHei',
        fillColor: Cesium.Color.fromCssColorString('#8CE9FF'),
        outlineColor: Cesium.Color.fromCssColorString('#04101E'),
        outlineWidth: 2,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        backgroundColor: Cesium.Color.fromCssColorString('#061D30').withAlpha(0.84),
        showBackground: true,
        backgroundPadding: new Cesium.Cartesian2(7, 3),
        verticalOrigin: Cesium.VerticalOrigin.BOTTOM,
        scaleByDistance: new Cesium.NearFarScalar(160, 1.0, 920, 0.74),
        distanceDisplayCondition: new Cesium.DistanceDisplayCondition(115, 960),
        disableDepthTestDistance: 120,
      },
      properties: { parent: placement.id, type: placement.type, state: 'planned' },
    })
    return [boundary, label]
  }
}
