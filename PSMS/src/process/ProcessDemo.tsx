import { WarehouseExchange } from './WarehouseExchange';
import { SafetyExchange } from './SafetyExchange';
import { isInbound, warehouseStatus, warehouseWait } from './warehouse';
import { useEffect, useState, useSyncExternalStore } from 'react';
import {
  Alert,
  Button,
  Card,
  ConfigProvider,
  Descriptions,
  Collapse,
  Modal,
  Select,
  Space,
  Table,
  Tag,
} from 'antd';
import zhCN from 'antd/locale/zh_CN';
import {
  BrowserRouter,
  Navigate,
  Route,
  Routes,
  useNavigate,
  useParams,
  useSearchParams,
} from 'react-router-dom';
import SkeletonLayout from '../layouts/SkeletonLayout';
import { appBasePath } from '../runtime/appBasePath';
import { usePreferenceStore } from '../stores/preference';
import { getAppTheme } from '../styles/theme';
import { getJournal, legacyMode, subscribe, syncJournal } from './journal';
import { HealthExchange } from './HealthExchange';
import Workbench, { RouteStrip } from './Workbench';
import { workSummary } from './planning';
import { OperationForm } from './Operations';
import { flows, modules } from './catalog';
import { tasks, type Task } from './routes';
import { operations, lastPosition, oldLine } from './actions';
import { netWeight } from './engine';
import { nextPage, type Entry } from './workflow';
import { dtsTarget } from './dts';

function Trail({ entries }: { entries: Entry[] }) {
  return (
    <Table
      size="small"
      scroll={{ x: 840 }}
      pagination={{ pageSize: 8 }}
      rowKey="id"
      dataSource={[...entries].reverse().map((e, id) => ({ ...e, id }))}
      expandable={{
        expandedRowRender: (e) => (
          <Descriptions
            size="small"
            column={{ xs: 1, md: 2 }}
            items={Object.entries(e.data ?? {})
              .filter(([key]) => key !== '回执原文')
              .map(([key, value]) => ({ key, label: key, children: value }))}
          />
        ),
        rowExpandable: (e) => !!e.data,
      }}
      columns={[
        {
          title: '发生时间 / 接收时间',
          render: (_, e) => (
            <div>
              {e.data?.发生时间?.replace('T', ' ') || '—'}
              <br />
              {new Date(e.time).toLocaleString('zh-CN')}
            </div>
          ),
        },
        {
          title: '工序与事件',
          render: (_, e) => (
            <>
              {e.code || e.action}
              <div>{e.data?.来源事件号}</div>
            </>
          ),
        },
        { title: '来源或接收方', dataIndex: 'system' },
        {
          title: '凭据与核对结果',
          render: (_, e) => (
            <>
              {e.fault ? <Tag color="red">{e.fault}</Tag> : null}
              {e.voucher || e.note}
              <div>
                {e.data?.实际位置} {e.incident} {e.origin}
              </div>
            </>
          ),
        },
      ]}
    />
  );
}

