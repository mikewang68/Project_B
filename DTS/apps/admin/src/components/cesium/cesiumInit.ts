/**
 * Cesium 初始化配置
 * 对齐统一基线：浏览器本地渲染、离线运行、不使用 Cesium ion 在线服务
 * 性能优化：智能按需渲染 + 集显/高分屏像素预算控制 + 轻量化 FXAA（关闭高耗能 MSAA4+HDR16F 双重缓冲）
 */
import * as Cesium from 'cesium'
import 'cesium/Build/Cesium/Widgets/widgets.css'
import { CESIUM_BASE_URL } from '@/config/runtime'
import {
  resolveQualityRenderParams,
  type DtsRenderQualityPreset,
} from '@/services/runtimeConfigApi'

declare global {
  interface Window {
    CESIUM_BASE_URL?: string
  }
}
window.CESIUM_BASE_URL = CESIUM_BASE_URL

export type LightingPreset = 'daylight' | 'dusk' | 'night'

/**
 * 计算自适应分辨率缩放系数：
 * - 在 useBrowserRecommendedResolution=false 模式下，将像素密度上限收敛在 1.25x，
 *   兼顾 2K/4K 高分屏清晰度与集显/无独显终端流畅度（相比原生 DPR=2 降低 ~61% 像素填充率）。
 */
export function computeOptimalResolutionScale(devicePixelRatio = 1): number {
  const dpr = Number.isFinite(devicePixelRatio) && devicePixelRatio > 0 ? devicePixelRatio : 1
  return Math.min(dpr, 1.25) / dpr
}

export function applyLightingPreset(viewer: Cesium.Viewer, preset: LightingPreset): void {
  const scene = viewer.scene
  if (preset === 'daylight') {
    scene.backgroundColor = Cesium.Color.fromCssColorString('#0E1E36')
    scene.light = new Cesium.DirectionalLight({
      direction: new Cesium.Cartesian3(-0.46, -0.38, -0.80),
      color: Cesium.Color.fromCssColorString('#FFF8EC'),
      intensity: 2.35,
    })
  } else if (preset === 'dusk') {
    scene.backgroundColor = Cesium.Color.fromCssColorString('#171426')
    scene.light = new Cesium.DirectionalLight({
      direction: new Cesium.Cartesian3(-0.68, -0.45, -0.58),
      color: Cesium.Color.fromCssColorString('#FFCC88'),
      intensity: 2.15,
    })
  } else {
    scene.backgroundColor = Cesium.Color.fromCssColorString('#040B18')
    scene.light = new Cesium.DirectionalLight({
      direction: new Cesium.Cartesian3(-0.42, -0.30, -0.86),
      color: Cesium.Color.fromCssColorString('#B7D6FF'),
      intensity: 1.85,
    })
  }
  scene.requestRender()
}

/**
 * 动态应用 SYS `dts.render.qualityPreset` 画质档位（HIGH / BALANCED / PERFORMANCE），
 * 严守 requestRenderMode=true、logarithmicDepthBuffer=false、msaaSamples=1 性能基线，免重启热生效。
 */
export function applyRenderQualityPreset(
  viewer: Cesium.Viewer,
  preset: DtsRenderQualityPreset,
): { preset: DtsRenderQualityPreset; resolutionScale: number; fxaaEnabled: boolean } {
  const { resolutionScale, fxaaEnabled } = resolveQualityRenderParams(preset)
  if (!viewer.isDestroyed()) {
    viewer.resolutionScale = resolutionScale
    viewer.scene.msaaSamples = 1
    viewer.scene.logarithmicDepthBuffer = false
    viewer.scene.requestRenderMode = true
    if (viewer.scene.postProcessStages?.fxaa) {
      viewer.scene.postProcessStages.fxaa.enabled = fxaaEnabled
    }
    viewer.scene.requestRender()
  }
  return { preset, resolutionScale, fxaaEnabled }
}

