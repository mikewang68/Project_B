/**
 * 全栈无头浏览器端到端验证（Mock S1 + 真实 dts_readonly_server.py + 生产构建 dist + Headless Edge）
 *
 * 运行命令（在 dt-system/apps/admin 目录）：
 *   node tests/e2e_psms_progress.cjs
 */
const assert = require('node:assert/strict')
const { spawn } = require('node:child_process')
const fs = require('node:fs')
const http = require('node:http')
const path = require('node:path')
const puppeteer = require('puppeteer-core')

const EDGE = 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe'
const DIST_DIR = path.resolve(__dirname, '..', 'dist')
const DTS_SERVER_PY = path.resolve(__dirname, '..', '..', '..', 'deploy', 'dts_readonly_server.py')
const SCREENSHOT_OUT = process.argv[2] || ''
const SCREENSHOT_OUT_2 = process.argv[3] || ''
const EPHEMERAL_TOKEN = 'E2E-EPHEMERAL-S1-TOKEN-776655'

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.wasm': 'application/wasm',
  '.glb': 'model/gltf-binary',
  '.geojson': 'application/geo+json',
}

function listenEphemeral(server) {
  return new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address()
      resolve(addr.port)
    })
  })
}

async function waitForHealth(port, timeoutMs = 10000) {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    try {
      const res = await fetch(`http://127.0.0.1:${port}/api/v1/dts/health`)
      if (res.ok) return
    } catch {
      /* retry */
    }
    await new Promise((r) => setTimeout(r, 200))
  }
  throw new Error(`DTS server on port ${port} did not become healthy within ${timeoutMs}ms`)
}

