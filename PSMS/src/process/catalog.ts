export const modules = [
  ['tasks', '任务接收', 'UI-002'],
  ['split', '任务分解', 'UI-004'],
  ['orders', '工序组织', 'UI-003'],
  ['devices', '设备协同', 'UI-005'],
  ['records', '执行跟踪', 'UI-006'],
  ['results', '结果反馈', 'UI-011'],
  ['exceptions', '异常处置', 'UI-008'],
  ['recovery', '任务恢复', 'UI-009'],
] as const;

export const warehouse = '装卸区仓储系统',
  health = '设备健康管理系统',
  safety = '安全联锁监控系统';
export const crane = '起重设备控制侧',
  control = '散料控制系统',
  rail = '铁路到发系统',
  road = '公路发运侧',
  scale = '地磅计量侧';
export type Page = (typeof modules)[number][0];
export type Node = { page: Page; system: string; title: string; fields: string[]; dispatch?: boolean };
function node(page: Page, system: string, title: string, fields: string, dispatch = false): Node {
  return { page, system, title, fields: fields.split(' ').filter(Boolean), dispatch };
}
const track = (title: string, fields: string, system = road) => node('records', system, title, fields);
const result = (title: string, fields: string, system = warehouse) => node('results', system, title, fields);
const organize = (system: string, title: string, fields: string, dispatch = false) =>
  node('orders', system, title, fields, dispatch);
const device = (system: string, title: string, fields: string, dispatch = false) =>
  node('devices', system, title, fields, dispatch);
const reserve = (title: string, fields: string) =>
  node('split', warehouse, title, fields + ' 可用量 分配量 确认号 预留到期');
const equipment = organize(
  health,
  '设备可用状态',
  '设备编号 在线状态 故障状态 占用状态 检修限制 数据质量 采集时间 状态到期',
);
const clearance = organize(safety, '区域清场', '作业区域 清场范围 核验岗位 清场结论');
const permit = (title: string) => organize(safety, title, '关联工单 许可区域 许可号 许可到期 许可状态');
const unload = [equipment, clearance, permit('卸车许可')];
const truck = [
  track('进场识别', '车牌 身份核验 实际位置'),
  track('空车过磅', '车牌 磅单号 衡器 重量 称重单位', scale),
  organize(road, '发送工位与引导确认', '车牌 目标工位 引导确认', true),
  track('前往指定区域', '车牌 实际位置'),
  track('到位等待', '车牌 等待区'),
  track('进入装货工位', '关联工单 车牌 实际位置'),
];
const full = [
  track('转至厂区出入口', '车牌 实际位置'),
  result('满车复磅', '车牌 磅单号 衡器 重量 称重单位', scale),
];
const gate = result('站口交接', '车牌 实际位置 身份核验', road);
const handover = [
  organize(rail, '车体检查与空车验收', '车厢 股道 实际位置 外观检查 验收结果'),
  organize(rail, '空车调车请求', '车组 车厢 股道', true),
  node('tasks', rail, '接收空车调车任务', '正式调车单 原卸车单 车组 车厢 股道'),
  track('摘挂与编组', '正式调车单 实际车组 车厢 股道 实际位置 摘挂结果', rail),
  result('空车发送或返回', '正式调车单 实际车组 车厢 股道 发送结果 实际去向', rail),
];
const steel = '钢种 规格 件料 批次 数量 单位';
const book = (name: string, fields: string) => result(name, '仓储单号 记账行 ' + fields + ' 记账凭据');
const reset = (name: string) => device(crane, name, '设备编号 复位确认');
const dust = (title: string) => device(control, title, '除尘状态');
export const flows: Record<string, Node[][]> = {
  'TL-1201': [
    [reserve('申请收料筒仓', '料种 批次 筒仓 可达线路 线路状态 目标工位')],
    unload,
    [
      device(crane, '门机吊箱落位', '车厢 箱号 实际位置', true),
      device(control, '卸料及接地确认', '箱号 卸料确认 接地检测'),
      dust('卸料室除尘'),
      device(control, '翻箱卸料入仓', '筒仓 实装量', true),
    ],
    [
      organize('现场岗位', '逐箱清理验收', '箱号 残料清理 交箱验收 卸料口关闭'),
      track('空箱回吊', '箱号 车厢 实际位置', crane),
      track('翻箱机返回工位', '实际位置 复位确认', control),
      ...handover,
    ],
    [book('入仓记账', '筒仓 批次 数量 单位')],
  ],
  'FY-1202': [
    [
      organize(road, '罐车装车业务单', '业务单号', true),
      reserve('申请供料筒仓', '料种 批次 筒仓 目标工位 线路状态'),
    ],
    [...truck, organize(road, '装料口对位', '车牌 对位结果')],
    [
      equipment,
      permit('装车许可'),
      dust('库底装车除尘'),
      device(control, '库底定量装车', '筒仓 车牌 实装量', true),
    ],
    [
      organize(road, '封盖或封签', '车牌 封盖或封签'),
      ...full,
      result('计量确认', '车牌 计量净重 计量依据 差异结论', scale),
      book('发运记账', '筒仓 车牌 数量 单位'),
      gate,
    ],
  ],
  'TL-1203': [
    [reserve('申请入库库位', '库位 货位 批次 规格 目标工位 转接区')],
    [...unload, device(crane, '库外门机交出', '车厢 实际位置 ' + steel, true), reset('门机复位')],
    [
      device(crane, '库内桥机接手', '转接区 件料 批次'),
      device(crane, '桥机实际入库', '实际位置 ' + steel, true),
      reset('桥机复位'),
    ],
    [result('车厢卸车完成', '车厢 数量 单位', rail), book('仓储实收', '实际位置 ' + steel)],
    handover,
  ],
  'FY-1204': [
    [
      organize(warehouse, '钢材出库指令', '出库单 明细号 受理结果', true),
      reserve('确认取货明细', '出库单 车牌 货位 批次 规格 件料 目标工位'),
    ],
    [...truck, equipment, permit('装车许可')],
    [
      device(crane, '桥机取货与摆放', '货位 车牌 实际位置 吊具 摆放确认 ' + steel, true),
      organize(road, '逐行核对实装', '车牌 ' + steel),
      organize(road, '捆扎加固与封签', '车牌 捆扎加固 封签号'),
      reset('桥机复位'),
    ],
    [...full, book('仓储实发', '出库单 货位 车牌 ' + steel), gate],
  ],
};
export const checks: Record<string, [string, string][][]> = Object.fromEntries(
  Object.entries(flows).map(([id, stages]) => [id, stages.map((nodes) => nodes.map((n) => [n.system, n.title]))]),
);
