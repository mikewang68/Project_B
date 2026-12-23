import { warehouseEvidence } from './warehouse';
import { useState } from 'react';
import { Alert, Button, Card, Form, Input, Modal, Select, Space } from 'antd';
import { choices, localTime, numeric, samples, times, type Operation } from './actions';
import { getJournal, syncJournal } from './journal';
import { safetyFields, needsCheck, latestSafety, handover } from './scs';
import { intakeFields, templates, type Data, type Task } from './routes';
import { type State, type Entry } from './workflow';

const grid = {
  display: 'grid',
  gridTemplateColumns: 'repeat(auto-fit,minmax(min(220px,100%),1fr))',
  gap: '0 16px',
};
const options = (values: string[]) => values.map((value) => ({ value, label: value }));
function Fields({ fields, template, locked = {} }: { fields: string[]; template?: string; locked?: Data }) {
  return (
    <div style={grid}>
      {fields.map((name) => {
        const optional = name === '车牌' && template === 'FY-1202';
        const opts =
          name === '单位' && template
            ? ['TL-1201', 'FY-1202'].includes(template)
              ? ['吨']
              : ['件', '捆']
            : choices[name];
        return (
          <Form.Item
            key={name}
            name={name}
            label={name + (optional ? '（可接单后补绑）' : '')}
            rules={[{ required: !optional, whitespace: true, message: '请填写' + name }]}
            style={{ marginBottom: 12 }}
          >
            {name in locked ? (
              <Input readOnly />
            ) : opts ? (
              <Select options={options(opts)} />
            ) : (
              <Input
                maxLength={300}
                type={times.includes(name) ? 'datetime-local' : numeric.includes(name) ? 'number' : 'text'}
                step={times.includes(name) ? 1 : 'any'}
              />
            )}
          </Form.Item>
        );
      })}
    </div>
  );
}
export function Receive({ onCreated }: { onCreated: (id: string) => void }) {
  const [open, setOpen] = useState(false);
  const [template, select] = useState(templates[0].id);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [form] = Form.useForm<Data>();
  const fields = intakeFields(template);
  return (
    <>
      <Button
        type="primary"
        onClick={() => {
          setOpen(true);
          setError('');
        }}
      >
        接收上游任务
      </Button>
      <Modal
        width={880}
        title="接收上游任务或变更"
        open={open}
        onCancel={() => setOpen(false)}
        onOk={() => form.submit()}
        okText="接收并核对"
        confirmLoading={busy}
      >
        <Space orientation="vertical" style={{ width: '100%' }}>
          <Select
            aria-label="作业方向"
            style={{ width: '100%' }}
            value={template}
            onChange={(id) => {
              select(id);
              form.resetFields();
              form.setFieldValue('单位', templates.find((t) => t.id === id)!.unit);
            }}
            options={templates.map((t) => ({ value: t.id, label: t.route }))}
          />
          <Form
            form={form}
            layout="vertical"
            initialValues={{
              来源系统: 'PSMS',
              版本: '1',
              明细号: '01',
              单位: '吨',
              变更类型: '下达',
              开始时间: localTime(),
              结束时间: localTime(Date.now() + 3600000),
            }}
            onFinish={async (info) => {
              try {
                setBusy(true);
                const result = await syncJournal({
                  source: { id: info.原单号, quantity: Number(info.计划量), template, detail: info.批次, info },
                });
                if (result.reused) {
                  setError('同一版本、内容一致，已定位原受理记录 ' + result.selected);
                  onCreated(result.selected!);
                  return;
                }
                onCreated(result.selected!);
                setOpen(false);
                form.resetFields();
                select(templates[0].id);
              } catch (err) {
                setError((err as Error).message);
              } finally {
                setBusy(false);
              }
            }}
          >
            <Fields fields={fields} template={template} />
          </Form>
          {error && <Alert showIcon type={error.startsWith('同一') ? 'info' : 'error'} title={error} />}
          <span>每次接收一条原单明细。铁路按车厢办理，调车任务在原卸车单验收后接收。</span>
        </Space>
      </Modal>
    </>
  );
}
export function OperationForm({
  op,
  task,
  state,
  entries,
  done,
}: {
  op: Operation;
  task: Task;
  state: State;
  entries: Entry[];
  done: (entries: Entry[]) => void;
}) {
  const [form] = Form.useForm<Data>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const demo = samples(task, state, op, entries);
  const linked = getJournal().scs && needsCheck(state, op.action);
  const x = latestSafety(state);
  if (
    linked &&
    (!x?.enabled ||
      (handover(state) && !x.indoor && op.action !== '复核恢复') ||
      !x.permit ||
      x.revokedAt ||
      x.pending ||
      x.error ||
      x.status !== 'VALID' ||
      Date.parse(x.permit.validUntil) <= Date.now())
  )
    return <Alert type="warning" showIcon title="请先在安全联锁核验中取得有效许可" />;
  const autoHealth =
    getJournal().ehms &&
    state.current?.title === '设备可用状态' &&
    ['协同回执', '补记原结果'].includes(op.action);
  const check = state.history.filter((e) => e.ehms?.check).at(-1)?.ehms?.check as
    | { fields: Data; end: number }
    | undefined;
  if (autoHealth && (!check || check.end <= Date.now()))
    return <Alert type="warning" title="请先在设备健康核验中查询本次设备状态" />;
  const evidence = autoHealth
    ? check!.fields
    : linked
      ? safetyFields(state, op.action)
      : ['协同回执', '补记原结果', '仓储确认'].includes(op.action)
        ? warehouseEvidence(state)
        : op.action === '派发仓储入库' && state.exchange?.line
          ? { 物料编码: state.exchange.line.goodCode }
          : {};
  const simple = [
    '派发仓储入库',
    '重试仓储派发',
    '受理任务',
    '派发子任务',
    '拒绝任务',
    '受理变更',
    '确认撤销',
  ].includes(op.action);
  const initial = Object.fromEntries(
    Object.entries(demo).filter(
      ([k, v]) =>
        !v.startsWith('模拟') &&
        (simple ||
          [
            '发生时间',
            '原指令',
            '原确认号',
            '关联工单',
            '原卸车单',
            '单位',
            '车牌',
            '车厢',
            '车组',
            '股道',
            '批次',
            '规格',
            '箱号',
            '件料',
            '钢种',
            '料种',
            '明细号',
            '责任岗位',
            '已完成量',
            '剩余量',
            '核验人',
          ].includes(k)),
    ),
  );
  return (
    <Card size="small" title={op.label} extra={op.system}>
      <Form
        layout="vertical"
        form={form}
        initialValues={{
          ...initial,
          ...(!linked && Object.keys(evidence).length && !state.exchange
            ? { 实际位置: state.facts.货位, 筒仓: state.facts.筒仓 }
            : {}),
          ...evidence,
        }}
        onFinish={async (data: Data) => {
          setBusy(true);
          setError('');
          try {
            const result = await syncJournal({
              entry: {
                task: task.id,
                index: state.index,
                node: state.received,
                system: op.system,
                action: op.action,
                data: data || {},
              },
            });
            if (result.reused) {
              setError('已关联原记录，本次未重复登记');
              return;
            }
            done(result.entries);
          } catch (err) {
            setError((err as Error).message);
          } finally {
            setBusy(false);
          }
        }}
      >
        <Fields fields={op.fields} locked={evidence} />
        {error && <Alert showIcon style={{ marginBottom: 12 }} type="warning" title={error} />}
        <Space wrap>
          <Button
            loading={busy}
            type="primary"
            danger={['拒绝任务', '确认撤销', '暂停核查'].includes(op.action)}
            htmlType="submit"
          >
            {op.label}
          </Button>
          {!simple && !linked && !Object.keys(evidence).length && (
            <Button onClick={() => form.setFieldsValue({ ...samples(task, state, op, entries), ...evidence })}>
              填入模拟数据
            </Button>
          )}
        </Space>
      </Form>
    </Card>
  );
}
