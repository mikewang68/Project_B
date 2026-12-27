import * as THREE from 'three'
import type { Map3DTheme } from './sitePlan3dGeometry'

function createCanvas(width: number, height: number): { canvas: HTMLCanvasElement; ctx: CanvasRenderingContext2D } | null {
  if (typeof document === 'undefined') return null
  const canvas = document.createElement('canvas')
  canvas.width = width
  canvas.height = height
  const ctx = canvas.getContext('2d')
  if (!ctx) return null
  return { canvas, ctx }
}

/**
 * 办公楼 / 单身宿舍程序化立面贴图：水平窗带 + 楼层腰线 + 竖向窗梃。
 * 遵循企业克制色板：浅色为高德素雅白模蓝灰玻璃窗带，深色为沉稳海军蓝微光窗带。
 */
export function createOfficeFacadeTexture(theme: Map3DTheme): THREE.CanvasTexture | null {
  const created = createCanvas(128, 128)
  if (!created) return null
  const { canvas, ctx } = created
  const dark = theme === 'dark'

  // 墙面基底
  ctx.fillStyle = dark ? '#1f3b5e' : '#f4f7fc'
  ctx.fillRect(0, 0, 128, 128)

  // 4 层水平窗带（repeatY 按楼高动态拉伸）
  const floors = 4
  const floorH = 128 / floors
  for (let f = 0; f < floors; f++) {
    const y0 = f * floorH
    // 楼层腰线阴影
    ctx.fillStyle = dark ? '#152b47' : '#dce5f1'
    ctx.fillRect(0, y0, 128, 4)

    // 水平玻璃窗带
    const winY = y0 + 8
    const winH = floorH - 15
    ctx.fillStyle = dark ? '#365f8f' : '#9fb6cf'
    ctx.fillRect(0, winY, 128, winH)

    // 玻璃上半区微高光反光
    ctx.fillStyle = dark ? 'rgba(125, 211, 252, 0.22)' : 'rgba(255, 255, 255, 0.36)'
    ctx.fillRect(0, winY, 128, Math.max(2, Math.floor(winH * 0.34)))

    // 深色主题点缀极少数克制值班微亮窗格（非霓虹）
    if (dark) {
      for (let col = 0; col < 4; col++) {
        if ((f * 3 + col) % 5 === 1) {
          ctx.fillStyle = 'rgba(147, 197, 253, 0.26)'
          ctx.fillRect(col * 32 + 4, winY + 2, 24, winH - 4)
        }
      }
    }

    // 竖向窗间墙/窗梃
    ctx.fillStyle = dark ? '#1b3454' : '#e8eff8'
    for (let x = 0; x < 128; x += 32) {
      ctx.fillRect(x, winY, 4, winH)
    }
  }

  const tex = new THREE.CanvasTexture(canvas)
  tex.wrapS = THREE.RepeatWrapping
  tex.wrapT = THREE.RepeatWrapping
  tex.colorSpace = THREE.SRGBColorSpace
  tex.needsUpdate = true
  return tex
}

/**
 * 钢筋仓库 / 工业厂房程序化立面贴图：竖向压型钢板肌理 + 下部勒脚 + 工业卷帘大门。
 */
export function createWarehouseFacadeTexture(theme: Map3DTheme, withDoors = true): THREE.CanvasTexture | null {
  const created = createCanvas(128, 128)
  if (!created) return null
  const { canvas, ctx } = created
  const dark = theme === 'dark'

  // 主体压型钢板底色
  ctx.fillStyle = dark ? '#1d385c' : '#eef3f9'
  ctx.fillRect(0, 0, 128, 128)

  // 竖向压型钢板肋纹
  for (let x = 0; x < 128; x += 8) {
    ctx.fillStyle = dark ? 'rgba(92, 174, 255, 0.11)' : 'rgba(130, 152, 178, 0.18)'
    ctx.fillRect(x, 0, 2, 128)
    ctx.fillStyle = dark ? 'rgba(7, 18, 34, 0.22)' : 'rgba(255, 255, 255, 0.45)'
    ctx.fillRect(x + 2, 0, 2, 128)
  }

  // 上部高侧采光带
  ctx.fillStyle = dark ? 'rgba(96, 165, 250, 0.28)' : 'rgba(155, 180, 206, 0.55)'
  ctx.fillRect(0, 18, 128, 14)
  ctx.fillStyle = dark ? '#152b47' : '#d2dde9'
  ctx.fillRect(0, 32, 128, 3)

  // 底部混凝土勒脚墙
  ctx.fillStyle = dark ? '#142944' : '#d6e0ec'
  ctx.fillRect(0, 102, 128, 26)
  ctx.fillStyle = dark ? '#2c4f7a' : '#b8c7d9'
  ctx.fillRect(0, 101, 128, 2)

  // 厂房工业卷帘大门（按跨距循环）
  if (withDoors) {
    const doorX = 44
    const doorW = 40
    const doorY = 66
    const doorH = 62
    ctx.fillStyle = dark ? '#0f2036' : '#9eb1c6'
    ctx.fillRect(doorX, doorY, doorW, doorH)
    // 卷帘水平门板条纹
    ctx.fillStyle = dark ? 'rgba(92, 174, 255, 0.16)' : 'rgba(255, 255, 255, 0.26)'
    for (let y = doorY + 4; y < doorY + doorH; y += 6) {
      ctx.fillRect(doorX + 2, y, doorW - 4, 2)
    }
    // 门框边线
    ctx.strokeStyle = dark ? '#3c689c' : '#7f94ad'
    ctx.lineWidth = 2
    ctx.strokeRect(doorX + 1, doorY + 1, doorW - 2, doorH - 2)
  }

  const tex = new THREE.CanvasTexture(canvas)
  tex.wrapS = THREE.RepeatWrapping
  tex.wrapT = THREE.ClampToEdgeWrapping
  tex.colorSpace = THREE.SRGBColorSpace
  tex.needsUpdate = true
  return tex
}

