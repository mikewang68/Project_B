import * as Cesium from 'cesium'
import { cadToCartesian3 } from './geo'
import { SITE_LAYOUT_V4 } from './siteLayoutV4'

export type CameraPresetId =
  | 'overview'
  | 'gantry'
  | 'rebar'
  | 'route'
  | 'processing'
  | 'steel'
  | 'ash'
  | 'tipper'
  | 'loader'
  | 'weighbridge'

interface CameraPreset {
  cadX: number
  cadY: number
  cadZ?: number
  radius: number
  headingDeg: number
  pitchDeg: number
  range: number
}

export interface CameraFocusTarget {
  cadX: number
  cadY: number
  cadZ?: number
  radius?: number
  headingDeg?: number
  pitchDeg?: number
  range?: number
  durationSec?: number
  tag?: string
}

export interface CameraTrackTarget {
  cadX: number
  cadY: number
  cadZ?: number
  headingDeg: number
  pitchDeg: number
  range: number
  smoothing?: number
  tag?: string
}

const CAMERA_PRESETS: Record<CameraPresetId, CameraPreset> = {
  // Whole-station overview calibrated from B项目场站平面图.dwg (local X:3310..4584, Y:1487..1873)
  overview: {
    cadX: SITE_LAYOUT_V4.siteShellCenter.cadX,
    cadY: 1625,
    radius: 680,
    headingDeg: -22,
    pitchDeg: -52,
    range: 980,
  },
  // Steel transfer interface: 40t gantry crane (CR-02) handing off into indoor rebar warehouse bay 07
  gantry: {
    cadX: SITE_LAYOUT_V4.rebar.gantries[1].cadX,
    cadY: 1662,
    radius: 38,
    headingDeg: -42,
    pitchDeg: -26,
    range: 195,
  },
  // Indoor bridge crane bay inspection (20t magnetic / 32t C-hook, 13 bays)
  rebar: {
    cadX: SITE_LAYOUT_V4.rebar.bays[6].cadX,
    cadY: SITE_LAYOUT_V4.rebar.bays[6].cadY,
    radius: 34,
    headingDeg: 18,
    pitchDeg: -38,
    range: 145,
  },
  route: {
    cadX: 3920,
    cadY: 1605,
    radius: 260,
    headingDeg: -16,
    pitchDeg: -56,
    range: 540,
  },
  processing: {
    cadX: 3700,
    cadY: 1826,
    radius: 85,
    headingDeg: 16,
    pitchDeg: -46,
    range: 260,
  },
  steel: {
    cadX: 3751,
    cadY: 1682,
    radius: 135,
    headingDeg: -28,
    pitchDeg: -48,
    range: 360,
  },
  // Bulk cement/fly-ash line: 40 x 3000T silos + 4 unloading complexes + 3 bulk gantries
  ash: {
    cadX: 3893,
    cadY: 1545,
    radius: 170,
    headingDeg: -12,
    pitchDeg: -46,
    range: 420,
  },
  // Close-up: Elevated CAD A-A Section View of Module 2 Fly-Ash Tilter (`75°` forward tilt into 42m³ hopper + baghouse + screw return, looking cleanly over Track H2 train containers)
  tipper: {
    cadX: 3853.2,
    cadY: 1526.0,
    cadZ: 5.2,
    radius: 18,
    headingDeg: 14,
    pitchDeg: -31,
    range: 42,
  },
  // Close-up: Transverse reverse-in Tanker Truck loading under SILO-09 (Fly-Ash I, 12-column clear base)
  loader: {
    cadX: SITE_LAYOUT_V4.ash.silos[8].cadX,
    cadY: SITE_LAYOUT_V4.ash.silos[8].cadY + 1.0,
    cadZ: 3.6,
    radius: 16,
    headingDeg: 156,
    pitchDeg: -16,
    range: 42,
  },
  // East gate: 2 x 100t CAD-angled truck weighbridges, freight office, electromechanical warehouse
  weighbridge: {
    cadX: 4554,
    cadY: 1612,
    cadZ: 2.0,
    radius: 36,
    headingDeg: -48,
    pitchDeg: -28,
    range: 120,
  },
}

export function releaseCameraTrack(viewer: Cesium.Viewer): void {
  if (!Cesium.Matrix4.equals(viewer.camera.transform, Cesium.Matrix4.IDENTITY)) {
    viewer.camera.lookAtTransform(Cesium.Matrix4.IDENTITY)
  }
}

const SCRATCH_TRACK_HPR = new Cesium.HeadingPitchRange()

export function trackCadPoint(viewer: Cesium.Viewer, target: CameraTrackTarget): void {
  if ((viewer.camera as unknown as { _currentFlight?: unknown })._currentFlight) {
    viewer.camera.cancelFlight()
  }
  const center = cadToCartesian3(target.cadX, target.cadY, target.cadZ ?? 2.2)
  SCRATCH_TRACK_HPR.heading = Cesium.Math.toRadians(target.headingDeg)
  SCRATCH_TRACK_HPR.pitch = Cesium.Math.toRadians(target.pitchDeg)
  SCRATCH_TRACK_HPR.range = target.range
  viewer.camera.lookAt(center, SCRATCH_TRACK_HPR)
  viewer.scene.requestRender()
}

export function flyToCameraPreset(viewer: Cesium.Viewer, id: CameraPresetId, duration = 0): void {
  const preset = CAMERA_PRESETS[id]
  releaseCameraTrack(viewer)
  viewer.camera.cancelFlight()
  viewer.camera.flyToBoundingSphere(
    new Cesium.BoundingSphere(cadToCartesian3(preset.cadX, preset.cadY, preset.cadZ ?? 0), preset.radius),
    {
      duration,
      offset: new Cesium.HeadingPitchRange(
        Cesium.Math.toRadians(preset.headingDeg),
        Cesium.Math.toRadians(preset.pitchDeg),
        preset.range,
      ),
    },
  )
  viewer.scene.requestRender()
}

export function focusCadPoint(viewer: Cesium.Viewer, target: CameraFocusTarget): void {
  releaseCameraTrack(viewer)
  viewer.camera.cancelFlight()
  viewer.camera.flyToBoundingSphere(
    new Cesium.BoundingSphere(cadToCartesian3(target.cadX, target.cadY, target.cadZ ?? 4), target.radius ?? 22),
    {
      duration: target.durationSec ?? 0.9,
      offset: new Cesium.HeadingPitchRange(
        Cesium.Math.toRadians(target.headingDeg ?? -34),
        Cesium.Math.toRadians(target.pitchDeg ?? -24),
        target.range ?? 118,
      ),
    },
  )
  viewer.scene.requestRender()
}
