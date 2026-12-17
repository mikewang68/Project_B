import { afterEach, describe, expect, it, vi } from 'vitest'
import { captureMap, snapshotFrame } from './mapSnapshot'

function surface(width = 834, height = 460) {
  const el = document.createElement('div')
  Object.defineProperties(el, { clientWidth: { value: width }, clientHeight: { value: height } })
  el.innerHTML = `<div class="shared-map__viewport" style="transform:translate(-40%,-50%)">
    <svg viewBox="0 0 100 31"><mask id="v-17"><rect width="100" height="100"/></mask>
      <path mask="url(#v-17)" d="M0,0L10,10"/><image href="https://example.invalid/asset"/></svg>
    <span class="fence-label">07 跨</span><span style="display:none">不可见图层</span>
    <div class="fence-vertex-handles"><span>隐藏顶点播报</span></div>
    <div class="person-popup">个人详情</div><div class="map-people__list">集合名单</div>
    <button class="personnel-marker" aria-label="巡检员甲" data-object-id="P-1"><span class="marker-tooltip"><b>巡检员甲</b><small>班组</small></span></button>
    <button class="personnel-marker"><span class="marker-tooltip" data-map-label="hidden">巡检员乙</span></button>
    <span class="map-alert-context__person" data-object-id="P-2"></span>
    <span>&lt;img src=x onerror=alert(1)&gt;</span>
  </div><input value="搜索记录"/>`
  document.body.append(el)
  return el
}

afterEach(() => {
  document.body.replaceChildren()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

describe('地图 PNG 导出', () => {
  it('保留视口和围栏遮罩，移除卡片、隐藏图层、个人资料及资源地址', () => {
    const { svg } = snapshotFrame(surface(), false)
    expect(svg).toContain('translate(-40%')
    expect(svg).toContain('07 跨')
    expect(svg).toContain('mask="url(#v-17)"')
    expect(svg).not.toMatch(/巡检员|隐藏顶点播报|个人详情|集合名单|不可见图层|P-[12]|example.invalid|搜索记录|<img/)
    expect(svg).toContain('&lt;img')
  })
  it('开启姓名只保留已显示的短标签，隐藏标注及手环编号等属性仍然排除', () => {
    const { svg } = snapshotFrame(surface(), true)
    expect(svg).toContain('巡检员甲')
    expect(svg).not.toMatch(/班组|巡检员乙|P-[12]|个人详情|集合名单/)
  })
  it('不可见或未挂载的底图不会导出空白文件', () => {
    expect(() => snapshotFrame(surface(0), true)).toThrow('地图尚未就绪')
    expect(() => snapshotFrame(document.createElement('div'), false)).toThrow('地图尚未就绪')
  })
  it('按北京时间生成文件名，保留时效说明，超大图按比例限制尺寸', async () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-12-14T19:03:04Z'))
    vi.stubGlobal('Image', class { decode = async () => undefined })
    const ctx = { scale: vi.fn(), fillText: vi.fn(), translate: vi.fn(), fillRect: vi.fn(), drawImage: vi.fn() }
    vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue(ctx as unknown as CanvasRenderingContext2D)
    vi.spyOn(HTMLCanvasElement.prototype, 'toBlob').mockImplementation((fn, type) => fn(new Blob(['png'], { type: type! })))
    const result = await captureMap(surface(5000, 2600), { caption: '刷新失败，保留上次位置', ruler: null, includeNames: false })
    expect(result.blob.type).toBe('image/png')
    expect(result.width).toBe(4096)
    expect(result.filename).toBe('SCS-站场地图-20261215030304.png')
    expect(ctx.fillText.mock.calls.flat().join()).toMatch(/待现场标定.*北京时间 2026-12-15 03:03:04.*刷新失败/)
  })
})
