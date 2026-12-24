/**
 * 默认数据源解析（纯函数，供 dtsDataService 与 node --test 单测共用）：
 * - 默认（未设置或未知值）固定为 realtime_readonly，确保门户/公网直接打开即展示真实只读数据；
 * - 仅在显式配置 VITE_DEFAULT_DATA_MODE=offline_sim 时才默认离线仿真；
 * - 页面上的“数据源”切换按钮与 URL ?mode=offline_sim 参数仍可临时切换离线演示。
 */
export function resolveDefaultDataMode(envValue?: string): 'offline_sim' | 'realtime_readonly' {
  return envValue === 'offline_sim' ? 'offline_sim' : 'realtime_readonly'
}
