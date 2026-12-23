import { useState } from 'react';
import { Button, Card, Empty, Input, Progress, Select, Space, Tag, Tooltip } from 'antd';
import {
  AlertOutlined,
  CheckCircleOutlined,
  FileTextOutlined,
  InboxOutlined,
  ThunderboltOutlined,
  RightOutlined,
  SearchOutlined,
} from '@ant-design/icons';
import { tasks, templates } from './routes';
import { nextPage, type Entry, type Task } from './workflow';
import { workSummary } from './planning';
import { Receive } from './Operations';

import OrderLedger from './OrderLedger';
import './workbench.css';

type Job = ReturnType<typeof workSummary>;
function tone(row: Job) {
  if (row.state.held) return 'red';
  if (row.finished) return 'green';
  return row.state.accepted ? 'blue' : 'orange';
}

export function RouteStrip({ job }: { job: Job }) {
  return (
    <div className="gy-stages">
      {job.task.steps.map((step, i) => {
        const done = i < job.state.index;
        const active = job.state.index === i && job.state.accepted;
        return (
          <Tooltip key={step.title} title={step.role + ' · ' + step.action}>
            <div className={done ? 'done' : active ? (job.state.held ? 'halt' : 'active') : ''}>
              <b>{done ? '✓' : i + 1}</b>
              <span>{step.title}</span>
            </div>
          </Tooltip>
        );
      })}
    </div>
  );
}

