import { isBooking, issueBlocked } from '../src/process/exchange';
import { exEntry, exchangeCommand, performExchange, prepareExchange } from './process-exchange';
import { progress } from '../src/process/workflow';
import { latestSafety } from '../src/process/scs';
import { processRead } from './process-reads';
import { z } from 'zod';
import {
  readEH,
  acceptEH,
  ehPaths,
  ehCommand,
  guardEH,
  handleEH,
  stageReport,
  beforePermit,
} from './process-ehms';
import { DatabaseSync } from 'node:sqlite';
import { timingSafeEqual } from 'node:crypto';
import { mkdirSync } from 'node:fs';
import { homedir } from 'node:os';
import { dirname, join } from 'node:path';
import type { Connect, Plugin } from 'vite';
import { createTask, tasks, templates, withWarehouse, prepareIntake, type Intake } from '../src/process/routes';
import type { Entry } from '../src/process/workflow';
import { decide, receive } from '../src/process/engine';

import { readWarehouseConfig, startWarehouse, prepareWarehouse } from './process-wms';
import {
  acceptRevocation,
  readSafetyConfig,
  revokePath,
  performSafety,
  safetyCommand,
  verifySafety,
  bindingFor,
} from './process-scs';
const textField = z.string().trim().min(1).max(300);
const indexField = z.number().int().nonnegative();
const data = z.record(z.string().max(30), textField);
const command = z.object({
  task: textField,
  index: indexField,
  node: indexField,
  action: textField,
  system: textField,
  data,
});
const intake = z.object({
  id: textField,
  template: textField,
  quantity: z.number(),
  detail: textField,
  info: data,
});

