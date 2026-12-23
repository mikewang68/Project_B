import { sitePlan } from '@/generated/sitePlan'

export interface SnapshotOptions {
  caption: string
  ruler: { pixels: number; metres: number } | null
  includeNames: boolean
}

const svgNamespace = 'http://www.w3.org/2000/svg'
const shapes = new Set(['svg', 'g', 'mask', 'rect', 'path', 'line', 'circle', 'ellipse', 'polyline', 'polygon'])
const geometry = new Set(['viewBox', 'preserveAspectRatio', 'x', 'y', 'width', 'height', 'x1', 'x2', 'y1', 'y2',
  'cx', 'cy', 'rx', 'ry', 'r', 'points', 'd', 'transform', 'maskUnits'])
const layout = ['position', 'top', 'left', 'width', 'height', 'box-sizing', 'padding', 'margin', 'border', 'border-radius',
  'background-color', 'box-shadow', 'outline', 'outline-offset', 'transform', 'transform-origin', 'translate', 'z-index',
  'overflow', 'align-items', 'justify-content', 'justify-items', 'flex-direction', 'gap', 'font-family', 'font-size',
  'font-weight', 'line-height', 'letter-spacing', 'text-align', 'white-space', 'text-overflow', 'text-shadow', 'color']
const paint = ['fill', 'fill-opacity', 'fill-rule', 'stroke', 'stroke-opacity', 'stroke-width', 'stroke-linejoin',
  'stroke-linecap', 'stroke-dasharray', 'stroke-dashoffset', 'vector-effect', 'paint-order', 'r']
const omit = '.person-popup,.map-people__list,.fence-vertex-handles,.fence-vertex-handle,.marker-tooltip small,[data-map-label="hidden"]'

/** 只复制本图实际绘制的节点与几何。搜索、人员卡片、事件、链接、编号属性均不进入图像。 */
function copyLayer(node: Element, names: boolean): HTMLElement | SVGElement | null {
  const svg = node.namespaceURI === svgNamespace
  if (svg ? !shapes.has(node.localName) : !['div', 'span', 'b', 'button', 'i'].includes(node.localName)) return null
  if (node.matches(omit) || (!names && node.matches('.personnel-marker .marker-tooltip'))) return null
  const css = getComputedStyle(node)
  if (css.display === 'none' || css.visibility === 'hidden' || css.opacity === '0') return null
  const copy = svg ? document.createElementNS(svgNamespace, node.localName) : document.createElement(node.localName === 'button' ? 'div' : node.localName)
  if (svg) {
    for (const attr of node.attributes) {
      if (geometry.has(attr.name) || (node.localName === 'mask' && attr.name === 'id')
        || (attr.name === 'mask' && /^url\(#[\w-]+\)$/.test(attr.value))) copy.setAttribute(attr.name, attr.value)
    }
  }
  copy.style.display = css.display
  copy.style.opacity = css.opacity
  function apply(keys: string[]) {
    for (const key of keys) {
      const value = css.getPropertyValue(key)
      if (value && !value.includes('url(')) copy.style.setProperty(key, value)
    }
  }
  if (!svg || node.localName === 'svg') apply(layout)
  if (svg) apply(paint)
  for (const child of node.childNodes) {
    if (child instanceof Element) {
      const item = copyLayer(child, names)
      if (item) copy.append(item)
    } else if (child.nodeType === Node.TEXT_NODE && child.textContent?.trim()) copy.append(child.textContent)
  }
  return copy
}

/** 使用布局尺寸，避免大屏外层的 scale 被二次计入。SVG 仅作为本地栅格化中间值。 */
export function snapshotFrame(surface: HTMLElement, names: boolean) {
  const width = surface.clientWidth
  const height = surface.clientHeight
  const viewport = surface.querySelector(':scope > .shared-map__viewport')
  const content = viewport && copyLayer(viewport, names)
  if (!width || !height || !content) throw new Error('地图尚未就绪，请稍后重试。')
  const root = document.createElement('div')
  root.style.cssText = 'position:relative;width:100%;height:100%;overflow:hidden'
  root.append(content)
  const html = new XMLSerializer().serializeToString(root)
  const svg = `<svg xmlns="${svgNamespace}" width="${width}" height="${height}" viewBox="0 0 ${width} ${height}"><foreignObject width="100%" height="100%">${html}</foreignObject></svg>`
  return { width, height, svg }
}

const beijing = new Intl.DateTimeFormat('sv-SE', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
})

export async function captureMap(surface: HTMLElement, options: SnapshotOptions) {
  const stamp = beijing.format(new Date())
  const { width, height, svg } = snapshotFrame(surface, options.includeNames)
  const dark = surface.parentElement?.dataset.theme === 'dark'
  const image = new Image()
  image.src = `data:image/svg+xml;charset=utf-8,${encodeURIComponent(svg)}`
  await image.decode()
  const canvas = document.createElement('canvas')
  const footer = width < 520 ? 76 : 54
  const total = height + footer
  const scale = Math.min(2, 4096 / Math.max(width, total), Math.sqrt(12_000_000 / (width * total)))
  canvas.width = Math.round(width * scale)
  canvas.height = Math.round(total * scale)
  const ctx = canvas.getContext('2d')
  if (!ctx) throw new Error('当前浏览器无法生成截图。')
  ctx.scale(scale, scale)
  ctx.fillStyle = dark ? '#0c2033' : '#eaeff4'
  ctx.fillRect(0, 0, width, total)
  ctx.drawImage(image, 0, 0, width, height)
  // 版本、时刻和状态写进 PNG，避免导出后把草稿、回放或旧点误认为实时数据。
  ctx.translate(0, height)
  ctx.fillStyle = dark ? '#061522' : '#fff'
  ctx.fillRect(0, 0, width, footer)
  ctx.fillStyle = ctx.strokeStyle = dark ? '#d7edff' : '#163b56'
  ctx.font = '600 12px "Microsoft YaHei", sans-serif'
  const short = width < 520
  const limit = Math.max(1, width - 24 - (options.ruler ? 104 : 0))
  const version = `${sitePlan.coordinateVersion} · 待现场标定`
  ctx.fillText(short ? version : `${version}    北京时间 ${stamp}`, 12, 20, limit)
  if (short) ctx.fillText(`北京时间 ${stamp}`, 12, 42, width - 24)
  ctx.font = '12px "Microsoft YaHei", sans-serif'
  ctx.fillText(options.caption, 12, footer - 13, short ? width - 24 : limit)
  if (options.ruler) {
    const { pixels, metres } = options.ruler
    ctx.textAlign = 'center'
    ctx.fillText(`${metres} 米`, width - 58, 16)
    const x = width - 58 - pixels / 2
    ctx.beginPath()
    ctx.moveTo(x, 20)
    ctx.lineTo(x, 25)
    ctx.lineTo(x + pixels, 25)
    ctx.lineTo(x + pixels, 20)
    ctx.stroke()
  }
  const blob = await new Promise<Blob>((resolve, reject) => canvas.toBlob(value => {
    if (value) resolve(value)
    else reject(new Error('截图生成失败。'))
  }, 'image/png'))
  return { blob, filename: `SCS-站场地图-${stamp.replace(/\D/g, '')}.png`, width: canvas.width, height: canvas.height }
}