/**
 * 接触环境光遮蔽（Contact AO）柔和底影纹理：消除建筑与筒仓“飘在地面”的贴纸感。
 */
export function createContactShadowTexture(shape: 'rect' | 'circle', theme: Map3DTheme): THREE.CanvasTexture | null {
  const created = createCanvas(128, 128)
  if (!created) return null
  const { canvas, ctx } = created
  const dark = theme === 'dark'
  const baseRgb = dark ? '2, 8, 18' : '24, 42, 68'
  const peakAlpha = dark ? 0.56 : 0.22

  if (shape === 'circle') {
    const grad = ctx.createRadialGradient(64, 64, 18, 64, 64, 62)
    grad.addColorStop(0.0, `rgba(${baseRgb}, ${peakAlpha})`)
    grad.addColorStop(0.62, `rgba(${baseRgb}, ${(peakAlpha * 0.65).toFixed(3)})`)
    grad.addColorStop(0.84, `rgba(${baseRgb}, ${(peakAlpha * 0.22).toFixed(3)})`)
    grad.addColorStop(1.0, `rgba(${baseRgb}, 0)`)
    ctx.fillStyle = grad
    ctx.fillRect(0, 0, 128, 128)
  } else {
    // 柔和矩形接触阴影：中心实、四边柔和羽化
    ctx.clearRect(0, 0, 128, 128)
    const layers = 8
    for (let i = 0; i < layers; i++) {
      const inset = i * 3.5
      const alpha = (peakAlpha / layers) * (0.45 + (i / layers) * 0.9)
      ctx.fillStyle = `rgba(${baseRgb}, ${alpha.toFixed(3)})`
      ctx.fillRect(inset, inset, 128 - inset * 2, 128 - inset * 2)
    }
  }

  const tex = new THREE.CanvasTexture(canvas)
  tex.wrapS = THREE.ClampToEdgeWrapping
  tex.wrapT = THREE.ClampToEdgeWrapping
  tex.needsUpdate = true
  return tex
}

/** 龙门吊吊具横梁工业警示斜纹纹理。 */
export function createSpreaderStripeTexture(): THREE.CanvasTexture | null {
  const created = createCanvas(64, 16)
  if (!created) return null
  const { canvas, ctx } = created
  ctx.fillStyle = '#f59e0b'
  ctx.fillRect(0, 0, 64, 16)
  ctx.fillStyle = '#1e293b'
  for (let x = -16; x < 80; x += 16) {
    ctx.beginPath()
    ctx.moveTo(x, 16)
    ctx.lineTo(x + 6, 16)
    ctx.lineTo(x + 14, 0)
    ctx.lineTo(x + 8, 0)
    ctx.closePath()
    ctx.fill()
  }
  const tex = new THREE.CanvasTexture(canvas)
  tex.wrapS = THREE.RepeatWrapping
  tex.wrapT = THREE.ClampToEdgeWrapping
  tex.repeat.set(3, 1)
  tex.colorSpace = THREE.SRGBColorSpace
  tex.needsUpdate = true
  return tex
}

const sharedContactShadowCache = new Map<string, THREE.CanvasTexture>()
let sharedSpreaderStripeTex: THREE.CanvasTexture | null = null

/** 获取动态实体层共享缓存的接触底影纹理（标记 userData.shared = true，避免高频重建重复上传纹理）。 */
export function getSharedContactShadowTexture(
  shape: 'rect' | 'circle',
  theme: Map3DTheme,
): THREE.CanvasTexture | null {
  const key = `${shape}:${theme}`
  const cached = sharedContactShadowCache.get(key)
  if (cached) return cached
  const created = createContactShadowTexture(shape, theme)
  if (created) {
    created.userData = { ...created.userData, shared: true }
    sharedContactShadowCache.set(key, created)
  }
  return created
}

/** 获取动态实体层共享缓存的龙门吊吊具警示斜纹纹理（标记 userData.shared = true）。 */
export function getSharedSpreaderStripeTexture(): THREE.CanvasTexture | null {
  if (sharedSpreaderStripeTex) return sharedSpreaderStripeTex
  const created = createSpreaderStripeTexture()
  if (created) {
    created.userData = { ...created.userData, shared: true }
    sharedSpreaderStripeTex = created
  }
  return created
}

/** 释放并清空动态层共享纹理缓存（用于测试隔离或全局清理）。 */
export function disposeSharedDynamicTextures(): void {
  sharedContactShadowCache.forEach((tex) => tex.dispose())
  sharedContactShadowCache.clear()
  if (sharedSpreaderStripeTex) {
    sharedSpreaderStripeTex.dispose()
    sharedSpreaderStripeTex = null
  }
}