function Desk() {
  const navigate = useNavigate();
  const { view } = useParams();
  const [params] = useSearchParams();
  const { entries, revision, wms, scs, ehms, standalone } = useSyncExternalStore(subscribe, getJournal);
  const [error, setError] = useState('');
  const [review, setReview] = useState('');
  const [, refresh] = useState(0);
  useEffect(() => {
    const sync = () =>
      syncJournal()
        .then(() => {
          setError('');
          refresh((x) => x + 1);
        })
        .catch(() => setError('工单服务连接失败，正在重试'));
    void sync();
    const timer = window.setInterval(sync, 5000);
    return () => window.clearInterval(timer);
  }, []);
  if (revision < 0) return <Alert title={error || '正在读取工单台账'} />;
  if (legacyMode) return <Trail entries={entries} />;
  const page = modules.find((m) => m[0] === view);
  if (!page) return <Navigate replace to="/process/tasks" />;
  const fromDts = params.get('from') === 'dts';
  const target = fromDts && view ? dtsTarget(view, params, entries) : undefined;
  if (fromDts) {
    if (!target || !tasks.some((t) => t.id === target.id && t.template !== t.id))
      return <Alert type="warning" title="未找到孪生关联的工单或异常记录" />;
    if (!params.has('task')) {
      const search = new URLSearchParams({ from: 'dts', task: target.id });
      if (target.incident) search.set('exceptionId', target.incident);
      else search.set('taskId', target.id);
      return <Navigate replace to={'/process/' + view + '?' + search} />;
    }
  }
  const selected = params.get('task');
  const task =
    tasks.find((t) => t.id === selected) ??
    tasks.map((t) => workSummary(t, entries)).sort((a, b) => a.rank - b.rank)[0].task;
  const go = (path: string, id = task.id) => navigate('/process/' + path + '?task=' + encodeURIComponent(id));
  const renderForms = (t: Task, p: string) => {
    const { state } = workSummary(t, entries);
    const ops = operations(t, entries, state).filter((o) => o.page === p);
    const forms = ops.map((op) => ({
      op,
      form: (
        <OperationForm
          key={[t.id, op.action, state.history.length].join('-')}
          task={t}
          state={state}
          op={op}
          entries={entries}
          done={(rows) => {
            setReview('');
            const path = nextPage(t, rows);
            go(path, t.id);
          }}
        />
      ),
    }));
    const optional = forms.filter(({ op }) =>
      ['追加更正', '迟到事件', '巡检登记', '故障通知', '拒绝任务', '重新匹配'].includes(op.action),
    );
    return (
      <Space orientation="vertical" style={{ width: '100%' }} size="middle">
        {forms.filter((v) => !optional.includes(v)).map((v) => v.form)}
        {optional.length > 0 && (
          <Collapse
            items={optional.map(({ op, form }) => ({ key: op.action, label: op.label, children: form }))}
          />
        )}
      </Space>
    );
  };
  const job = workSummary(task, entries);
  const { state: s, history, step, amount, remaining, reason, status } = job;
  const next = nextPage(task, entries);
  const info = task.info,
    f = s.facts;
  const pending = tasks.find((t) => t.id === review);
  const prior = pending && oldLine(pending, entries);
  const tasksPage = view === 'tasks';
  const returnTo = () =>
    s.pendingChange
      ? go('tasks', s.pendingChange)
      : next === 'tasks' && !s.accepted
        ? setReview(task.id)
        : go(next);
  const rows = flows[task.template].flatMap((stage, i) =>
    stage.map((n, j) => ({ ...n, i, j, id: task.id + '-' + (i + 1) + '-' + (j + 1) })),
  );
  const active = s.historic ? [] : rows.filter((n) => view === 'split' || n.page === view);
  const net = task.template === 'FY-1202' ? netWeight(s) : NaN;
  return (
    <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
      {standalone && <Alert type="info" showIcon title="工艺独立测试环境 · 工单仅保存在测试台账，未连接外部子系统。" />}
      {error && <Alert showIcon type="error" title={error} />}
      {target?.incident && (
        <Card
          size="small"
          title={'孪生关联异常 · ' + target.incident}
          extra={
            <Tag color={s.alarm?.incident === target.incident ? 'orange' : 'default'}>
              {s.alarm?.incident === target.incident ? status : '历史记录'}
            </Tag>
          }
        >
          <Trail key={target.incident} entries={history.filter((e) => e.incident === target.incident)} />
        </Card>
      )}
      {selected && !tasks.some((t) => t.id === selected) && (
        <Alert type="warning" title="未找到指定工单，请核对任务编号" />
      )}
      {tasksPage && s.active && next === 'tasks' && (
        <Alert
          showIcon
          title={'待接收正式调车任务 · ' + task.id}
          action={
            <Button onClick={() => document.getElementById('rail-task')?.scrollIntoView()}>前往核对</Button>
          }
        />
      )}
      {tasksPage && <Workbench entries={entries} selected={selected} go={go} accept={(t) => setReview(t.id)} />}
      {ehms && !tasksPage && (s.accepted || view === 'exceptions') && (
        <HealthExchange key={task.id} task={task} state={s} entries={entries} />
      )}
      <Modal
        title={pending ? '核对来源单 · ' + pending.id : ''}
        open={!!pending}
        footer={null}
        width={820}
        onCancel={() => setReview('')}
      >
        {pending && (
          <Space orientation="vertical" style={{ width: '100%' }}>
            <div>
              {pending.route} · {pending.detail} · {pending.quantity} {pending.unit}
            </div>
            <div>
              {pending.info.来源系统} / {pending.info.原单号} · V{pending.info.版本} · 行 {pending.info.明细号} ·{' '}
              {pending.info.变更类型}
            </div>
            <div>
              {pending.info.开始时间} 至 {pending.info.结束时间}
            </div>
            {prior && (
              <Alert
                type="warning"
                title={
                  '原单 ' +
                  prior.id +
                  ' · V' +
                  prior.info.版本 +
                  ' · 已完成 ' +
                  workSummary(prior, entries).amount +
                  prior.unit
                }
                description={prior.detail}
              />
            )}
            {renderForms(pending, 'tasks')}
          </Space>
        )}
      </Modal>
      {!tasksPage && (
        <>
          {['exceptions', 'recovery'].includes(view!) && (
            <Card size="small" title="受影响工单">
              <Space wrap>
                {tasks
                  .map((t) => workSummary(t, entries))
                  .filter((r) => r.state.held)
                  .map((r) => (
                    <Button key={r.task.id} onClick={() => go(view!, r.task.id)}>
                      {r.task.id} · {r.reason}
                    </Button>
                  ))}
                {!tasks.some((t) => workSummary(t, entries).state.held) && '暂无挂起任务'}
              </Space>
            </Card>
          )}
          <Card
            title={page[1]}
            extra={
              <Select
                showSearch
                aria-label="选择来源单"
                value={task.id}
                popupMatchSelectWidth={false}
                options={tasks.map((t) => ({
                  value: t.id,
                  label: t.id + ' · ' + t.route + ' · ' + t.info.原单号,
                }))}
                onChange={(id) => go(view!, id)}
              />
            }
          >
            {!s.historic && <RouteStrip job={job} />}
            <div className="gy-reason" style={{ marginBottom: 14 }}>
              {reason}
            </div>
            <Descriptions
              size="small"
              column={{ xs: 1, md: 2 }}
              items={[
                {
                  key: 'org',
                  label: '来源单',
                  children: info.来源系统 + ' / ' + info.原单号 + ' · V' + info.版本 + ' · 行 ' + info.明细号,
                },
                { key: 's', label: '状态', children: <Tag color={s.held ? 'orange' : 'blue'}>{status}</Tag> },
                { key: 'd', label: '作业明细', children: task.detail },
                { key: 'time', label: '时间窗', children: info.开始时间 + ' 至 ' + info.结束时间 },
                {
                  key: 'qty',
                  label: '已完成 / 计划量',
                  children: amount + ' / ' + task.quantity + ' ' + task.unit,
                },
                { key: 'remaining', label: '剩余量', children: remaining + ' ' + task.unit },
                { key: 'w', label: '仓储确认', children: s.resource || '待匹配' },
                { key: 'position', label: '最后位置', children: lastPosition(s) },
                { key: 'j', label: '当前工序', children: step?.title ?? '已完成全部工序' },
                { key: 'next', label: '作业要求', children: step?.action || '按原单反馈实绩' },
                {
                  key: 'permit',
                  label: '许可 / 有效期',
                  children: f.许可号 ? f.许可号 + ' · ' + f.许可到期 : '—',
                },
                { key: 'order', label: '当前指令', children: s.sent?.data?.指令号 || '—' },
              ]}
            />
            {next !== view && (
              <Button type="primary" style={{ marginTop: 12 }} onClick={returnTo}>
                {job.button} · {modules.find((m) => m[0] === next)?.[1]}
              </Button>
            )}
          </Card>
        </>
      )}
      {s.historic && <Alert showIcon title="历史工单按原始记录展示，未补签新版核验项。" />}
      {s.held && (
        <Alert
          type="warning"
          showIcon
          title={(s.alarm?.incident || task.id) + ' · ' + reason}
          description={
            '最后位置 ' +
            lastPosition(s) +
            ' · 影响范围 ' +
            (s.alarm?.data?.影响范围 ||
              task.steps
                .slice(s.index)
                .map((v) => v.title)
                .join(' → ')) +
            ' · ' +
            (s.alarm?.data?.责任岗位 || step?.role || '结果核实岗')
          }
        />
      )}
      {view === 'orders' && task.template === 'FY-1202' && (
        <Alert title="罐车从场区右侧道路进入。筒仓与地磅之间的路线待现场确定。" />
      )}
      {view === 'results' && Number.isFinite(net) && (
        <Alert
          title={
            '原磅净重 ' +
            net +
            ' 吨 · 设备实装 ' +
            amount +
            ' 吨 · 差额 ' +
            Number((net - amount).toFixed(3)) +
            ' 吨'
          }
          description="按计量侧确认口径反馈，差异须先复核。"
        />
      )}
      {view === 'results' && s.historic && (
        <Card title="原工单回执">
          <Trail entries={history} />
        </Card>
      )}
      {view === 'results' && !s.historic && (
        <Card title="原始磅单、记账与铁路交回凭据">
          <Trail
            entries={history.filter(
              (e) =>
                e.exchange ||
                e.wms ||
                e.data?.磅单号 ||
                e.data?.记账凭据 ||
                e.data?.正式调车单 ||
                e.action === '反馈并归档' ||
                e.code === '计量确认',
            )}
          />
        </Card>
      )}
      {view === 'split' && s.matched.length > 0 && (
        <Card title="仓储分配明细">
          <Trail entries={s.matched} />
        </Card>
      )}
      {!tasksPage && wms?.exchangeWarehouse && s.accepted && !s.exchange && !s.historic && (
        <Alert
          type="info"
          showIcon
          title={
            task.template === 'FY-1202'
              ? '罐车发运暂用演示回执，仓储扩展仅支持钢材出库。'
              : '此工单按受理时的原流程办理，未启用仓储扩展。'
          }
        />
      )}
      {!tasksPage && s.exchange && <WarehouseExchange key={task.id} task={task} state={s} go={go} />}
      {!tasksPage && scs && s.accepted && !s.closed && !s.finished && !target?.incident && (
        <SafetyExchange key={task.id} task={task} state={s} />
      )}
      {!tasksPage && !s.exchange && isInbound(task) && (s.wms || (wms && !s.historic && s.index === 0)) && (
        <Card
          size="small"
          title="仓储系统 · 入库联动"
          extra={
            wms && (
              <Button href={wms.ui + '/#/stockin'} target="_blank" rel="noopener noreferrer">
                打开仓储系统
              </Button>
            )
          }
        >
          <Space orientation="vertical" style={{ width: '100%' }}>
            {s.wms ? (
              <>
                <Descriptions
                  size="small"
                  column={{ xs: 1, md: 2 }}
                  items={[
                    {
                      key: 'state',
                      label: '状态',
                      children: (
                        <Tag color={s.wms.status === 'FULLY_RECEIVED' ? 'green' : 'blue'}>
                          {warehouseStatus[s.wms.status]}
                        </Tag>
                      ),
                    },
                    { key: 'doc', label: '仓储任务号', children: s.wms.id },
                    { key: 'code', label: '物料 / 批次', children: s.wms.good + ' / ' + task.info.批次 },
                    {
                      key: 'warehouse',
                      label: '目的仓 / 入库单',
                      children: [s.wms.warehouse, s.wms.order].filter(Boolean).join(' / ') || '待确认',
                    },
                    {
                      key: 'q',
                      label: '仓储实收',
                      children: s.wms.received + ' / ' + task.quantity + ' ' + task.unit,
                    },
                    { key: 'r', label: '最近收货凭据', children: s.wms.operation || '待收货' },
                  ]}
                />
                {['FAILED', 'REJECTED'].includes(s.wms.status) && (
                  <Alert type="error" title={history.filter((e) => e.wms).at(-1)?.note} />
                )}
                {warehouseWait(s) && (
                  <Alert
                    type="info"
                    title={warehouseWait(s)}
                    description="仓储人员在入库管理中办理，收到回执后自动更新。"
                  />
                )}
              </>
            ) : (
              <Alert type="info" title="派发后将在本地仓储系统生成到货任务。请核对物料、批次、单位和计划数量。" />
            )}
            <span>仓储确认目的仓后，具体货位或筒仓预留仍按现场凭据核验。</span>
          </Space>
        </Card>
      )}
      {(!target?.incident || target.incident === s.alarm?.incident) &&
        (!tasksPage || (s.active && next === 'tasks')) && <div id="rail-task">{renderForms(task, view!)}</div>}
      {active.length > 0 && !tasksPage && (
        <Card title="工序工单与交接要求">
          <Table
            rowKey="id"
            size="small"
            pagination={false}
            scroll={{ x: 780 }}
            dataSource={active}
            columns={[
              { title: '子任务号', dataIndex: 'id' },
              { title: '工单', render: (_, r) => task.steps[r.i].title },
              { title: '节点', dataIndex: 'title' },
              { title: '关联岗位或系统', dataIndex: 'system' },
              { title: '交接形式', render: (_, r) => (r.dispatch ? '业务指令及回执' : '来源核验') },
              {
                title: '状态',
                render: (_, r) =>
                  r.i < s.index || (r.i === s.index && r.j < s.received) ? (
                    <Tag color="green">已确认</Tag>
                  ) : r.i === s.index && r.j === s.received ? (
                    <Tag color="blue">{status}</Tag>
                  ) : (
                    '等待前序'
                  ),
              },
            ]}
          />
        </Card>
      )}
      {view === 'records' && s.accepted && !s.historic && (
        <Card title="工单状态与工序时序">
          <Descriptions
            size="small"
            column={{ xs: 1, md: 2 }}
            items={[
              { key: 'v', label: '工单 / 状态版本', children: task.id + ' / ' + history.length },
              { key: 'd', label: '货种与规格', children: f.料种 || f.钢种 + ' ' + f.规格 },
              { key: 'work', label: '当前节点', children: s.current?.title || status },
              {
                key: 't',
                label: '最近接收',
                children: history.at(-1)?.time && new Date(history.at(-1)!.time).toLocaleString('zh-CN'),
              },
              { key: 'eq', label: '关联设备', children: f.设备编号 || '待确认' },
              {
                key: 'loc',
                label: '工位与仓位',
                children: [f.目标工位, s.resource].filter(Boolean).join(' · ') || '待确认',
              },
              {
                key: 'ref',
                label: '调车单 / 车厢',
                children: [f.正式调车单, f.车厢].filter(Boolean).join(' · ') || '—',
              },
              { key: 'plate', label: '实际车组或车牌', children: f.实际车组 || f.车牌 || f.车组 || '待绑定' },
            ]}
          />
        </Card>
      )}
      {['exceptions', 'recovery', 'records'].includes(view!) && (
        <Card title="原单时间线与凭据">
          <Trail entries={history} />
        </Card>
      )}
    </Space>
  );
}
export default function ProcessDemo() {
  const theme = usePreferenceStore((s) => s.theme);
  return (
    <ConfigProvider locale={zhCN} theme={getAppTheme(theme)}>
      <BrowserRouter basename={appBasePath || undefined}>
        <Routes>
          <Route element={<SkeletonLayout processDemo />}>
            <Route path="/process/:view" element={<Desk />} />
            <Route path="*" element={<Navigate replace to="/process/tasks" />} />
          </Route>
        </Routes>
      </BrowserRouter>
    </ConfigProvider>
  );
}
