import { useState } from 'react';
import { Button, Timeline, Segmented, Card, Descriptions, Drawer, Input, Space, Table, Tag } from 'antd';
import { useNavigate } from 'react-router-dom';
import { legacyMode } from './journal';
import { checks, modules, flows } from './catalog';
import { assignmentFor, dispatchTemplate, ticketId, wasTaken } from './dispatch';
import { tasks } from './routes';
import { nextPage, progress, type Entry } from './workflow';

export default function OrderLedger({ entries }: { entries: Entry[] }) {
  const navigate = useNavigate();
  const [scope, setScope] = useState('全部工单');
  const [query, setQuery] = useState('');
  const [selected, setSelected] = useState('');
  const rows = tasks.flatMap((task) => {
    const state = progress(task, entries);
    return task.steps.map((step, index) => {
      const id = task.id + '-' + (index + 1);
      const status = state.historic
        ? '历史交接'
        : state.closed ||
          (state.pendingChange
            ? '待核对'
            : !state.accepted
              ? '待受理预览'
              : index < state.index
                ? '已交接'
                : index > state.index
                  ? '待前序交接'
                  : state.held
                    ? '暂停核查'
                    : '执行中');
      const children = state.historic
        ? []
        : checks[task.template][index].map((_, node) => {
            const assignment = assignmentFor(entries, task.id, index, node);
            const done = index < state.index || (index === state.index && node < state.received);
            return {
              ...(assignment ?? dispatchTemplate(task, index, node)),
              id: ticketId(task.id, index, node),
              status: done
                ? '已回执'
                : !flows[task.template][index][node].dispatch
                  ? '待核验'
                  : wasTaken(entries, task.id, index, node)
                    ? '已接单'
                    : assignment
                      ? '已派发'
                      : '待派发',
            };
          });
      return { id, task, step, index, childrenList: children, status };
    });
  });
  const current = rows.find((r) => r.id === selected);
  const records = entries.filter((e) => e.task === current?.task.id && e.index === current.index);
  const term = query.trim().toLowerCase();
  const queues = {
    全部工单: rows,
    待受理: rows.filter((r) => r.status === '待受理预览'),
    执行中: rows.filter((r) => r.status === '执行中'),
    暂停核查: rows.filter((r) => r.status === '暂停核查'),
    已交接: rows.filter((r) => r.status === '已交接'),
  };
  const filtered = queues[scope as keyof typeof queues].filter((r) =>
    [
      r.id,
      r.task.route,
      r.step.title,
      r.step.role,
      ...r.childrenList.flatMap((c) => [c.id, c.system, c.staff]),
    ].some((v) => v.toLowerCase().includes(term)),
  );
  return (
    <Card
      title="工单台账"
      extra={
        <Input.Search
          allowClear
          aria-label="搜索工单"
          placeholder="工单号、工序、岗位或子系统"
          value={query}
          onChange={(e) => setQuery(e.target.value)}
        />
      }
    >
      <Segmented
        value={scope}
        onChange={setScope}
        options={Object.entries(queues).map(([value, list]) => ({ value, label: value + ' ' + list.length }))}
      />
      <Table
        rowKey="id"
        size="small"
        scroll={{ x: 760 }}
        dataSource={filtered}
        pagination={{ pageSize: 5, showSizeChanger: false, showTotal: (total) => '共 ' + total + ' 张工序工单' }}
        columns={[
          {
            title: '工单号',
            render: (_, r) => (
              <Button type="link" onClick={() => setSelected(r.id)}>
                {r.id}
              </Button>
            ),
          },
          { title: '业务流程', render: (_, r) => r.task.route },
          { title: '工序任务', render: (_, r) => r.step.title },
          { title: '执行岗位', render: (_, r) => r.step.role },
          { title: '状态', render: (_, r) => <Tag>{r.status}</Tag> },
          { title: '操作', render: (_, r) => <Button onClick={() => setSelected(r.id)}>查看工单</Button> },
        ]}
      />
      <Drawer title={'工单详情 · ' + selected} open={!!current} onClose={() => setSelected('')} size={760}>
        {current && (
          <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
            <Descriptions
              column={1}
              size="small"
              items={[
                {
                  key: 'source',
                  label: '来源单',
                  children:
                    current.task.id +
                    ' · ' +
                    current.task.info.原单号 +
                    ' / V' +
                    current.task.info.版本 +
                    ' · ' +
                    current.task.route +
                    ' · ' +
                    current.task.detail,
                },
                { key: 'task', label: '工序与状态', children: current.step.title + ' · ' + current.status },
                { key: 'staff', label: '执行岗位', children: current.step.role },
                { key: 'action', label: '办理要求', children: current.step.action },
                {
                  key: 'receipt',
                  label: '交接',
                  children:
                    '凭《' +
                    current.step.receipt +
                    '》交给' +
                    (current.task.steps[current.index + 1]?.role ?? '任务来源方'),
                },
              ]}
            />
            {!legacyMode && (
              <Button
                type="primary"
                onClick={() => {
                  const page = nextPage(current.task, entries);
                  navigate('/process/' + page + '?task=' + current.task.id);
                }}
              >
                办理来源单 · {modules.find((m) => m[0] === nextPage(current.task, entries))?.[1]}
              </Button>
            )}
            {records.length > 0 && (
              <Card size="small" title="工单履历">
                <Timeline
                  items={records.map((e) => ({
                    color: e.action === '暂停核查' ? 'red' : e.action === '完成交接' ? 'green' : 'blue',
                    content: (
                      <>
                        <b>
                          {e.action} · {e.system}
                        </b>
                        　{new Date(e.time).toLocaleString('zh-CN')}
                        <div>{e.note}</div>
                      </>
                    ),
                  }))}
                />
              </Card>
            )}
            {current.childrenList.map((c) => (
              <Card size="small" key={c.id} title={c.id + ' · ' + c.system} extra={<Tag>{c.status}</Tag>}>
                <Descriptions
                  size="small"
                  column={1}
                  items={[
                    { key: 'd', label: '做什么', children: c.duty },
                    { key: 'm', label: '怎么做', children: c.method },
                    { key: 's', label: '所需岗位', children: c.staff },
                  ]}
                />
              </Card>
            ))}
          </Space>
        )}
      </Drawer>
    </Card>
  );
}
