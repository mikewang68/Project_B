/**
 * 事件时间展示：统一按货场所在时区（Asia/Shanghai）显示，不受浏览器时区影响。
 * 带上日期，避免「22:14:08」看不出是今天还是上个月。
 */
const FORMATTER = new Intl.DateTimeFormat('en-GB', {
  timeZone: 'Asia/Shanghai',
  year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit',
  hourCycle: 'h23',
})

function partsOf(date: Date): Record<string, string> {
  return Object.fromEntries(FORMATTER.formatToParts(date).map((part) => [part.type, part.value]))
}

function format(iso: unknown, fallback: string, now: Date, withSeconds: boolean): string {
  if (typeof iso !== 'string' || !iso) return fallback
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return fallback
  const p = partsOf(date)
  const year = p.year === partsOf(now).year ? '' : `${p.year}-`
  return `${year}${p.month}-${p.day} ${p.hour}:${p.minute}${withSeconds ? `:${p.second}` : ''}`
}

/** 「月-日 时:分:秒」，非今年时补年份；没有可用的 ISO 时间就原样返回 fallback。 */
export function formatEventTime(iso: unknown, fallback = '', now: Date = new Date()): string {
  return format(iso, fallback, now, true)
}

/** 「月-日 时:分」，用于卡片等窄位置。 */
export function formatEventMinute(iso: unknown, fallback = '', now: Date = new Date()): string {
  return format(iso, fallback, now, false)
}

/** 「月-日 时:分:秒（多久前）」，用于心跳、上报时间，一眼看出数据有多旧。 */
export function formatEventTimeAgo(iso: string | null | undefined, fallback = '', now: Date = new Date()): string {
  const time = formatEventTime(iso, '', now)
  return time ? `${time}（${formatDuration((now.getTime() - new Date(iso!).getTime()) / 1000)}前）` : fallback
}

/** 秒数转成人能读的时长，只保留最大的两级单位。 */
export function formatDuration(totalSec: number): string {
  const sec = Math.max(0, Math.floor(Number.isFinite(totalSec) ? totalSec : 0))
  if (sec < 60) return `${sec} 秒`
  if (sec < 3600) return `${Math.floor(sec / 60)} 分 ${sec % 60} 秒`
  if (sec < 86400) return `${Math.floor(sec / 3600)} 小时 ${Math.floor((sec % 3600) / 60)} 分`
  return `${Math.floor(sec / 86400)} 天 ${Math.floor((sec % 86400) / 3600)} 小时`
}
