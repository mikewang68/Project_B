export type LayoutItemKind = 'person' | 'equip' | 'pair' | 'fence'
export type LeaderTone = 'normal' | 'warning' | 'danger' | 'info'

export interface RectBox {
  l: number
  t: number
  r: number
  b: number
}

export interface BusinessLabelInput {
  id: string
  kind: LayoutItemKind
  anchorX: number
  anchorY: number
  halfW: number
  halfH: number
  /** 视觉盒中心相对锚点的垂直偏置（例如人员带姓名牌时视觉重心偏下） */
  boxOffsetY?: number
  priority: number
  tone: LeaderTone
  /** 离锚点超过该像素阈值才绘制牵引线（默认 12px） */
  leaderThresholdPx?: number
}

export interface StaticLabelInput {
  id: string
  anchorX: number
  anchorY: number
  halfW: number
  halfH: number
  boxOffsetY?: number
}

export interface PlacedBusinessLabel {
  id: string
  x: number
  y: number
  anchorX: number
  anchorY: number
  offsetDist: number
}

export interface LeaderLine {
  id: string
  x1: number
  y1: number
  x2: number
  y2: number
  tone: LeaderTone
}

export interface ViewportInsets {
  width: number
  height: number
  left?: number
  right?: number
  top?: number
  bottom?: number
}

export interface Layout3DResult {
  business: Map<string, PlacedBusinessLabel>
  leaders: LeaderLine[]
  visibleStaticIds: Set<string>
}

/** 估算中英混排单行文本的屏幕像素宽度，用于 2.5D 避让与边缘裁切判定。 */
export function estimateTextWidth(text: string, fontSize = 11.5): number {
  let width = 0
  for (const ch of text) {
    const code = ch.codePointAt(0) ?? 0
    // CJK 统一表意文字与全角标点按约 1.02 * fontSize 估算，ASCII/数字按约 0.58 * fontSize
    if (code >= 0x2e80) {
      width += fontSize * 1.04
    } else if (ch === ' ') {
      width += fontSize * 0.36
    } else {
      width += fontSize * 0.62
    }
  }
  return Math.ceil(width)
}

/** 远景全景降噪：非告警/非选中/非悬停人员在远距时仅展示定位头像，拉近或交互后再展姓名牌。 */
export function shouldShowPersonName(params: {
  personId: string
  state: string
  selectedPersonId?: string
  hoveredPersonId?: string
  camDist: number
  farThreshold?: number
}): boolean {
  const threshold = params.farThreshold ?? 42
  if (params.personId === params.selectedPersonId) return true
  if (params.personId === params.hoveredPersonId) return true
  if (params.state === 'danger' || params.state === 'warning') return true
  return params.camDist <= threshold
}

function makeBox(cx: number, cy: number, halfW: number, halfH: number, boxOffsetY = 0, pad = 0): RectBox {
  const my = cy + boxOffsetY
  return {
    l: cx - halfW - pad,
    t: my - halfH - pad,
    r: cx + halfW + pad,
    b: my + halfH + pad,
  }
}

function overlapArea(a: RectBox, b: RectBox): number {
  const ox = Math.min(a.r, b.r) - Math.max(a.l, b.l)
  if (ox <= 0) return 0
  const oy = Math.min(a.b, b.b) - Math.max(a.t, b.t)
  if (oy <= 0) return 0
  return ox * oy
}

function hasAnyOverlap(box: RectBox, occupied: RectBox[]): boolean {
  for (let i = 0; i < occupied.length; i++) {
    const o = occupied[i]!
    if (box.l < o.r && box.r > o.l && box.t < o.b && box.b > o.t) return true
  }
  return false
}

function totalOverlapArea(box: RectBox, occupied: RectBox[]): number {
  let sum = 0
  for (let i = 0; i < occupied.length; i++) {
    sum += overlapArea(box, occupied[i]!)
  }
  return sum
}