function Resources({ rows, select }: { rows: Job[]; select: (id: string) => void }) {
  const occupied = rows.filter((r) => r.state.resource && !r.finished);
  return (
    <Card size="small" title="仓储确认与预留">
      {occupied.map((r) => (
        <div key={r.task.id}>
          <Button type="link" onClick={() => select(r.task.id)}>
            {r.task.id}
          </Button>
          {r.state.resource} · {r.state.facts.确认号}
          <div>有效至 {r.state.facts.预留到期}</div>
        </div>
      ))}
      {!occupied.length && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无在制任务的仓储确认" />}
    </Card>
  );
}

export default function Workbench({
  entries,
  go,
  accept,
  selected,
}: {
  entries: Entry[];
  go: (page: string, id: string) => void;
  accept: (task: Task) => void;
  selected: string | null;
}) {
  const [scope, setScope] = useState('全部任务');
  const [route, setRoute] = useState('');
  const [query, setQuery] = useState('');
  const rows = tasks.map((t) => workSummary(t, entries)).sort((a, b) => a.rank - b.rank);
  const metrics = [
    { label: '全部任务', icon: <FileTextOutlined />, list: rows, color: '#2878e5' },
    {
      label: '待受理',
      icon: <InboxOutlined />,
      list: rows.filter((r) => !r.state.accepted && !r.finished),
      color: '#c88014',
    },
    {
      label: '办理中',
      icon: <ThunderboltOutlined />,
      list: rows.filter((r) => r.state.accepted && !r.finished && !r.state.held),
      color: '#098c9c',
    },
    { label: '异常挂起', icon: <AlertOutlined />, list: rows.filter((r) => r.state.held), color: '#d54e47' },
    { label: '已归档', icon: <CheckCircleOutlined />, list: rows.filter((r) => r.finished), color: '#299260' },
  ];
  const visible = metrics
    .find((m) => m.label === scope)!
    .list.filter(
      (r) =>
        (!route || r.task.template === route) &&
        [r.task.id, r.task.detail, r.task.route, r.state.resource, ...Object.values(r.task.info), r.step?.role]
          .join(' ')
          .toLowerCase()
          .includes(query.trim().toLowerCase()),
    );
  const job = visible.find((r) => r.task.id === selected) ?? visible[0];
  const select = (id: string) => go('tasks', id);
  const open = (r: Job) =>
    r.state.pendingChange
      ? go('tasks', r.state.pendingChange)
      : r.finished
        ? go('records', r.task.id)
        : r.state.accepted
          ? go(nextPage(r.task, entries), r.task.id)
          : accept(r.task);
  return (
    <div className="gy-work">
      <div className="gy-title">
        <h2>工艺作业台</h2>
        <Space wrap>
          <Button onClick={() => document.getElementById('gy-ledger')?.scrollIntoView({ behavior: 'smooth' })}>
            工单台账
          </Button>
          <Receive
            onCreated={(id) => {
              setScope('全部任务');
              setQuery('');
              setRoute('');
              go('tasks', id);
            }}
          />
        </Space>
      </div>
      <div className="gy-metrics">
        {metrics.map((m) => (
          <button
            key={m.label}
            aria-pressed={scope === m.label}
            onClick={() => setScope(m.label)}
            style={{ '--metric': m.color } as React.CSSProperties}
          >
            <i>{m.icon}</i>
            <span>
              {m.label}
              <strong>{m.list.length}</strong>
            </span>
          </button>
        ))}
      </div>
      <div className="gy-grid">
        <section>
          <Card
            size="small"
            title="任务队列"
            extra={
              <Space wrap>
                <Select
                  aria-label="筛选工艺路线"
                  value={route}
                  onChange={setRoute}
                  options={[
                    { value: '', label: '全部路线' },
                    ...templates.map((t) => ({ value: t.id, label: t.route })),
                  ]}
                />
                <Input
                  prefix={<SearchOutlined />}
                  value={query}
                  onChange={(e) => setQuery(e.target.value)}
                  allowClear
                  placeholder="原单、明细或批次"
                />
              </Space>
            }
          >
            <div className="gy-queue">
              {visible.map((r) => (
                <button key={r.task.id} aria-pressed={job === r} onClick={() => select(r.task.id)}>
                  <div>
                    <strong>{r.task.route}</strong>
                    <small>
                      {r.task.id} · {r.task.info.原单号} / V{r.task.info.版本} · 行 {r.task.info.明细号} ·
                      {r.task.quantity} {r.task.unit}
                    </small>
                  </div>
                  <div>
                    <span>
                      {r.finished ? r.status : r.state.accepted ? (r.step?.title ?? '结果反馈') : '来源单核对'}
                    </span>
                    <small>{r.step?.role ?? '工艺核销岗'}</small>
                  </div>
                  <div>
                    <Tag color={tone(r)}>{r.status}</Tag>
                    <small>{r.state.index + ' / ' + r.task.steps.length + ' 道交接'}</small>
                  </div>
                  <RightOutlined />
                </button>
              ))}
              {!visible.length && <Empty description="当前条件下没有任务" />}
            </div>
          </Card>
          {job && (
            <Card
              size="small"
              title={'工序进度 · ' + job.task.id}
              extra={
                <Button type="link" onClick={() => go('records', job.task.id)}>
                  全过程记录
                </Button>
              }
            >
              {!job.state.historic && <RouteStrip job={job} />}
              <div className="gy-amount">
                <span>装卸实绩</span>
                <Progress percent={Math.floor((100 * job.amount) / job.task.quantity)} showInfo={false} />
                <b>
                  {job.amount} / {job.task.quantity} {job.task.unit}
                </b>
              </div>
            </Card>
          )}
        </section>
        <section>
          {job && (
            <Card size="small" title="当前办理" extra={<Tag color={tone(job)}>{job.status}</Tag>}>
              <div className="gy-focus">
                <strong>
                  {job.task.id}　{job.step?.title ?? '结果反馈'}
                </strong>
                <span>{job.task.detail}</span>
                <div className="gy-reason">{job.reason}</div>
                <div>
                  责任岗位　<b>{job.step?.role ?? '工艺核销岗'}</b>
                </div>
                <div>作业位置　{job.state.resource || '待仓储确认'}</div>
                <div>
                  来源　{job.task.info.来源系统} / {job.task.info.原单号} · V{job.task.info.版本} · 行{' '}
                  {job.task.info.明细号}
                </div>
                <div>
                  时间窗　{job.task.info.开始时间.replace('T', ' ')} 至 {job.task.info.结束时间.replace('T', ' ')}
                </div>
                <Button type="primary" block onClick={() => open(job)}>
                  {job.button}
                </Button>
              </div>
            </Card>
          )}
          <Resources
            rows={rows}
            select={(id) => {
              setScope('全部任务');
              setQuery('');
              setRoute('');
              select(id);
            }}
          />
        </section>
      </div>
      <div id="gy-ledger">
        <OrderLedger entries={entries} />
      </div>
    </div>
  );
}
