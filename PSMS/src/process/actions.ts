import { exchangeWait, mappedGood } from './exchange';
import { booking, needsWarehouse, warehouseWait } from './warehouse';
import { flows, health, warehouse, type Page } from './catalog';
import { dispatchTemplate, ticketId } from './dispatch';
import { sameLine, tasks, type Data, type Task } from './routes';
import { isMachine, progress, round, type Entry, type State } from './workflow';

export type Operation = {
  action: string;
  label: string;
  page: Page;
  fields: string[];
  system: string;
  event: boolean;
};
export const choices: Record<string, string[]> = {
  变更类型: ['下达', '变更', '撤销'],
  钢种: ['钢筋', '卷材'],
  单位: ['吨', '件', '捆'],
  称重单位: ['吨', '千克'],
  在线状态: ['在线', '离线'],
  故障状态: ['正常', '故障'],
  占用状态: ['空闲', '占用'],
  检修限制: ['无限制', '检修中'],
  数据质量: ['有效', '无效'],
  许可状态: ['有效', '拒绝', '撤销'],
  发送结果: ['发送', '返回'],
  吊具: ['磁吸吊具', 'C型吊具'],
  差异结论: ['一致', '待复核', '已复核确认'],
  受理结果: ['受理', '缺料', '拒绝'],
  巡检结论: ['正常', '需整改'],
  除尘状态: ['就绪', '未就绪'],
  异常类型: [
    '无可用仓',
    '预留过期',
    '缺料',
    '移位',
    '设备故障',
    '空气斜槽堵料',
    '除尘未就绪',
    '许可撤销',
    '侵入告警',
    '车辆错位',
    '箱号不符',
    '错规',
    '短装',
    '多装',
    '缺磅',
    '仓储差异',
    '回执超时',
    '位置不明',
    '编组变化',
    '交回不符',
  ],
  恢复方式: ['续作', '重派剩余量', '补记原结果'],
  原指令状态: ['未执行', '部分完成', '已完成', '结果未知'],
  线路状态: ['可用', '不可用'],
  到位状态: ['已确认', '未知'],
};
for (const name of '清场结论 引导确认 对位结果 外观检查 验收结果 复位确认 残料清理 交箱验收 卸料口关闭 接地检测 卸料确认 身份核验 摘挂结果 摆放确认 捆扎加固'.split(
  ' ',
))
  choices[name] = ['通过', '未通过'];
choices.封盖或封签 = ['封盖', '封签'];
choices.库位 = Array.from({ length: 13 }, (_, i) => String(i + 1));
export const times = [
  '开始时间',
  '结束时间',
  '预留到期',
  '许可到期',
  '状态到期',
  '采集时间',
  '发生时间',
  '复测到期',
  '预计到达时间',
];
export const numeric = [
  '计划量',
  '版本',
  '可用量',
  '分配量',
  '数量',
  '实装量',
  '计量净重',
  '重量',
  '已完成量',
  '剩余量',
  '授权量',
  '净重差额',
];
export const localTime = (ms = Date.now()) =>
  new Date(ms - new Date(ms).getTimezoneOffset() * 60000).toISOString().slice(0, 19);
export const oldLine = (t: Task, entries: Entry[]) =>
  tasks.find((x) => x.id !== t.id && sameLine(x.info, t.info) && progress(x, entries).pendingChange === t.id);
export const original = (s: State) => s.sent?.data?.指令号 || s.facts.指令号 || s.facts.确认号 || s.facts.关联工单;
export const lastPosition = (s: State) => s.facts.实际位置 || s.facts.目标工位 || s.facts.股道 || '待现场核实';
export const requiresQuery = (s: State) =>
  /未知|超时|不明|冲突|缺磅|缺失|故障|堵料|许可|侵入/.test(s.alarm?.fault || '');