function clampToViewport(
  cx: number,
  cy: number,
  halfW: number,
  halfH: number,
  boxOffsetY: number,
  bounds: { left: number; right: number; top: number; bottom: number },
): [number, number] {
  const minX = bounds.left + halfW
  const maxX = Math.max(minX, bounds.right - halfW)
  const minY = bounds.top + halfH - boxOffsetY
  const maxY = Math.max(minY, bounds.bottom - halfH - boxOffsetY)
  return [
    Math.min(maxX, Math.max(minX, cx)),
    Math.min(maxY, Math.max(minY, cy)),
  ]
}

function isBoxFullyInside(
  box: RectBox,
  bounds: { left: number; right: number; top: number; bottom: number },
): boolean {
  return box.l >= bounds.left && box.r <= bounds.right && box.t >= bounds.top && box.b <= bounds.bottom
}

/** 防碰撞距离胶囊相对连线中点的最大允许避让半径（px），防止拥挤场景把距离胶囊推飞到屏幕顶端或他组设备上。 */
export const PAIR_MAX_OFFSET_PX = 42

function buildCandidates(kind: LayoutItemKind): Array<[number, number]> {
  const list: Array<[number, number]> = [[0, 0]]
  if (kind === 'equip') {
    list.push(
      [0, -24], [0, -40], [34, -22], [-34, -22], [54, -10], [-54, -10],
      [0, 26], [48, 18], [-48, 18],
    )
  } else if (kind === 'pair') {
    // 仅在连线中点附近 <= PAIR_MAX_OFFSET_PX 小范围内由近及远避让，绝不用 [48, 72, 98] 外圈把距离胶囊推飞
    list.push(
      [0, -18], [0, 18],
      [-20, -14], [20, -14], [-20, 14], [20, 14],
      [-28, 0], [28, 0],
      [0, -28], [0, 28],
      [-28, -22], [28, -22], [-28, 22], [28, 22],
      [-34, -22], [34, -22], [-34, 22], [34, 22],
      [-38, -12], [38, -12], [-38, 12], [38, 12],
      [0, -38], [0, 38],
      [-40, 0], [40, 0],
      [-28, -28], [28, -28], [-28, 28], [28, 28],
      [0, -42], [0, 42],
      [-42, 0], [42, 0],
    )
    return list
  } else if (kind === 'fence') {
    list.push(
      [0, 22], [-56, 18], [56, 18], [0, 40],
      [-78, 22], [78, 22], [-86, 4], [86, 4],
      [-60, 42], [60, 42], [-96, 46], [-116, 26], [96, 46],
      [0, -22], [56, -18], [-56, -18], [0, -40],
    )
  } else {
    // person: 优先贴近地面锚柱，确需避让时小步径向错开
    list.push(
      [26, 0], [-26, 0], [0, -26], [0, 26],
      [22, -22], [-22, -22], [22, 22], [-22, 22],
    )
  }

  // 外圈扇形搜索（多轮推开，确保极端拥挤区也能零互挡）
  const rings = kind === 'fence' ? [68, 96, 128] : [48, 72, 98]
  const steps = 12
  for (const radius of rings) {
    for (let i = 0; i < steps; i++) {
      // 从正上方 (-PI/2) 起顺/逆交替展开，减少视觉跳跃
      const signed = i % 2 === 0 ? i / 2 : -Math.ceil(i / 2)
      const angle = -Math.PI / 2 + (signed * (Math.PI * 2)) / steps
      list.push([Math.round(Math.cos(angle) * radius), Math.round(Math.sin(angle) * radius)])
    }
  }
  return list
}

const CANDIDATE_CACHE: Record<LayoutItemKind, Array<[number, number]>> = {
  person: buildCandidates('person'),
  equip: buildCandidates('equip'),
  pair: buildCandidates('pair'),
  fence: buildCandidates('fence'),
}

/**
 * 2.5D 屏幕空间统一避让与安全视口夹紧布局器：
 * 1) 高优业务标注（人员 / 设备 / 防碰撞距离 / 激活禁区与选中围栏）按优先级依次落位，
 *    冲突时沿方向候选环自动推开并夹紧在视口安全内边距内，偏移明显时生成牵引线；
 * 2) 普通静态地名与非关键围栏标签必须完整落于安全视口内且与已占盒零重叠，否则自动隐去，杜绝边缘半截字。
 */
