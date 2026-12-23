import { useState } from 'react';
import { Alert, Button, Card, Form, Input, Space, Tag, Table, Popconfirm, Descriptions } from 'antd';
import { syncJournal } from './journal';
import { nextPage, type Task, type State } from './workflow';
import {
  assignedQty,
  canReserve,
  firstBay,
  positionIssue,
  steelTrial,
  trialHoldIssue,
  mappedGood,
  liveHold,
  steelOut,
  issueBlocked,
  type RequestEx,
  type QueryKind,
} from './exchange';
import { warehouseWait } from './warehouse';
import type { Data } from './routes';

export function WarehouseExchange({
  task: t,
  state: s,
  go,
}: {
  task: Task;
  state: State;
  go: (page: string) => void;
}) {
  const [busy, setBusy] = useState(false),
    [error, setError] = useState('');
  const [requirements, setRequirements] = useState(
    '仓储核对员按预留货位、批次及件料逐捆核对，按实际拣货和发运量反馈凭据。',
  );
  const x = s.exchange!,
    h = x.hold,
    w = s.wms,
    p = x.performance,
    out = steelOut(t);
  const order = x.order?.wmsOrderCode || w?.order;
  const trial = steelTrial(x.line);
  const receipts = w && s.history.filter((e) => e.wms?.id === w.id && e.wms.operation && e.data?.本次实收);
  const locked = !t.wms?.exchangeWarehouse || !s.active || s.held || issueBlocked(x) || busy;
  const available = (!w || w.status === 'REJECTED') && !order && s.index === 0;
  const choosing = available && (!h || ['EXPIRED', 'RELEASED'].includes(h.state));
  async function perform(action: RequestEx['action'], params?: Data, kind?: QueryKind) {
    setBusy(true);
    setError('');
    try {
      const r = await syncJournal({ exchange: { task: t.id, action, params, kind } });
      if (action === 'outbound' || action === 'retry') go(nextPage(t, r.entries));
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  const reason = warehouseWait(s);
  const refs: [QueryKind, string, string | undefined][] = [
    ['TASK', '入库任务', w?.id],
    ['INSTRUCTION', '出库指令', x.order?.instructionId],
    ['ORDER', '仓储单', order],
    ['RESERVATION', '预留号', h?.reservationId],
  ];
  return (
    <Card
      size="small"
      title={'仓储联动 · ' + (out ? '钢材出库' : '到货入库')}
      extra={
        t.wms && (
          <Button href={t.wms.ui + (out ? '/#/stockout' : '/#/stockin')} target="_blank" rel="noopener noreferrer">
            打开仓储系统
          </Button>
        )
      }
    >
      <Space orientation="vertical" style={{ width: '100%' }} size="middle">
        <Descriptions
          size="small"
          column={{ xs: 1, md: 2 }}
          items={[
            { key: 'line', label: '原单 / 明细', children: t.info.原单号 + ' / ' + t.info.明细号 },
            { key: 'qty', label: '批次 / 计划量', children: t.info.批次 + ' / ' + t.quantity + ' ' + t.unit },
            {
              key: 'wh',
              label: '仓库 / 物料',
              children: [x.warehouse, x.line?.goodCode, x.line?.specification].filter(Boolean).join(' · '),
            },
            { key: 'order', label: '仓储单号', children: order || '未建单' },
            ...(x.candidateRequestId
              ? [{ key: 'query', label: '候选请求编号', children: x.candidateRequestId }]
              : []),
            ...refs
              .filter((r) => r[2] && r[0] !== 'ORDER')
              .map(([key, label, children]) => ({ key, label, children })),
            ...(h
              ? [
                  {
                    key: 'hold',
                    label: '预留状态',
                    children: (
                      <Space wrap>
                        <Tag color={h.state === 'BOUND' ? 'green' : 'blue'}>
                          {{ HELD: '已预留', BOUND: '已绑定', RELEASED: '已释放', EXPIRED: '已过期' }[h.state]}
                        </Tag>
                        {h.current?.areaCode ?? x.candidates?.find(c => c.locationCode === h.locationCode)?.areaCode ?? '待核对'} / {h.locationCode} · {h.state === 'BOUND' ? '绑定量' : '预留量'}{' '}
                        {assignedQty(h)} {h.line.unit}
                        {h.state === 'HELD' ? ' · 到期 ' + new Date(h.expiresAt).toLocaleString() : ''}
                      </Space>
                    ),
                  },
                ]
              : []),
            ...(w
              ? [
                  {
                    key: 'receive',
                    label: '入库回调',
                    children:
                      w.status +
                      ' · 已收 ' +
                      w.received +
                      ' / ' +
                      t.quantity +
                      ' ' +
                      t.unit +
                      ' · 待收 ' +
                      (t.quantity - w.received) +
                      ' ' +
                      t.unit +
                      ' · 序号 ' +
                      w.sequence,
                  },
                ]
              : []),
          ]}
        />
        {trial && (
          <span>
            钢材专项 · 仅选 {firstBay.area} / {firstBay.storage}，须以本次候选为准。
            {out ? '出库工位不代表现场泊位。' : '01-11 仅作模拟交接，不作存放位。'}
            工位编码不决定库跨，07 跨另单会签。
          </span>
        )}
        {receipts && receipts.length > 0 && (
          <Table
            size="small"
            rowKey={(e) => e.wms!.event!}
            pagination={false}
            dataSource={receipts}
            columns={[
              { title: '收货凭据', render: (_, e) => e.wms!.operation },
              { title: '本次实收', render: (_, e) => e.data!.本次实收 + ' ' + t.unit },
              { title: '累计实收', render: (_, e) => e.wms!.received + ' ' + t.unit },
              { title: '待收', render: (_, e) => (t.quantity - e.wms!.received) + ' ' + t.unit },
            ]}
          />
        )}
        {t.template === 'TL-1203' && h?.state === 'BOUND' && s.index === 0 && (
          <span>仓储区域编码与工艺库位号分开记录。请按现场映射核对 1 至 13 号库位和转接区。</span>
        )}
        {!t.wms?.exchangeWarehouse && (
          <Alert type="warning" title="此工单已关联仓储扩展，请恢复联调配置后办理。" />
        )}
        {reason && <Alert type="info" showIcon title={reason} />}
        {(error || x.error) && <Alert showIcon type="error" title={error || x.error} />}
        {w && ['FAILED', 'REJECTED'].includes(w.status) && (
          <Alert type="error" title={s.history.filter((e) => e.wms).at(-1)?.note} />
        )}
        {x.order && <Alert type={order ? 'success' : 'warning'} title={x.order.status + ' · ' + x.order.reason} />}
        {x.pending ? (
          <Space wrap>
            <span>
              原请求 {x.pending.op === 'outbound' ? x.pending.body.instructionId : x.pending.body.reservationId}
            </span>
            <Button loading={busy} onClick={() => perform('retry')}>
              按原号核对并重试
            </Button>
          </Space>
        ) : (
          <>
            {choosing && s.active && (
              <Form
                layout="inline"
                disabled={!!locked}
                initialValues={{ goodCode: mappedGood(t), specification: t.info.规格 }}
                onFinish={(data) => perform('candidates', data)}
              >
                {[
                  ['goodCode', '物料编码'],
                  ['specification', '仓储规格'],
                  ['stationCode', '工位编码'],
                  ...(!out && t.info.钢种 ? [['weightKg', '整行实重（kg）']] : []),
                ].map(([key, label]) => (
                  <Form.Item
                    key={key}
                    name={key}
                    label={label}
                    rules={[{ required: true, message: '请填写' + label }]}
                  >
                    <Input style={{ width: 148 }} readOnly={key === 'goodCode' && !!mappedGood(t)} />
                  </Form.Item>
                ))}
                <Button loading={busy} type="primary" htmlType="submit">
                  查询候选仓位
                </Button>
              </Form>
            )}
            {choosing && x.candidates && (
              <Table
                size="small"
                rowKey="locationCode"
                scroll={{ x: 780 }}
                pagination={{ pageSize: 5, hideOnSinglePage: true }}
                dataSource={x.candidates}
                locale={{ emptyText: '仓储未返回可用候选，请核对物料、批次及工位' }}
                columns={[
                  { title: '区域 / 货位', render: (_, c) => c.areaCode + ' / ' + c.locationCode },
                  {
                    title: '可用 / 已分配 / 冻结',
                    render: (_, c) => [c.availableQty, c.allocatedQty, c.frozenQty].join(' / '),
                  },
                  { title: '剩余承载 kg', render: (_, c) => c.remainingKg ?? '待核实' },
                  {
                    title: '说明',
                    render: (_, c) =>
                      [positionIssue(c, x.line!) || (c.eligible && !canReserve(c, x.line!) ? '请核对冻结量或剩余承载' : c.reason), c.warning]
                        .filter(Boolean)
                        .join(' · '),
                  },
                  {
                    title: '操作',
                    render: (_, c) => (
                      <Popconfirm
                        title={
                          '确认预留 ' +
                          c.areaCode + ' / ' +
                          c.locationCode +
                          ' · ' +
                          x.line!.goodCode +
                          ' · ' +
                          x.line!.stationCode +
                          '？'
                        }
                        onConfirm={() => perform('reserve', { locationCode: c.locationCode })}
                      >
                        <Button disabled={!!locked || !canReserve(c, x.line!)}>确认预留</Button>
                      </Popconfirm>
                    ),
                  },
                ]}
              />
            )}
            {out && available && liveHold(x) && (
              <Space wrap>
                <Input
                  aria-label="出库作业要求"
                  style={{ width: 440, maxWidth: '65vw' }}
                  value={requirements}
                  onChange={(e) => setRequirements(e.target.value)}
                  maxLength={150}
                />
                <Popconfirm
                  title={x.order ? '补货或修正后已核对，确认使用新指令号？' : '向仓储派发本批钢材出库指令？'}
                  onConfirm={() => perform('outbound', { requirements, confirm: '已核对新指令' })}
                >
                  <Button type="primary" disabled={!!locked || !!trialHoldIssue(x) || !requirements.trim()}>
                    派发钢材出库
                  </Button>
                </Popconfirm>
              </Space>
            )}
            <Space wrap>
              {h && (
                <>
                  <Button disabled={busy} onClick={() => perform('reservation')}>
                    查询预留
                  </Button>
                  <Button disabled={busy} onClick={() => perform('recheck')}>
                    复查预留
                  </Button>
                </>
              )}
              {h?.state === 'HELD' && available && (
                <Popconfirm title="释放未绑定的原预留？" onConfirm={() => perform('release')}>
                  <Button disabled={busy}>释放预留</Button>
                </Popconfirm>
              )}
              {(w || x.order) && (
                <Button disabled={busy} onClick={() => perform('status')}>
                  查询仓储原单
                </Button>
              )}
              <Button disabled={busy} onClick={() => perform('exceptions')}>
                查询冻结与盘点差异
              </Button>
              {refs.map(
                ([kind, label, value]) =>
                  value && (
                    <Button key={kind} disabled={busy} onClick={() => perform('performance', undefined, kind)}>
                      按{label}查实绩
                    </Button>
                  ),
              )}
            </Space>
          </>
        )}
        {(x.delivery || x.progress) && <span>{x.delivery || x.progress}</span>}
        {x.issues?.map((i, k) => (
          <Alert
            key={k}
            type={issueBlocked(x) ? 'warning' : 'info'}
            title={
              i.locationCode +
              ' · 冻结 ' +
              i.frozenQty +
              ' ' +
              t.unit +
              (i.countId ? ' · 盘点 ' + i.countId + ' · 差异 ' + i.differenceQty + ' · ' + i.countState : '')
            }
          />
        ))}
        {x.issues?.length === 0 && <span>上次查询未发现本单冻结或盘点差异</span>}
        {p && (
          <>
            <span>
              {' '}
              {p.pickedQty != null ? '已拣 ' + p.pickedQty + ' · ' : ''}已记账 {p.actualQty} {t.unit} · 剩余{' '}
              {p.remainingQty} · {p.review} · 核对时间 {new Date(x.checked!).toLocaleString()}
            </span>
            {p.silo && (
              <span>
                筒仓 {p.silo.locationCode} · 仓况 {p.silo.warning} · 测量来源{' '}
                {p.measurementSource === 'SIMULATED_SENSOR' ? '模拟测点' : p.measurementSource} · 测量{' '}
                {p.silo.measuredKg ?? '—'} kg · 下一候选 {p.nextCandidate || '—'}
              </span>
            )}
            <Table
              size="small"
              rowKey="transactionId"
              pagination={false}
              dataSource={p.entries}
              columns={[
                { title: '流水行', dataIndex: 'transactionId' },
                { title: '记账凭据', dataIndex: 'operationCode' },
                { title: '货位', dataIndex: 'locationCode' },
                { title: '数量', dataIndex: 'quantity' },
                { title: '磅单', render: (_, r) => r.ticketNo || '—' },
                { title: '发生时间', render: (_, r) => new Date(r.occurredAt).toLocaleString() },
              ]}
            />
          </>
        )}
      </Space>
    </Card>
  );
}