export function mountProcess(server: {
  middlewares: { use: (handler: Connect.NextHandleFunction) => void };
  httpServer?: import('node:http').Server | import('node:http2').Http2SecureServer | null;
  publicOrigin?: string;
  scsReplay?: boolean;
  readOnlyTemplates?: boolean;
  authenticatedPodGateway?: boolean;
  standalone?: boolean;
  readiness?: (check: () => boolean) => void;
}) {
  const cfg = readWarehouseConfig();
  const dtsToken = process.env.GY_DTS_READ_TOKEN;
  const dtsOnly = process.env.GY_DTS_ONLY === '1';
  const scsToken = process.env.GY_SCS_READ_TOKEN;
  if (dtsOnly && (!dtsToken || cfg || scsToken || process.env.GY_SCS_CONFIG || process.env.GY_SCS_ONLY === '1'))
    throw Error('独立孪生模式只允许孪生读取，不得同时接入仓储或安全联锁');
  if (dtsToken && !dtsOnly && !(cfg && process.env.GY_DTS_WMS_SCOPE_CONFIRMED === '1'))
    throw Error('请启用独立孪生模式，或在获批共享仓储范围后配置 GY_DTS_WMS_SCOPE_CONFIRMED');
  const scs = readSafetyConfig([cfg?.send, cfg?.receive, process.env.GY_GATEWAY_KEY, dtsToken], server.scsReplay);
  const eh = readEH([
    cfg?.send,
    cfg?.receive,
    scs?.send,
    scs?.receive,
    scsToken,
    dtsToken,
    process.env.GY_GATEWAY_KEY,
  ]);
  if (eh && (dtsOnly || !process.env.PROCESS_DEMO_DB)) throw Error('请为设备健康联调指定独立台账');
  const validDtsToken =
    !!dtsToken &&
    /^[!-~]{32,256}$/.test(dtsToken) &&
    ![cfg?.send, cfg?.receive, process.env.GY_GATEWAY_KEY, process.env.GY_SCS_READ_TOKEN].includes(dtsToken);
  if (dtsToken && !validDtsToken) throw Error('请为数字孪生配置独立只读凭据，长度 32 至 256 个可见 ASCII 字符');
  const file = process.env.PROCESS_DEMO_DB || join(homedir(), '.project-b', 'process', 'operations.sqlite');
  mkdirSync(dirname(file), { recursive: true });
  const db = new DatabaseSync(file);
  db.exec(
    'PRAGMA busy_timeout=3000; CREATE TABLE IF NOT EXISTS journal (seq INTEGER PRIMARY KEY, payload TEXT NOT NULL)',
  );
  const busy = new Set<string>();
  const isolated = db.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='s1_only_scope'").get();
  if (
    (isolated && !server.standalone) ||
    (server.standalone &&
      !isolated &&
      db
        .prepare(
          "SELECT 1 FROM sqlite_master WHERE type='table' AND name IN ('dts_only_scope','scs_scope','ehms_scope') UNION ALL SELECT 1 FROM journal LIMIT 1",
        )
        .get())
  ) {
    db.close();
    throw Error('独立工艺验证台账与其他系统台账不可混用');
  }
  if (server.standalone) db.exec('CREATE TABLE IF NOT EXISTS s1_only_scope (id INTEGER PRIMARY KEY)');
  const wms = cfg
    ? { ui: cfg.ui || cfg.url, goods: cfg.goods, exchangeWarehouse: cfg.exchangeWarehouse }
    : undefined;
  function snapshot() {
    const sources: Intake[] = [];
    const entries: Entry[] = [];
    const rows = db.prepare('SELECT payload FROM journal ORDER BY seq').all();
    for (const row of rows) {
      const item = JSON.parse(String(row.payload));
      if (item.source) sources.push(item.source);
      else entries.push(item.entry);
    }
    tasks.splice(0, tasks.length, ...withWarehouse([...templates, ...sources.map(createTask)], wms));
    return {
      revision: rows.length,
      sources,
      entries,
      wms,
      scs: !!scs,
      ehms: !!eh,
      standalone: !!server.standalone,
    };
  }
  const store = {
    read: snapshot,
    append: (entry: Entry) => {
      db.prepare('INSERT INTO journal(payload) VALUES (?)').run(JSON.stringify({ entry }));
    },
  };
  const pinned = db.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='scs_scope'").get();
  // The two GETs cover a whole ledger. Never publish a pre-existing unclassified ledger as DTS-only.
  const dtsPinned = db.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='dts_only_scope'").get();
  const ehPinned = db.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='ehms_scope'").get();
  if (ehPinned && !eh) {
    db.close();
    throw Error('设备健康已绑定，禁止取消配置后继续使用原台账');
  }
  if (!dtsOnly && dtsPinned) {
    db.close();
    throw Error('孪生专用台账不能切换为仓储、安全联锁或其他模式，请另选台账');
  }
  if (dtsOnly && !dtsPinned) {
    if (pinned || db.prepare('SELECT 1 FROM journal LIMIT 1').get()) {
      db.close();
      throw Error('首次启用独立孪生模式须使用全新空台账，不能接管已有业务记录');
    }
    db.exec('CREATE TABLE dts_only_scope (id INTEGER PRIMARY KEY CHECK(id=1))');
  }
  if (!scs && (pinned || snapshot().entries.some((e) => e.scs))) {
    db.close();
    throw Error('该台账已启用安全联锁，请恢复安全配置，禁止降级为手工许可');
  }
  if (scs) {
    const scope = JSON.stringify(scs.scope);
    db.exec('CREATE TABLE IF NOT EXISTS scs_scope (id INTEGER PRIMARY KEY, scope TEXT NOT NULL)');
    db.prepare('INSERT OR IGNORE INTO scs_scope VALUES (1,?)').run(scope);
    if (db.prepare('SELECT scope FROM scs_scope WHERE id=1').get()?.scope !== scope) {
      db.close();
      throw Error('台账绑定的安全项目、区域或场站不符');
    }
  }
  if (ehPinned || eh) {
    if (!eh || (!ehPinned && snapshot().revision)) {
      db.close();
      throw Error('设备健康须从空台账启用，已绑定台账禁止丢失配置');
    }
    db.exec('CREATE TABLE IF NOT EXISTS ehms_scope (id INTEGER PRIMARY KEY, scope TEXT NOT NULL)');
    const scope = JSON.stringify([eh.project, eh.areaCode, eh.bindings]);
    db.prepare('INSERT OR IGNORE INTO ehms_scope VALUES(1,?)').run(scope);
    if (db.prepare('SELECT scope FROM ehms_scope WHERE id=1').get()?.scope !== scope) {
      db.close();
      throw Error('设备健康台账范围或设备映射变更，请核对原配置');
    }
  }
  const bridge = cfg
    ? startWarehouse(cfg, tasks, snapshot, (entry) =>
        db.prepare('INSERT INTO journal(payload) VALUES (?)').run(JSON.stringify({ entry })),
      )
    : null;
  server.httpServer?.once('close', () => {
    bridge?.close();
    db.close();
  });
  const probe = db.prepare('SELECT seq FROM journal ORDER BY seq DESC LIMIT 1');
  server.readiness?.(() => {
    probe.get();
    return !bridge || bridge.ready();
  });
  server.middlewares.use(async (req, res, next) => {
    if (req.url === revokePath) return acceptRevocation(scs, store, tasks, req, res);
    if (ehPaths.includes(req.url || '')) return acceptEH(eh, store, tasks, req, res);
    const url = new URL('http://127.0.0.1' + (req.url || '/'));
    const read = url.pathname.match(/^\/api\/v1\/process\/(plans|executions|active-orders|timeline)$/);
    if (read) {
      res.setHeader('Cache-Control', 'no-store');
      const dts = read[1] === 'plans' || read[1] === 'executions';
      const token = dts ? dtsToken : scsToken;
      if (req.method !== 'GET') {
        res.setHeader('Allow', 'GET');
        res.writeHead(405).end();
        return;
      }
      const actual = Buffer.from(req.headers.authorization || '');
      const expected = Buffer.from('Bearer ' + token);
      if (
        !token ||
        token.length < 32 ||
        actual.length !== expected.length ||
        !timingSafeEqual(actual, expected) ||
        req.socket.remoteAddress !== '127.0.0.1'
      ) {
        res.writeHead(403).end();
        return;
      }
      if (
        [...url.searchParams.keys()].some((k) => k !== 'taskId') ||
        url.searchParams.getAll('taskId').length > 1 ||
        (url.searchParams.has('taskId') && !url.searchParams.get('taskId')?.trim())
      ) {
        res.writeHead(400).end();
        return;
      }
      const id = url.searchParams.get('taskId') || undefined;
      if (read[1] === 'timeline' && (!id || id.length > 128)) {
        res.writeHead(400).end();
        return;
      }
      const current = snapshot();
      // 孪生只发布本台账真实接入的任务，排除界面自带的四张演示样单。
      const data = processRead(read[1], tasks.slice(templates.length), current.entries, id);
      if (scs && read[1] === 'active-orders')
        for (const row of data) {
          if (!('workPosition' in row)) continue;
          const task = tasks.find((t) => t.id === row.taskId)!;
          try {
            row.workPosition = bindingFor(scs, task, progress(task, current.entries)).workPosition;
          } catch {
            row.workPosition = null;
            row.device = null;
          }
        }
      res.setHeader('Content-Type', 'application/json;charset=utf-8');
      res.end(JSON.stringify({ revision: current.revision, data }));
      return;
    }
    if (!['/process-data', '/production-dispatch/process-data'].includes(req.url ?? '')) return next();
    if (/^Bearer\s/i.test(req.headers.authorization || '')) return res.writeHead(403).end();
    const allowedHost = server.publicOrigin
      ? 'https://' + req.headers.host === server.publicOrigin
      : /^127\.0\.0\.1:\d+$|^localhost:\d+$/.test(req.headers.host || '');
    if (
      (cfg || eh || dtsToken || scsToken || server.publicOrigin) &&
      (!allowedHost ||
        (!server.authenticatedPodGateway &&
          !['127.0.0.1', '::1', '::ffff:127.0.0.1'].includes(req.socket.remoteAddress || '')) ||
        (req.method === 'POST' && req.headers.origin !== (server.publicOrigin ?? 'http://' + req.headers.host)))
    ) {
      res.writeHead(403).end('{}');
      return;
    }
    res.setHeader('Content-Type', 'application/json; charset=utf-8');
    res.setHeader('Cache-Control', 'no-store');
    if (req.method === 'GET') return res.end(JSON.stringify(snapshot()));
    if (
      req.method !== 'POST' ||
      req.headers['content-type'] !== 'application/json' ||
      (req.headers.origin &&
        req.headers.origin !== 'http://' + req.headers.host &&
        req.headers.origin !== 'https://' + req.headers.host)
    ) {
      res.statusCode = 403;
      return res.end('{}');
    }
    let transaction = false;
    try {
      let body = '';
      req.setEncoding('utf8');
      for await (const chunk of req) {
        body += chunk;
        if (body.length > 16000) throw Error();
      }
      const payload = JSON.parse(body);
      const revision = payload.revision;
      const source = payload.source ? intake.parse(payload.source) : undefined;
      if (
        server.readOnlyTemplates &&
        templates.some(
          (t) => t.id === payload.exchange?.task || t.id === payload.entry?.task || t.id === payload.safety?.task,
        )
      )
        throw Error('联调环境的示例工单仅供查阅，请使用新原单号和批次接入任务');
      if (payload.ehms) {
        if (!eh) throw Error('未启用设备健康');
        const cmd = ehCommand.parse(payload.ehms);
        if (snapshot().revision !== revision) {
          res.statusCode = 409;
          throw Error('工单已更新');
        }
        const task = tasks.find((t) => t.id === cmd.task && t.id !== t.template);
        if (!task || busy.has(task.id)) throw Error('请使用新工单或等待原请求完成');
        busy.add(task.id);
        try {
          await handleEH(eh, store, task, cmd);
          return res.end(JSON.stringify(snapshot()));
        } finally {
          busy.delete(task.id);
        }
      }
      if (payload.safety) {
        if (!scs) throw Error('未启用安全联锁');
        const cmd = safetyCommand.parse(payload.safety);
        if (snapshot().revision !== revision) {
          res.statusCode = 409;
          throw Error('工单已更新');
        }
        const task = tasks.find((t) => t.id === cmd.task && t.id !== t.template);
        if (!task || busy.has(task.id)) throw Error('工单不存在或正在核对');
        busy.add(task.id);
        try {
          if (eh) {
            const state = progress(task, snapshot().entries);
            if (
              cmd.action === 'request' ||
              (cmd.action === 'retry' && latestSafety(state)?.pending?.action === 'request')
            ) {
              await beforePermit(eh, task, state);
              if (snapshot().revision !== revision) throw Error('设备核对期间工单已变化');
            }
          }
          await performSafety(scs, store, task, cmd);
          return res.end(JSON.stringify(snapshot()));
        } finally {
          busy.delete(task.id);
        }
      }
      if (payload.exchange) {
        if (!cfg?.exchangeWarehouse || !bridge?.ready()) throw Error('仓储扩展或唯一回调服务未就绪');
        const cmd = exchangeCommand.parse(payload.exchange);
        const start = snapshot();
        if (start.revision !== revision) {
          res.statusCode = 409;
          throw Error();
        }
        const t = tasks.find((t) => t.id === cmd.task);
        if (!t || busy.has(t.id)) throw Error('工单不存在或仓储操作处理中');
        const state = progress(t, start.entries);
        const x = prepareExchange(t, state, cmd, cfg);
        const insert = db.prepare('INSERT INTO journal(payload) VALUES (?)');
        busy.add(t.id);
        try {
          // 先持久化原号和原请求，再执行网络操作。进程中断后按原号查证。
          if (x.pending && cmd.action !== 'retry')
            insert.run(JSON.stringify({ entry: exEntry(t, state, x, cmd, '待仓储确认') }));
          const entries = await performExchange(t, state, x, cmd, cfg);
          db.exec('BEGIN IMMEDIATE');
          transaction = true;
          const latest = progress(t, snapshot().entries);
          if (latest.index !== state.index || latest.received !== state.received) {
            res.statusCode = 409;
            throw Error();
          }
          for (const entry of entries) insert.run(JSON.stringify({ entry }));
          db.exec('COMMIT');
          transaction = false;
          return res.end(JSON.stringify(snapshot()));
        } finally {
          busy.delete(t.id);
        }
      }
      const request = source ? undefined : command.parse(payload.entry);
      let verified: Awaited<ReturnType<typeof guardEH>>;
      if ((scs || eh) && request) {
        const start = snapshot(),
          task = tasks.find((t) => t.id === request.task);
        if (!task || busy.has(task.id)) throw Error('工单不存在或正在核对');
        if (start.revision !== revision) {
          res.statusCode = 409;
          throw Error('工单已更新');
        }
        busy.add(task.id);
        try {
          const state = progress(task, start.entries);
          if (scs) await verifySafety(scs, task, state, request, store);
          if (eh) verified = await guardEH(eh, task, state, request);
        } finally {
          busy.delete(task.id);
        }
      }
      // 记账时再次核验仓储流水与冻结状态，页面早先读到的结果不能作为最终依据。
      let checkEntry: Entry | undefined;
      if (cfg?.exchangeWarehouse && request && ['协同回执', '补记原结果'].includes(request.action)) {
        const start = snapshot();
        const t = tasks.find((t) => t.id === request.task);
        if (t && revision === start.revision) {
          const state = progress(t, start.entries);
          if (state.exchange && isBooking(state)) {
            if (busy.has(t.id)) throw Error('仓储操作处理中');
            decide(t, start.entries, request);
            busy.add(t.id);
            try {
              const cmd = { task: t.id, action: 'performance', kind: 'ORDER' } as const;
              [checkEntry] = await performExchange(t, state, prepareExchange(t, state, cmd, cfg), cmd, cfg);
            } finally {
              busy.delete(t.id);
            }
          }
        }
      }
      db.exec('BEGIN IMMEDIATE');
      transaction = true;
      const current = snapshot();
      if (revision !== current.revision) {
        res.statusCode = 409;
        throw Error();
      }
      const insert = db.prepare('INSERT INTO journal(payload) VALUES (?)');
      let selected: string | undefined;
      let commands: Entry[] = [];
      if (source) {
        const result = prepareIntake(source, current.revision + 1);
        if (result.duplicate) selected = result.duplicate.id;
        else if (result.source) {
          const task = createTask(result.source);
          selected = task.id;
          commands = receive(task, current.entries);
          insert.run(JSON.stringify({ source: result.source }));
        }
      } else if (request) {
        const task = tasks.find((t) => t.id === request.task);
        if (!task) throw Error('未找到原任务');
        if (busy.has(task.id)) throw Error('请等待本单仓储操作完成');
        if (checkEntry?.exchange) {
          const x = checkEntry.exchange;
          if (x.error || issueBlocked(x)) {
            insert.run(JSON.stringify({ entry: checkEntry }));
            db.exec('COMMIT');
            transaction = false;
            throw Error(x.error || '本单出现冻结或盘点差异，已暂停核查');
          }
          current.entries.push(checkEntry);
        }
        commands = decide(task, current.entries, request);
        if (eh) {
          if (verified && verified.end <= Date.now()) throw Error('设备状态或复测已经过期');
          const state = progress(task, current.entries);
          for (const e of commands) {
            if (verified && e.action === request.action)
              e.ehms = { device: verified.device, check: verified.check, recheck: verified.checks };
            stageReport(eh, task, state, e);
            if (
              e.ehms?.report &&
              current.entries.some((v) => v.ehms?.report?.eventId === e.ehms?.report?.eventId)
            )
              throw Error('设备实绩事件号已存在，请核对原单');
          }
        }
        if (scs)
          for (const entry of commands) {
            if (entry.code === '库内桥机接手' && entry.advance) {
              const x = latestSafety(progress(task, current.entries));
              if (!x?.indoor || !x.permit || !x.binding || Date.parse(x.permit.validUntil) <= Date.now())
                throw Error('请先独立核验室内桥机许可');
              Object.assign(entry.data!, {
                设备编号: x.binding.deviceId,
                作业区域: x.binding.workPosition,
                许可区域: x.binding.workPosition,
                许可号: x.permit.permitId,
                许可到期: x.permit.validUntil,
                许可状态: '有效',
                清场结论: '通过',
                清场范围: x.permit.fences.join('、'),
              });
            }
          }
        if (checkEntry && commands.length) commands.unshift(checkEntry);
        for (const e of commands) {
          if (['派发仓储入库', '重试仓储派发'].includes(e.action) && !e.fault) {
            if (!bridge?.ready() || !cfg) throw Error('仓储回传服务未就绪，请核对本地联调配置和回调端口');
            prepareWarehouse(task, e, current.entries, cfg);
          }
        }
      }
      for (const entry of commands) insert.run(JSON.stringify({ entry }));
      db.exec('COMMIT');
      transaction = false;
      res.end(JSON.stringify({ ...snapshot(), selected, reused: commands.length === 0 }));
    } catch (err) {
      if (transaction) db.exec('ROLLBACK');
      if (res.statusCode !== 409) res.statusCode = 400;
      res.end(
        JSON.stringify({
          ...snapshot(),
          error: err instanceof Error && !(err instanceof z.ZodError) ? err.message : '请核对必填字段和回执格式',
        }),
      );
    }
  });
}
export function processService(): Plugin {
  return { name: 'process-journal', configureServer: mountProcess, configurePreviewServer: mountProcess };
}