export function layout3DAnnotations(
  businessItems: BusinessLabelInput[],
  staticItems: StaticLabelInput[],
  viewport: ViewportInsets,
): Layout3DResult {
  const bounds = {
    left: viewport.left ?? 14,
    right: Math.max(viewport.left ?? 14, viewport.width - (viewport.right ?? 14)),
    top: viewport.top ?? 54,
    bottom: Math.max(viewport.top ?? 54, viewport.height - (viewport.bottom ?? 52)),
  }

  const occupied: RectBox[] = []
  const business = new Map<string, PlacedBusinessLabel>()
  const leaders: LeaderLine[] = []
  const BREATHING_PAD = 4

  // 按优先级降序、id 字典序稳定排序，避免画面静止时抖动
  const sorted = [...businessItems].sort((a, b) => b.priority - a.priority || a.id.localeCompare(b.id))

  for (const item of sorted) {
    // 锚点本身明显落出可视区域外，不强行拉进画布以免产生指向画布外的错觉标签
    if (
      item.anchorX < 6
      || item.anchorX > viewport.width - 6
      || item.anchorY < 6
      || item.anchorY > viewport.height - 6
    ) {
      continue
    }

    const boxOffsetY = item.boxOffsetY ?? 0
    const candidates = CANDIDATE_CACHE[item.kind]
    let chosenX = item.anchorX
    let chosenY = item.anchorY
    let foundClean = false
    let bestScore = Infinity

    for (let i = 0; i < candidates.length; i++) {
      const [dx, dy] = candidates[i]!
      const [cx, cy] = clampToViewport(
        item.anchorX + dx,
        item.anchorY + dy,
        item.halfW,
        item.halfH,
        boxOffsetY,
        bounds,
      )
      const box = makeBox(cx, cy, item.halfW, item.halfH, boxOffsetY, BREATHING_PAD)
      if (!hasAnyOverlap(box, occupied)) {
        chosenX = cx
        chosenY = cy
        foundClean = true
        break
      }
      const area = totalOverlapArea(box, occupied)
      const dist = Math.hypot(cx - item.anchorX, cy - item.anchorY)
      const score = item.kind === 'pair'
        ? area * 4 + dist * 16
        : area * 12 + dist
      if (score < bestScore) {
        bestScore = score
        chosenX = cx
        chosenY = cy
      }
    }

    const finalBox = makeBox(chosenX, chosenY, item.halfW, item.halfH, boxOffsetY, foundClean ? BREATHING_PAD : 2)
    occupied.push(finalBox)

    const offsetDist = Math.hypot(chosenX - item.anchorX, chosenY - item.anchorY)
    business.set(item.id, {
      id: item.id,
      x: Math.round(chosenX * 10) / 10,
      y: Math.round(chosenY * 10) / 10,
      anchorX: Math.round(item.anchorX * 10) / 10,
      anchorY: Math.round(item.anchorY * 10) / 10,
      offsetDist,
    })

    const leaderThreshold = item.leaderThresholdPx ?? 12
    if (offsetDist >= leaderThreshold) {
      leaders.push({
        id: item.id,
        x1: Math.round(item.anchorX * 10) / 10,
        y1: Math.round(item.anchorY * 10) / 10,
        x2: Math.round(chosenX * 10) / 10,
        y2: Math.round(chosenY * 10) / 10,
        tone: item.tone,
      })
    }
  }

  // 非关键地名/常规围栏：严格要求整框在安全视口内且与所有已占盒零重叠
  const visibleStaticIds = new Set<string>()
  for (const item of staticItems) {
    const box = makeBox(item.anchorX, item.anchorY, item.halfW, item.halfH, item.boxOffsetY ?? 0, 3)
    if (!isBoxFullyInside(box, bounds)) continue
    if (hasAnyOverlap(box, occupied)) continue
    visibleStaticIds.add(item.id)
    occupied.push(box)
  }

  return { business, leaders, visibleStaticIds }
}