export function operations(t: Task, entries: Entry[], s = progress(t, entries)) {
  const list: Operation[] = [];
  const add = (
    page: Page,
    action: string,
    fields: string,
    label = action,
    system = '工艺管理系统',
    event = false,
  ) => {
    list.push({
      page,
      action,
      label,
      system,
      event,
      fields: [
        ...fields.split(' ').filter(Boolean),
        ...(event ? ['来源事件号', '发生时间', '原始凭据', '核验人'] : []),
      ],
    });
  };
  const n = s.current;
  if (s.closed || s.pendingChange) return list;
  if (!s.accepted) {
    const prior = oldLine(t, entries);
    const review = prior ? '已完成量 现场范围 核实人 ' : '';
    if (!prior || (+t.info.版本 > +prior.info.版本 && t.template === prior.template))
      add(
        'tasks',
        prior ? (t.info.变更类型 === '撤销' ? '确认撤销' : '受理变更') : '受理任务',
        review + '答复原因',
      );
    add('tasks', '拒绝任务', review + '答复原因');
    return list;
  }
  add('records', '迟到事件', '来源系统 对象 工序 实际位置 事件内容', '追加迟到事件', '现场岗位', true);
  add('records', '追加更正', '来源系统 原事件号 更正依据 更正内容', '追加更正记录', '现场岗位', true);
  if (s.finished) return list;
  if (s.held && !s.rematch) {
    const expired = s.remaining > 0 && s.matched.some((r) => Date.parse(r.data!.预留到期) <= Date.now());
    if (!s.cleared) {
      if (!s.query)
        add('exceptions', '查询原单', '原指令 查询对象 查询结果', '按原指令或单号查询', '专业系统', true);
      if (!expired && (!requiresQuery(s) || s.query))
        add('exceptions', '处置确认', '责任岗位 核实人 来源结论 现场实物 差额 处置结果 复核凭据');
    } else if (!expired) {
      add(
        'recovery',
        '复核恢复',
        '恢复方式 授权岗位 恢复人 授权依据 实物位置 原指令 原指令状态 已完成量 剩余量 授权量' +
          (s.facts.转接区 && s.index === 2 && s.remaining > 0 ? ' 转接区 件料' : '') +
          (s.remaining && s.matched.length && !s.exchange ? ' 确认号 预留到期' : '') +
          (s.remaining && s.facts.许可号 ? ' 许可号 许可区域 许可到期 许可状态 清场结论' : '') +
          (s.remaining && s.facts.设备编号 ? ' 设备编号 复测证据 状态到期 数据质量' : ''),
      );
    }
    if (
      !s.exchange &&
      s.remaining > 0 &&
      s.matched.length &&
      !s.supplement &&
      (!s.cleared || expired) &&
      (!requiresQuery(s) || s.query)
    )
      add(
        'exceptions',
        '重新匹配',
        '原确认号 已完成量 核实人 现场实物 复核凭据',
        '核对原申请并改配剩余量',
        warehouse,
      );
    return list;
  }
  if (!s.held) {
    add(
      'exceptions',
      '暂停核查',
      '来源系统 异常类型 影响对象 责任岗位 原指令 原因',
      '登记异常并挂起',
      '现场岗位',
      true,
    );
    add('exceptions', '故障通知', '设备编号 故障等级 影响对象 责任岗位 原因', '接收设备故障通知', health, true);
    add(
      'records',
      '巡检登记',
      '作业区域 巡检点 责任岗位 巡检结论 隐患 影响库位',
      '登记区域巡检',
      '安全巡检岗',
      true,
    );
  }
  if (s.exchange && (!t.wms?.exchangeWarehouse || exchangeWait(s))) return list;
  if (needsWarehouse(t, s)) {
    if (!t.wms && (!s.wms || ['FAILED', 'REJECTED'].includes(s.wms.status))) return list;
    if (!s.wms || s.wms.status === 'REJECTED') {
      add('split', '派发仓储入库', '物料编码 预计到达时间', '派发入库任务至仓储系统', warehouse);
      return list;
    }
    if (s.wms.status === 'FAILED') {
      add('split', '重试仓储派发', '', '按原任务号重试', warehouse);
      return list;
    }
    if (warehouseWait(s) || (booking(s) && !s.wms.operation)) return list;
  }
  if (s.rematch || n?.page === 'split') {
    const match = flows[t.template][0].find((m) => m.page === 'split')!;
    add(
      'split',
      '仓储确认',
      match.fields.filter((k) => !s.exchange || !['预留到期', '可用量'].includes(k)).join(' '),
      match.title,
      warehouse,
      true,
    );
  } else if (!n) add('results', '反馈并归档', '反馈人 回传凭据', '向上游反馈并归档', t.info.来源系统);
  else if (s.bindPlate) add('orders', '绑定车牌', '车牌 核验人');
  else if (n.dispatch && !s.sent) {
    add(
      n.page,
      '派发子任务',
      '指令号 执行岗位 作业内容 交接方式' + (isMachine(n) ? ' 设备编号 起点 目的地 许可号 授权量' : ''),
      '派发子任务 · ' + n.title,
      n.system,
    );
  } else if (n.dispatch && !s.taken && !s.supplement)
    add(n.page, '子系统接单', '原指令', '登记受理 · ' + n.title, n.system, true);
  else if (isMachine(n) && !s.running && !s.supplement)
    add(n.page, '设备运行', '原指令 设备编号 实际位置', '登记设备运行', n.system, true);
  else {
    const fields = [...(n.dispatch ? ['原指令'] : []), ...n.fields, ...(s.supplement ? ['补记依据'] : [])];
    add(
      n.page,
      s.supplement ? '补记原结果' : '协同回执',
      fields.join(' '),
      (s.supplement ? '补记原结果 · ' : n.dispatch ? '核验回执 · ' : '') + n.title,
      n.system,
      true,
    );
  }
  return list;
}
export function samples(t: Task, s: State, op: Operation, entries: Entry[]): Data {
  const n = s.current,
    f = s.facts,
    id = ticketId(t.id, s.index, s.received) + '-' + (entries.length + 1);
  const a = n ? dispatchTemplate(t, s.index, s.received) : undefined;
  const slot = s.available[0];
  const line = s.loaded.find((e) => !s.books.some((b) => b.data?.装车事件 === e.data?.来源事件号));
  const prior = oldLine(t, entries);
  const q =
    n?.title === '库外门机交出'
      ? s.remaining
      : n?.title === '仓储实发'
        ? line?.quantity
        : n?.title === '桥机取货与摆放'
          ? s.sent?.data?.授权量 || slot?.left
          : n?.title === '桥机实际入库'
            ? s.sent?.data?.授权量 || s.remaining
            : t.quantity;
  const dest =
    n?.title === '库外门机交出'
      ? f.转接区
      : n?.title === '桥机实际入库'
        ? f.货位
        : n?.title === '翻箱卸料入仓'
          ? f.筒仓
          : f.目标工位;
  const stamp = localTime(),
    until = localTime(Date.now() + 3600000);
  const weigh = s.history.find((e) => e.code === '空车过磅' && !e.fault)?.data;
  const left = round(s.remaining - s.allocation);
  const values: Data = {
    预计到达时间: t.info.开始时间,
    物料编码: s.exchange?.line?.goodCode || mappedGood(t),
    ...t.info,
    单位: t.unit,
    作业区域: f.目标工位,
    许可区域: f.作业区域 || f.目标工位,
    目标工位: f.目标工位 || '作业区01',
    车牌: f.车牌 || '模拟车01',
    关联工单: t.id,
    原卸车单: t.info.原单号,
    原指令: original(s),
    实际车组: f.实际车组 || f.车组,
    调车任务号: id,
    正式调车单: f.正式调车单 || 'DC-' + id,
    出库单: f.出库单 || 'CK-' + id,
    业务单号: id,
    原确认号: f.确认号,
    转接区: f.转接区 || '转接区01',
    库位: '1',
    货位:
      n?.title === '仓储实发'
        ? line?.data?.货位 || ''
        : op.action === '仓储确认'
          ? 'H' + (s.matched.length + 1)
          : slot?.slot || f.货位,
    筒仓: f.筒仓 || 'A01',
    确认号: op.action === '仓储确认' ? 'W-' + id : f.确认号,
    采集时间: stamp,
    发生时间: stamp,
    许可到期: until,
    预留到期: until,
    状态到期: until,
    许可号:
      n?.title.endsWith('许可') || (op.action === '复核恢复' && /许可|侵入/.test(s.alarm?.fault || ''))
        ? 'P-' + id
        : f.许可号,
    设备编号: f.设备编号 || 'EQ01',
    起点: n?.title === '桥机实际入库' ? f.转接区 : f.股道 || slot?.slot || f.筒仓,
    目的地: dest,
    指令号: 'CMD-' + id,
    执行岗位: a?.staff || '',
    作业内容: a?.duty || '',
    交接方式: a?.method || '',
    实际位置: n?.title === '进入装货工位' ? f.目标工位 : isMachine(n) ? dest : lastPosition(s),
    实物位置:
      s.index === 2 && f.转接区 && s.remaining
        ? f.转接区
        : lastPosition(s) === '待现场核实'
          ? '模拟现场位置'
          : lastPosition(s),
    授权量: String(s.held ? s.remaining : (slot?.left ?? s.remaining)),
    剩余量: String(s.remaining),
    已完成量: String(prior ? progress(prior, entries).amount : s.amount),
    分配量: String(left),
    可用量: String(left),
    实装量: String(s.sent?.data?.授权量 || s.remaining),
    数量: String(q),
    吊具: f.钢种 === '卷材' ? 'C型吊具' : '磁吸吊具',
    磅单号: '磅-' + id,
    重量: String(weigh ? round(+weigh.重量 + t.quantity) : 10),
    计量净重: String(s.amount),
    来源事件号: 'E-' + id,
    原始凭据: 'R-' + id,
    核验人: t.steps[s.index]?.role || '交接岗',
    责任岗位: t.steps[s.index]?.role || '交接岗',
    来源系统: op.system,
    影响对象: t.detail,
    记账凭据: 'B-' + id,
    仓储单号: f.出库单 || 'WMS-' + id,
    记账行: id,
    答复原因: op.action === '拒绝任务' ? '' : '来源及计划明细核对一致',
    隐患: '无',
    差额: '0',
    影响库位: s.resource || '无',
  };
  return Object.fromEntries(
    op.fields.map((k) => [k, k === '物料编码' ? values[k] : values[k] || choices[k]?.[0] || '模拟' + k]),
  );
}