async function main() {
  assert.ok(fs.existsSync(path.join(DIST_DIR, 'index.html')), 'Missing dist/index.html; run pnpm build first')
  assert.ok(fs.existsSync(DTS_SERVER_PY), `Missing ${DTS_SERVER_PY}`)

  const s1State = {
    expectedToken: EPHEMERAL_TOKEN,
    revision: 62,
    plans: [
      {
        taskId: 'TL-GY000102',
        planId: 'PLN-B',
        version: 'v1.0',
        lineId: 'L-02',
        route: '货1线->SILO-01',
        cargo: '散装水泥',
        spec: 'P·O 42.5',
        plannedQty: 60,
        unit: '吨',
        area: '散料区',
        startAt: '2026-12-22T08:00:00+08:00',
        endAt: '2026-12-22T12:00:00+08:00',
      },
      {
        taskId: 'TL-GY000101',
        planId: 'PLN-A',
        version: 'v2.3',
        lineId: 'L-01',
        route: '货3线->07跨钢筋库',
        cargo: '螺纹钢',
        spec: 'HRB400E',
        plannedQty: 20,
        unit: '捆',
        area: '钢材区',
        startAt: '2026-12-22T09:00:00+08:00',
        endAt: '2026-12-22T11:30:00+08:00',
      },
    ],
    executions: [
      {
        taskId: 'TL-GY000101',
        version: 16,
        stage: '结果反馈',
        step: 4,
        node: '仓储实收',
        status: '等待仓储',
        progress: 64,
        completedQty: 12,
        receivedQty: 5,
        unit: '捆',
        device: 'CR-02',
        workPosition: '07跨交接区',
        location: '钢材库07跨',
        track: '货3线',
        storage: 'REBAR-BAY-07',
        waitReason: '等待仓储实收回执，已收 5 捆',
        blocked: false,
        exceptionId: null,
        exception: null,
        updatedAt: '2026-12-22T09:20:00+08:00',
      },
      {
        taskId: 'TL-GY000102',
        version: 3,
        stage: '装卸作业',
        step: 2,
        node: '翻箱卸料',
        status: '执行中',
        progress: null,
        completedQty: 20,
        receivedQty: null,
        unit: '吨',
        device: null,
        workPosition: null,
        location: null,
        track: '货1线',
        storage: null,
        waitReason: null,
        blocked: false,
        exceptionId: null,
        exception: null,
        updatedAt: '2026-12-22T09:18:00+08:00',
      },
    ],
    writeCount: 0,
    getCount: 0,
  }

  // 1. Mock S1 PSMS server
  const s1Server = http.createServer((req, res) => {
    const u = new URL(req.url, 'http://127.0.0.1')
    if (req.method !== 'GET') {
      s1State.writeCount += 1
      res.writeHead(405, { 'Content-Type': 'application/json' })
      res.end(JSON.stringify({ code: 'METHOD_NOT_ALLOWED' }))
      return
    }
    s1State.getCount += 1
    if (req.headers.authorization !== `Bearer ${s1State.expectedToken}`) {
      res.writeHead(403, { 'Content-Type': 'application/json' })
      res.end(JSON.stringify({ code: 'FORBIDDEN' }))
      return
    }
    const tid = u.searchParams.get('taskId')
    const filter = (arr) => (tid ? arr.filter((x) => x.taskId === tid) : arr)
    if (u.pathname === '/api/v1/process/plans') {
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' })
      res.end(JSON.stringify({ revision: s1State.revision, data: filter(s1State.plans) }))
      return
    }
    if (u.pathname === '/api/v1/process/executions') {
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' })
      res.end(JSON.stringify({ revision: s1State.revision, data: filter(s1State.executions) }))
      return
    }
    res.writeHead(404)
    res.end('{}')
  })

  let dtsProc = null
  let proxyServer = null
  let browser = null

  try {
    const s1Port = await listenEphemeral(s1Server)

    // Pick a free port for dts_readonly_server.py
    const probeServer = http.createServer()
    const dtsPort = await listenEphemeral(probeServer)
    await new Promise((r) => probeServer.close(r))

    // 2. Start real dts_readonly_server.py
    dtsProc = spawn('python', [DTS_SERVER_PY], {
      env: {
        ...process.env,
        DTS_BIND: '127.0.0.1',
        DTS_PORT: String(dtsPort),
        DTS_PSMS_ENABLED: '1',
        DTS_PSMS_BASE_URL: `http://127.0.0.1:${s1Port}`,
        GY_DTS_READ_TOKEN: EPHEMERAL_TOKEN,
        DTS_PSMS_REFRESH_MS: '1200',
        DTS_PSMS_TIMEOUT_SEC: '2.0',
        DTS_PSMS_PAGE_BASE_URL: 'https://psms.bpoc.internal',
        DTS_ALLOW_DIRECT_UPSTREAM: '0',
      },
      stdio: ['ignore', 'pipe', 'pipe'],
    })

    await waitForHealth(dtsPort, 12000)

    // 3. Static SPA (/dts/) + /api proxy to real dts_readonly_server.py
    proxyServer = http.createServer((req, res) => {
      const u = new URL(req.url, 'http://127.0.0.1')
      if (u.pathname.startsWith('/api/')) {
        const upReq = http.request(
          {
            hostname: '127.0.0.1',
            port: dtsPort,
            path: req.url,
            method: req.method,
            headers: { ...req.headers, host: `127.0.0.1:${dtsPort}` },
          },
          (upRes) => {
            res.writeHead(upRes.statusCode || 502, upRes.headers)
            upRes.pipe(res)
          },
        )
        upReq.on('error', () => {
          res.writeHead(502)
          res.end('{}')
        })
        req.pipe(upReq)
        return
      }

      let rel = u.pathname
      if (rel.startsWith('/dts/')) rel = rel.slice('/dts/'.length)
      else if (rel === '/dts' || rel === '/') rel = 'index.html'
      else rel = rel.replace(/^\/+/, '')

      let target = path.join(DIST_DIR, rel)
      if (!fs.existsSync(target) || fs.statSync(target).isDirectory()) {
        target = path.join(DIST_DIR, 'index.html')
      }
      const ext = path.extname(target).toLowerCase()
      res.writeHead(200, { 'Content-Type': MIME[ext] || 'application/octet-stream' })
      fs.createReadStream(target).pipe(res)
    })

    const proxyPort = await listenEphemeral(proxyServer)

    // 4. Launch real Headless Edge
    browser = await puppeteer.launch({
      executablePath: EDGE,
      headless: true,
      args: ['--no-sandbox', '--disable-setuid-sandbox', '--use-gl=swiftshader', '--enable-webgl'],
    })
    const page = await browser.newPage()
    await page.setViewport({ width: 1500, height: 900 })

    const browserRequests = []
    page.on('request', (req) => {
      browserRequests.push({
        method: req.method(),
        url: req.url(),
        headers: req.headers(),
      })
    })

    const url = `http://127.0.0.1:${proxyPort}/dts/?mode=realtime_readonly&panel=stock`
    await page.goto(url, { waitUntil: 'domcontentloaded', timeout: 30000 })

    // Wait for Check A: rev=62 rendered automatically
    await page.waitForFunction(
      () => {
        const el = document.querySelector('[data-testid="psms-revision"]')
        return el && el.textContent && el.textContent.includes('rev:62')
      },
      { timeout: 15000 },
    )

    const snapA = await page.evaluate(() => {
      const panel = document.querySelector('[data-testid="psms-progress-panel"]')
      const t1 = panel?.querySelector('[data-task-id="TL-GY000101"]')
      const t2 = panel?.querySelector('[data-task-id="TL-GY000102"]')
      const link1 = t1?.querySelector('[data-testid="psms-task-jump"]')
      return {
        text1: t1?.textContent || '',
        text2: t2?.textContent || '',
        href1: link1?.getAttribute('href'),
        target1: link1?.getAttribute('target'),
        rel1: link1?.getAttribute('rel'),
      }
    })
    assert.ok(snapA.text1.includes('64%') && snapA.text1.includes('12 捆') && snapA.text1.includes('5 捆'))
    assert.ok(snapA.text1.includes('等待仓储实收回执，已收 5 捆'))
    assert.ok(snapA.text2.includes('暂无数据'))
    assert.equal(snapA.href1, 'https://psms.bpoc.internal/process/records?taskId=TL-GY000101&from=dts')
    assert.equal(snapA.target1, '_blank')
    assert.equal(snapA.rel1, 'noopener noreferrer')
    console.log('E2E PASS [A]: rev=62 rendered, 3 metrics separated, honest nulls, exact task jump link')

    // Check B: mutate S1 to rev=63 (PSMS exception YC-TL-GY000001-3 + blocked=true, and WMS freeze WITHOUT formal exceptionId!)
    s1State.revision = 63
    s1State.executions[0].version = 17
    s1State.executions[0].status = '异常挂起'
    s1State.executions[0].blocked = true
    s1State.executions[0].exceptionOwner = 'PSMS'
    s1State.executions[0].exceptionId = 'YC-TL-GY000001-3'
    s1State.executions[0].exception = '空气斜槽堵料待工艺确认'
    s1State.executions[1].exceptionOwner = 'WMS'
    s1State.executions[1].exceptionId = null
    s1State.executions[1].exception = [
      {
        owner: 'WMS',
        message: '仓储冻结或盘点差异',
        exceptionId: null,
        eventId: 'WMS-EVT-888',
        locationCode: '01-03',
        countId: null,
      },
    ]

    await page.waitForFunction(
      () => {
        const el = document.querySelector('[data-testid="psms-revision"]')
        return el && el.textContent && el.textContent.includes('rev:63')
      },
      { timeout: 10000 },
    )

    const snapB = await page.evaluate(() => {
      const panel = document.querySelector('[data-testid="psms-progress-panel"]')
      const psmsExc = panel?.querySelector('[data-task-id="TL-GY000101"] [data-testid="psms-exception-jump"]')
      const t2Card = panel?.querySelector('[data-task-id="TL-GY000102"]')
      const wmsExcLink = t2Card?.querySelector('[data-testid="wms-exception-jump"]')
      const wrongPsmsForWms = t2Card?.querySelector('[data-testid="psms-exception-jump"]')
      const noLinkHint = t2Card?.querySelector('[data-testid="psms-exc-no-link"]')?.textContent || ''
      return {
        psmsExcHref: psmsExc?.getAttribute('href'),
        psmsExcTarget: psmsExc?.getAttribute('target'),
        psmsExcRel: psmsExc?.getAttribute('rel'),
        wmsExcLinkExists: Boolean(wmsExcLink),
        wrongPsmsForWms: Boolean(wrongPsmsForWms),
        noLinkHint,
        t2Text: t2Card?.textContent || '',
      }
    })
    assert.equal(snapB.psmsExcHref, 'https://psms.bpoc.internal/process/exceptions?exceptionId=YC-TL-GY000001-3&from=dts')
    assert.equal(snapB.psmsExcTarget, '_blank')
    assert.equal(snapB.psmsExcRel, 'noopener noreferrer')
    assert.equal(snapB.wrongPsmsForWms, false)
    assert.equal(snapB.wmsExcLinkExists, false, 'WMS exception with null exceptionId must NOT render jump link')
    assert.ok(snapB.noLinkHint.includes('不跳转') && snapB.t2Text.includes('01-03') && snapB.t2Text.includes('仓储冻结或盘点差异'))
    console.log('E2E PASS [B]: rev=63 auto-updated, PSMS exception linked, WMS null-exceptionId displays owner/location/reason with NO link')

    if (SCREENSHOT_OUT) {
      await page.screenshot({ path: SCREENSHOT_OUT, fullPage: false })
      console.log(`E2E SCREENSHOT SAVED: ${SCREENSHOT_OUT}`)
    }

    // Check B2: 对齐李润泽 2026-12-23 确认单——同一工单两次挂起、恢复后当前异常清空，两个历史 exceptionId 仍可在复核区点开
    // 2nd suspension on TL-GY000101 with a NEW formal exceptionId (first one YC-TL-GY000001-3 already restored by PSMS)
    s1State.revision = 631
    s1State.executions[0].version = 18
    s1State.executions[0].status = '异常挂起'
    s1State.executions[0].blocked = true
    s1State.executions[0].exceptionOwner = 'PSMS'
    s1State.executions[0].exceptionId = 'YC-TL-GY000001-4'
    s1State.executions[0].exception = '第二次挂起：翻箱机交接等待超时'
    s1State.executions[1].exceptionOwner = null
    s1State.executions[1].exception = null
    await page.waitForFunction(
      () => document.querySelector('[data-testid="psms-revision"]')?.textContent?.includes('rev:631'),
      { timeout: 10000 },
    )

    // Recovery: current exception cleared to null
    s1State.revision = 632
    s1State.executions[0].version = 19
    s1State.executions[0].status = '装卸作业'
    s1State.executions[0].blocked = false
    s1State.executions[0].exceptionOwner = null
    s1State.executions[0].exceptionId = null
    s1State.executions[0].exception = null
    await page.waitForFunction(
      () => document.querySelector('[data-testid="psms-revision"]')?.textContent?.includes('rev:632'),
      { timeout: 10000 },
    )
    await page.waitForSelector('[data-testid="psms-observed-exceptions"]', { timeout: 10000 })
    const snapB2 = await page.evaluate(() => {
      const box = document.querySelector('[data-testid="psms-observed-exceptions"]')
      const e3 = box?.querySelector('[data-exception-id="YC-TL-GY000001-3"]')
      const e4 = box?.querySelector('[data-exception-id="YC-TL-GY000001-4"]')
      return {
        text: box?.textContent || '',
        href3: e3?.querySelector('[data-testid="psms-observed-jump"]')?.getAttribute('href'),
        href4: e4?.querySelector('[data-testid="psms-observed-jump"]')?.getAttribute('href'),
        wmsInObserved: Boolean(box?.querySelector('[data-exception-id="WMS-EVT-888"]')),
        cardExcCleared: !document.querySelector('[data-task-id="TL-GY000101"] [data-testid="psms-exception-jump"]'),
      }
    })
    assert.ok(snapB2.cardExcCleared, 'Current exception link must clear after recovery')
    assert.equal(snapB2.href3, 'https://psms.bpoc.internal/process/exceptions?exceptionId=YC-TL-GY000001-3&from=dts')
    assert.equal(snapB2.href4, 'https://psms.bpoc.internal/process/exceptions?exceptionId=YC-TL-GY000001-4&from=dts')
    assert.ok(!snapB2.wmsInObserved, 'WMS event/id must never enter observed PSMS exception list')
    assert.ok(snapB2.text.includes('网关观察记录'))
    console.log('E2E PASS [B2]: two suspensions YC-...-3 and YC-...-4 both clickable for review after current exception cleared')
    if (SCREENSHOT_OUT_2) {
      await page.screenshot({ path: SCREENSHOT_OUT_2, fullPage: false })
      console.log(`E2E SCREENSHOT 2 SAVED: ${SCREENSHOT_OUT_2}`)
    }

    // Check C: archive TL-GY000101 (已归档) & cancel TL-GY000102 (已取消 with closeReason and progress=0) -> rev=64
    s1State.revision = 64
    s1State.executions[0].version = 20
    s1State.executions[0].status = '已归档'
    s1State.executions[0].progress = 100
    s1State.executions[0].completedQty = 20
    s1State.executions[0].receivedQty = 20
    s1State.executions[0].blocked = false
    s1State.executions[0].exceptionOwner = null
    s1State.executions[0].exceptionId = null
    s1State.executions[0].exception = null
    s1State.executions[1].status = '已取消'
    s1State.executions[1].closeReason = '调度确认撤销原单'
    s1State.executions[1].progress = 0
    s1State.executions[1].completedQty = 0
    s1State.executions[1].receivedQty = null
    s1State.executions[1].exceptionOwner = null
    s1State.executions[1].exceptionId = null
    s1State.executions[1].exception = null

    await page.waitForFunction(
      () => {
        const el = document.querySelector('[data-testid="psms-revision"]')
        return el && el.textContent && el.textContent.includes('rev:64')
      },
      { timeout: 10000 },
    )
    const archivedTabTxt = await page.$eval('[data-testid="psms-tab-archived"]', (el) => el.textContent.trim())
    assert.ok(archivedTabTxt.includes('(2)'), `Expected archived tab (2), got ${archivedTabTxt}`)
    await page.click('[data-testid="psms-tab-archived"]')
    const snapC = await page.evaluate(() => {
      const c1 = document.querySelector('[data-task-id="TL-GY000101"]')
      const c2 = document.querySelector('[data-task-id="TL-GY000102"]')
      return {
        has1: Boolean(c1),
        has2: Boolean(c2),
        closeReason: c2?.querySelector('[data-testid="psms-close-reason"]')?.textContent || '',
        prog2: c2?.querySelector('[data-testid="metric-progress"]')?.textContent?.trim() || '',
        comp2: c2?.querySelector('[data-testid="metric-completed"]')?.textContent?.trim() || '',
        recv2: c2?.querySelector('[data-testid="metric-received"]')?.textContent?.trim() || '',
      }
    })
    assert.ok(snapC.has1 && snapC.has2)
    assert.ok(snapC.closeReason.includes('调度确认撤销原单'))
    assert.equal(snapC.prog2, '0%')
    assert.equal(snapC.comp2, '0 吨')
    assert.equal(snapC.recv2, '暂无数据')
    console.log('E2E PASS [C]: rev=64 archived & cancelled tabs verified with closeReason and strict 0 vs null')

    // Check D: rotate S1 token -> 403 -> stale banner + preserve rev=64 + zero mock fallback
    s1State.expectedToken = 'ROTATED-TOKEN-FORCE-403'
    await page.waitForSelector('[data-testid="psms-stale-banner"]', { timeout: 10000 })
    const staleInfo = await page.evaluate(() => {
      const banner = document.querySelector('[data-testid="psms-stale-banner"]')?.textContent || ''
      const panelHtml = document.querySelector('[data-testid="psms-progress-panel"]')?.innerHTML || ''
      const revTxt = document.querySelector('[data-testid="psms-revision"]')?.textContent || ''
      return { banner, panelHtml, revTxt }
    })
    assert.ok(staleInfo.banner.includes('数据已过期') && staleInfo.banner.includes('最后成功时间'))
    assert.ok(staleInfo.revTxt.includes('rev:64'))
    assert.equal(staleInfo.panelHtml.includes('PSMS-SIM-'), false)
    assert.equal(staleInfo.panelHtml.includes(EPHEMERAL_TOKEN), false)
    console.log('E2E PASS [D]: 403 stale banner rendered, rev=64 snapshot preserved, zero mock fallback')

    // Check E: ZERO credential leak in ALL browser network requests & ZERO write requests to S1
    for (const r of browserRequests) {
      assert.equal(r.url.includes(EPHEMERAL_TOKEN), false, `Token leaked in browser URL: ${r.url}`)
      const hdrStr = JSON.stringify(r.headers)
      assert.equal(hdrStr.includes(EPHEMERAL_TOKEN), false, 'Token leaked in browser headers')
      if (r.url.includes('/api/v1/dts/process/')) {
        assert.equal(r.method, 'GET', `Unexpected non-GET browser request: ${r.method} ${r.url}`)
        assert.equal(Boolean(r.headers.authorization), false, 'Browser sent unexpected Authorization header')
      }
    }
    assert.equal(s1State.writeCount, 0, 'DTS sent unexpected write request to S1')
    assert.ok(s1State.getCount >= 6, `Expected live S1 GET polling, got ${s1State.getCount}`)
    console.log(`E2E PASS [E]: browserReqs=${browserRequests.length}, s1GETs=${s1State.getCount}, s1Writes=0, tokenLeaks=0`)
    console.log('E2E_ALL_CHECKS_PASSED')
  } finally {
    if (browser) await browser.close().catch(() => {})
    if (proxyServer) await new Promise((r) => proxyServer.close(r))
    if (s1Server) await new Promise((r) => s1Server.close(r))
    if (dtsProc) {
      dtsProc.kill()
    }
  }
}

main().catch((err) => {
  console.error('E2E_FAILED:', err)
  process.exit(1)
})
