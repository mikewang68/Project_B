import { shallowRef, watch } from 'vue'
import type { PersonnelPoint } from '@/types/overview'

// 只限定地图统计的时间窗口，不改网关离线、越界或告警判定。
export const reportWindowSeconds = 60

/** 只在下一条位置过期时重新核算。即使定位流停止，旧点也不会一直纳入近一分钟人数。 */
export function useMapPositions<T extends PersonnelPoint>(read: () => T[]) {
  const positions = shallowRef<T[]>([])
  watch(read, (people, _, cleanup) => {
    let timer: ReturnType<typeof setTimeout> | undefined
    function update() {
      const now = Date.now()
      let next = Infinity
      positions.value = people.map(person => {
        if (person.positionSource !== 'live') return person
        const at = Date.parse(person.reportedAt ?? '')
        if (!Number.isFinite(at) || at > now) return { ...person, positionSource: 'unknown' as const }
        const expiry = at + reportWindowSeconds * 1000
        if (expiry <= now) return { ...person, positionSource: 'expired' as const }
        next = Math.min(next, expiry)
        return person
      })
      if (Number.isFinite(next)) timer = setTimeout(update, next - now)
    }
    update()
    cleanup(() => clearTimeout(timer))
  }, { immediate: true, flush: 'sync' })
  return positions
}