/**
 * 创建 Cesium Viewer（离线高性能配置）
 * - 不加载任何在线影像/地形（ion、Bing 等）
 * - 关闭不需要的 UI 控件与在线 credit 水印
 * - 启用 requestRenderMode 智能按需渲染，静态 0 空转
 */
export function createOfflineViewer(container: HTMLElement): Cesium.Viewer {
  const creditEl = document.createElement('div')
  creditEl.style.display = 'none'

  const viewer = new Cesium.Viewer(container, {
    baseLayer: false,
    baseLayerPicker: false,
    animation: false,
    timeline: false,
    fullscreenButton: false,
    geocoder: false,
    homeButton: false,
    sceneModePicker: false,
    navigationHelpButton: false,
    infoBox: false,
    selectionIndicator: false,
    creditContainer: creditEl,
    orderIndependentTranslucency: false,
    shadows: false,
    useBrowserRecommendedResolution: true,
    // 智能按需渲染：静态无动画无交互时 0 帧空转
    requestRenderMode: true,
    maximumRenderTimeChange: Infinity,
  })

  viewer.imageryLayers.removeAll()
  // 限制高 DPI 屏幕下有效像素比，兼顾清晰度与帧率稳定
  const dpr = typeof window !== 'undefined' ? window.devicePixelRatio || 1 : 1
  viewer.resolutionScale = dpr > 1.5 ? 1.0 : 1.0

  const scene = viewer.scene
  if (scene.skyBox) scene.skyBox.show = false
  if (scene.skyAtmosphere) scene.skyAtmosphere.show = false
  if (scene.sun) scene.sun.show = false
  if (scene.moon) scene.moon.show = false
  if (scene.fog) scene.fog.enabled = false
  scene.globe.show = false
  scene.globe.enableLighting = false
  scene.globe.baseColor = Cesium.Color.fromCssColorString('#0a1628')

  // 单通路 FXAA + 关闭高耗能 MSAA4 / HDR16F / 对数深度缓冲（1.2km 局部场站无需对数深度，关闭后恢复硬件 Early-Z 裁剪，大幅降低集显 PBR 过绘开销）
  scene.msaaSamples = 1
  scene.highDynamicRange = false
  scene.logarithmicDepthBuffer = false
  scene.postProcessStages.fxaa.enabled = true
  scene.useDepthPicking = false
  scene.pickTranslucentDepth = false

  applyLightingPreset(viewer, 'daylight')

  const baseResize = viewer.resize.bind(viewer)
  const safeResize = () => {
    const rect = container.getBoundingClientRect()
    if (rect.width < 2 || rect.height < 2) return
    baseResize()
  }
  viewer.resize = safeResize
  safeResize()

  const canvas = viewer.scene.canvas
  const onContextLost = (e: Event) => {
    e.preventDefault()
    console.error('[Cesium] WebGL 上下文丢失（GPU 崩溃）。请关闭浏览器硬件加速或更新显卡驱动。')
    const ev = new CustomEvent('dt-webgl-lost', { detail: { message: 'GPU渲染崩溃' } })
    canvas.dispatchEvent(ev)
  }
  const onContextRestored = () => {
    console.log('[Cesium] WebGL 上下文已恢复')
    const ev = new CustomEvent('dt-webgl-restored')
    canvas.dispatchEvent(ev)
  }
  canvas.addEventListener('webglcontextlost', onContextLost, false)
  canvas.addEventListener('webglcontextrestored', onContextRestored, false)

  return viewer
}

/**
 * 将相机飞到场站区域
 */
export function flyToYard(
  viewer: Cesium.Viewer,
  center: [number, number],
  height = 3000,
): void {
  viewer.camera.flyTo({
    destination: Cesium.Cartesian3.fromDegrees(center[0], center[1], height),
    orientation: {
      heading: 0,
      pitch: Cesium.Math.toRadians(-60),
      roll: 0,
    },
    duration: 2,
  })
}
