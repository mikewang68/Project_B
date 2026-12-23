import { useState } from 'react';
import { Alert, Button, Card, Descriptions, Form, Input, Space, Tag, Popconfirm } from 'antd';
import { latestSafety, safetyNode, handover, reviewed, type SafetyCommand } from './scs';
import { syncJournal } from './journal';
import type { Task, State } from './workflow';
import type { Data } from './routes';

export function SafetyExchange({ task, state: s }: { task: Task; state: State }) {
  const [busy, setBusy] = useState(false),
    [error, setError] = useState('');
  const x = latestSafety(s),
    p = x?.permit,
    b = x?.binding;
  const inspection = s.history.filter((e) => e.action === '巡检来源核对').at(-1);
  const expired = p && Date.parse(p.validUntil) <= Date.now();
  const crossing = handover(s) && !x?.indoor;
  const valid = p && !expired && !x?.revokedAt && !x?.pending && x?.enabled && !x.error && x.status === 'VALID';
  async function run(action: SafetyCommand['action'], params?: Data) {
    setBusy(true);
    setError('');
    try {
      await syncJournal({ safety: { task: task.id, action, params } });
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  const button = (action: SafetyCommand['action'], title: string, primary = false) => (
    <Button type={primary ? 'primary' : 'default'} loading={busy} onClick={() => run(action)}>
      {title}
    </Button>
  );
  const fields = [
    ['rectification', '整改凭据（选填）'],
    ['verification', '现场实测凭据'],
    ['fieldVerifiedBy', '复核人'],
    ['fieldVerificationRole', '现场核验岗位'],
    ['fieldVerifiedAt', '现场核验时间'],
    ['authorizationBasis', '授权依据'],
  ];
  return (
    <Card
      size="small"
      title="安全联锁核验"
      extra={
        <Tag color={valid ? 'green' : 'orange'}>
          {x?.revokedAt
            ? '许可已撤销'
            : x?.pending
              ? '待确认'
              : valid
                ? crossing
                  ? '室外许可仅限门机'
                  : '许可已核验'
                : expired
                  ? '许可已过期'
                  : '未取得有效许可'}
        </Tag>
      }
    >
      <Space orientation="vertical" style={{ width: '100%' }}>
        <Descriptions
          size="small"
          column={{ xs: 1, md: 2 }}
          items={[
            {
              key: 'w',
              label: '工位 / 设备',
              children: [s.facts.目标工位 || '待确认', s.facts.设备编号 || '待确认'].join(' / '),
            },
            { key: 'b', label: '联锁区域 / 工位', children: b ? b.areaCode + ' / ' + b.workPosition : '待核对' },
            {
              key: 'z',
              label: '工位围栏业务信号',
              children: x?.pending ? '待确认' : x?.enabled ? '已启用' : '未启用',
            },
            {
              key: 'p',
              label: '许可 / 截止时间',
              children: p ? p.permitId + ' / ' + new Date(p.validUntil).toLocaleString('zh-CN') : '暂无',
            },
            ...(p
              ? [
                  { key: 'r', label: '风险 / 核验岗位', children: p.risk + ' / ' + p.verifierRole },
                  { key: 'f', label: '清场范围', children: p.fences.join('、') },
                ]
              : []),
          ]}
        />
        {(error || x?.error || x?.reason) && (
          <Alert showIcon type="warning" title={error || x?.error || x?.reason} />
        )}
        {handover(s) && (
          <Alert
            type="info"
            showIcon
            title={
              crossing
                ? '室外门机已复位，请先停用室外围栏业务信号。'
                : '室内桥机需要独立围栏与新许可，转接区、目标货位和设备必须与已核对的映射一致。'
            }
          />
        )}
        {x?.missing && !x.pending && (
          <Popconfirm
            title="已与安全负责人核对停单及全部未确认撤销事件？"
            onConfirm={() => run('enable', { confirm: '已核对重启停单及撤销清单' })}
          >
            <Button loading={busy}>核对后重新启用围栏</Button>
          </Popconfirm>
        )}
        {x?.indoor && !x.binding && !x.pending && (
          <Form layout="inline" onFinish={(v: Data) => run('enable', v)}>
            <Form.Item name="deviceId" label="室内桥机编号" rules={[{ required: true }]}>
              <Input maxLength={128} />
            </Form.Item>
            <Button loading={busy} type="primary" htmlType="submit">
              启用室内桥机围栏业务信号
            </Button>
          </Form>
        )}
        <Space wrap>
          {x?.pending ? (
            button('retry', '按原号重试', true)
          ) : (
            <>
              {!x?.enabled &&
                !x?.indoor &&
                !x?.missing &&
                !crossing &&
                safetyNode(s) &&
                !s.held &&
                button('enable', '启用围栏业务信号', true)}
              {x?.enabled &&
                !valid &&
                (!crossing || s.held) &&
                (!x.revokedAt || reviewed(x)) &&
                button('request', p ? '重新申请许可' : '申请清场许可', true)}
              {p && !x?.missing && button('lookup', '回查原许可')}
              {x?.revokedAt && x.reviewId && button('reviews', '查询复查结果')}
              {x?.enabled &&
                (!s.remaining || crossing) &&
                !s.held &&
                !s.sent &&
                !s.current?.dispatch &&
                button('disable', '停用围栏业务信号')}
            </>
          )}
        </Space>
        {x?.revokedAt && !reviewed(x) && !x.pending && (
          <Form
            layout="vertical"
            onFinish={(values: Data) =>
              run('review', { ...values, fieldVerifiedAt: new Date(values.fieldVerifiedAt).toISOString() })
            }
          >
            <div
              style={{
                display: 'grid',
                gridTemplateColumns: 'repeat(auto-fit,minmax(min(220px,100%),1fr))',
                gap: '0 16px',
              }}
            >
              {fields.map(([name, label]) => (
                <Form.Item key={name} name={name} label={label} rules={[{ required: name !== 'rectification' }]}>
                  <Input maxLength={300} type={name === 'fieldVerifiedAt' ? 'datetime-local' : 'text'} step={1} />
                </Form.Item>
              ))}
            </div>
            <Button loading={busy} htmlType="submit">
              提交原许可复查
            </Button>
          </Form>
        )}
        {x?.reviewUntil && (
          <Alert
            title={
              reviewed(x)
                ? '复查有效至 ' + new Date(x.reviewUntil).toLocaleString('zh-CN') + '，请重申新许可后人工恢复。'
                : '复查已过期，请重新现场核实。'
            }
            type="info"
          />
        )}
        <Form layout="inline" onFinish={(v: Data) => run('inspection', v)}>
          <Form.Item name="sourceEventId" label="安全巡检来源事件号" rules={[{ required: true }]}>
            <Input maxLength={128} />
          </Form.Item>
          <Button htmlType="submit" disabled={!!x?.pending} loading={busy}>
            核对安全巡检
          </Button>
        </Form>
        {inspection && (
          <span>
            {inspection.data?.来源事件号} · {inspection.note} · {inspection.data?.隐患}
          </span>
        )}
      </Space>
    </Card>
  );
}
