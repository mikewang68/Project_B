import { createServer } from 'node:http';
import { isIP } from 'node:net';
import { timingSafeEqual } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { isAbsolute, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { once } from 'node:events';
import { mountProcess } from './process-service.ts';
import { readWarehouseConfig } from './process-wms.ts';
import { revokePath, validScsOrigin } from './process-scs.ts';
import { ehPaths } from './process-ehms.ts';

const types = {
  js: 'text/javascript',
  css: 'text/css',
  svg: 'image/svg+xml',
  png: 'image/png',
  woff2: 'font/woff2',
};
async function serve(req, res) {
  const path = new URL(req.url, 'http://127.0.0.1').pathname;
  const page = /^\/(?:process\/[a-z-]+\/?)?$/.test(path);
  const asset = /^\/assets\/[\w.-]+\.(js|css|svg|png|woff2)$/.exec(path);
  if (req.method !== 'GET' || !(page || asset)) return res.writeHead(404).end();
  const file = new URL(page ? './web/index.html' : './web' + path, import.meta.url);
  const data = await readFile(file);
  res.setHeader('Content-Type', page ? 'text/html;charset=utf-8' : types[asset[1]]);
  res.end(data);
}

export async function start(port = 5182, { scsReplay = false } = {}) {
  const {
    GY_PUBLIC_ORIGIN: origin,
    GY_GATEWAY_KEY: key,
    GY_WMS_CONFIG: config,
    PROCESS_DEMO_DB: db,
  } = process.env;
  const dtsOnly = process.env.GY_DTS_ONLY === '1';
  const standalone = process.env.GY_S1_ONLY === '1';
  const podIP = process.env.GY_S1_POD_IP;
  if (podIP && (!standalone || !isIP(podIP) || ['0.0.0.0', '::'].includes(podIP)))
    throw Error('独立工艺 Pod 须提供明确的 Pod IP');
  if (
    standalone &&
    (config ||
      dtsOnly ||
      process.env.GY_SCS_ONLY === '1' ||
      process.env.GY_SCS_CONFIG ||
      process.env.GY_EHMS_CONFIG ||
      process.env.GY_DTS_READ_TOKEN ||
      process.env.GY_SCS_READ_TOKEN)
  )
    throw Error('独立工艺验证不能混用子系统服务配置');
  const scsOnly = process.env.GY_SCS_ONLY === '1';
  const ehOnly = !!process.env.GY_EHMS_CONFIG && !config && !scsOnly && !dtsOnly;
  if (scsOnly && (config || dtsOnly || process.env.GY_DTS_READ_TOKEN || !process.env.GY_SCS_CONFIG))
    throw Error('独立安全联锁联调需配置 GY_SCS_CONFIG 并取消仓储与孪生配置');
  if (scsReplay && (!scsOnly || port !== 0 || origin !== 'https://joint.invalid'))
    throw Error('安全联锁回放仅限本机临时测试实例');
  if (process.env.GY_SCS_CONFIG && !scsReplay && (!origin || !validScsOrigin(origin)))
    throw Error('请配置获批的工艺 HTTPS 源，不能使用本机、占位或仓储专项入口');
  if (dtsOnly && process.env.GY_SCS_CONFIG) throw Error('仅孪生模式不可启用安全许可');
  if (dtsOnly && (config || !process.env.GY_DTS_READ_TOKEN))
    throw Error('独立孪生联调需配置只读凭据并取消 GY_WMS_CONFIG');
  if (
    !isAbsolute(db || '') ||
    (!standalone &&
      !ehOnly &&
      !scsOnly &&
      !dtsOnly &&
      (!isAbsolute(config || '') || resolve(config) === resolve(db)))
  )
    throw Error('请分别指定配置文件 GY_WMS_CONFIG 和独立台账 PROCESS_DEMO_DB 的绝对路径');
  const cfg = readWarehouseConfig();
  if (!standalone && !ehOnly && !scsOnly && !dtsOnly && (!cfg?.expectedInstance || !cfg.exchangeWarehouse))
    throw Error('请配置仓储实例标识和仓库');
  const localReplay = cfg?.url.startsWith('http://127.0.0.1:') && cfg.expectedInstance === 'local-replay';
  if (
    !standalone &&
    !ehOnly &&
    !scsOnly &&
    !dtsOnly &&
    !localReplay &&
    (cfg.url !== 'https://bpoc-node6:18444' ||
      cfg.expectedInstance !== 'wms-s1-20261222.1' ||
      cfg.company !== 'LAB' ||
      cfg.owner !== 'LAB-A' ||
      cfg.exchangeWarehouse !== 'LAB-01' ||
      cfg.callbackPort !== 20910 ||
      process.env.NODE_TLS_REJECT_UNAUTHORIZED === '0')
  )
    throw Error('部署包仅用于约定的 node6 独立测试环境，请核对配置和证书校验');
  if (!localReplay || origin || key) {
    if (
      !origin?.startsWith('https://') ||
      new URL(origin).origin !== origin ||
      !/^[!-~]{32,256}$/.test(key || '') ||
      key === cfg?.send ||
      key === cfg?.receive
    )
      throw Error('请配置工艺 HTTPS 源 GY_PUBLIC_ORIGIN 和独立网关密钥 GY_GATEWAY_KEY');
  }
  const expected = Buffer.from(key || '');
  let journal, checkStore;
  const index = await readFile(new URL('./web/index.html', import.meta.url), 'utf8');
  const script = index.match(/src="(\/assets\/[\w.-]+\.js)"/)?.[1];
  if (!script) throw Error('工艺前端入口不完整');
  await readFile(new URL('./web' + script, import.meta.url));
  const server = createServer((req, res) => {
    res.setHeader('Cache-Control', 'no-store');
    res.setHeader('X-Content-Type-Options', 'nosniff');
    res.setHeader('X-Frame-Options', 'DENY');
    if (['/livez', '/readyz', '/actuator/health'].includes(req.url)) {
      if (req.method !== 'GET') return res.writeHead(405, { Allow: 'GET' }).end();
      let up = req.url === '/livez';
      if (!up && journal && checkStore) {
        try {
          up = checkStore();
        } catch {
          up = false;
        }
      }
      return res
        .writeHead(up ? 200 : 503, { 'Content-Type': 'application/json' })
        .end(JSON.stringify({ status: up ? 'UP' : 'DOWN' }));
    }
    const machine =
      /^\/api\/v1\/process\/(plans|executions|active-orders|timeline)(?:\?|$)/.test(req.url) ||
      req.url === revokePath ||
      ehPaths.includes(req.url);
    if (origin) {
      const supplied = Buffer.from(req.headers['x-process-gateway'] || '');
      if (
        supplied.length !== expected.length ||
        !timingSafeEqual(supplied, expected) ||
        'https://' + req.headers.host !== origin ||
        (!machine && req.method === 'POST' && req.headers.origin !== origin)
      )
        return res.writeHead(403).end();
    }
    if (!journal) return res.writeHead(503).end();
    if (machine || req.url === '/process-data') {
      Promise.resolve(journal(req, res, () => res.writeHead(404).end())).catch(() => res.writeHead(500).end());
    } else {
      serve(req, res).catch(() => res.writeHead(404).end());
    }
  });
  server.listen(port, podIP || '127.0.0.1');
  await once(server, 'listening');
  try {
    mountProcess({
      httpServer: server,
      readOnlyTemplates: true,
      publicOrigin: origin,
      authenticatedPodGateway: Boolean(podIP && standalone && origin && key),
      standalone,
      readiness(fn) {
        checkStore = fn;
      },
      scsReplay,
      middlewares: {
        use(handler) {
          journal = handler;
        },
      },
    });
  } catch (e) {
    server.close();
    throw e;
  }
  return server;
}

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
  const server = await start(process.env.GY_S1_POD_IP ? 8080 : 5182);
  console.log('工艺服务已启动，端口', server.address().port);
  for (const signal of ['SIGTERM', 'SIGINT']) process.once(signal, () => server.close());
}
