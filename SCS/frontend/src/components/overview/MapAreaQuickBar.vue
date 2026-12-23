<script setup lang="ts">
import { computed } from 'vue'
import { findAreaCode } from '@/adapters/mapSafety'
import type { EquipmentPoint, MapCollisionPair, PersonnelPoint } from '@/types/overview'

const props = withDefaults(defineProps<{
  activeAreaCode?: string
  equipment?: EquipmentPoint[]
  people?: PersonnelPoint[]
  collisionPairs?: MapCollisionPair[]
}>(), {
  activeAreaCode: '',
  equipment: () => [],
  people: () => [],
  collisionPairs: () => [],
})

const emit = defineEmits<{
  selectArea: [code: string]
  focusPair: [pair: MapCollisionPair]
}>()

interface KeyZoneDef {
  code: string
  label: string
  includeCodes: string[]
}

const KEY_ZONES: readonly KeyZoneDef[] = [
  { code: 'AREA-RAIL-STEEL', label: '钢材门吊区', includeCodes: ['AREA-RAIL-STEEL'] },
  { code: 'AREA-WH-STEEL', label: '钢筋仓库区', includeCodes: ['AREA-WH-STEEL'] },
  { code: 'AREA-TIP-ROOM', label: '翻箱卸料区', includeCodes: ['AREA-TIP-ROOM', 'AREA-RAIL-BULK'] },
  { code: 'AREA-SILO-BULK', label: '筒仓装料区', includeCodes: ['AREA-SILO-BULK'] },
  { code: 'AREA-ROAD-GATE', label: '东门道口区', includeCodes: ['AREA-ROAD-GATE'] },
]

type ZoneTone = 'normal' | 'warning' | 'danger'

interface ZoneChip {
  code: string
  label: string
  tone: ZoneTone
  riskCount: number
}

function severityRank(tone: ZoneTone): number {
  return tone === 'danger' ? 2 : tone === 'warning' ? 1 : 0
}

function maxTone(a: ZoneTone, b: ZoneTone): ZoneTone {
  return severityRank(b) > severityRank(a) ? b : a
}

function pairSeverity(pair: MapCollisionPair): number {
  if (pair.state === 'danger') return 3
  if (pair.state === 'warning' || pair.state === 'uncertain' || pair.radarDown) return 2
  return 0
}

const equipmentArea = computed(() => {
  const map = new Map<string, string>()
  for (const item of props.equipment) {
    const code = findAreaCode(item)
    if (code) map.set(item.id, code)
  }
  return map
})

const riskyPairs = computed(() =>
  props.collisionPairs
    .filter((pair) => pair.radarDown || (pair.state !== 'normal' && pair.state !== 'mitigated'))
    .sort((a, b) => pairSeverity(b) - pairSeverity(a) || (a.distance ?? 999) - (b.distance ?? 999)),
)

const zoneChips = computed<ZoneChip[]>(() => {
  let siteTone: ZoneTone = 'normal'
  let siteRisks = 0

  for (const item of props.equipment) {
    if (item.state === 'danger') { siteTone = 'danger'; siteRisks += 1 }
    else if (item.state === 'warning') { siteTone = maxTone(siteTone, 'warning'); siteRisks += 1 }
  }
  for (const person of props.people) {
    if (person.state === 'danger') { siteTone = 'danger'; siteRisks += 1 }
    else if (person.state === 'warning') { siteTone = maxTone(siteTone, 'warning'); siteRisks += 1 }
  }

  const chips: ZoneChip[] = [
    { code: '', label: '全厂总览', tone: siteTone, riskCount: siteRisks },
  ]

  for (const zone of KEY_ZONES) {
    const matched = new Set(zone.includeCodes)
    let tone: ZoneTone = 'normal'
    let riskCount = 0

    for (const item of props.equipment) {
      const code = equipmentArea.value.get(item.id)
      if (!code || !matched.has(code)) continue
      if (item.state === 'danger') { tone = 'danger'; riskCount += 1 }
      else if (item.state === 'warning') { tone = maxTone(tone, 'warning'); riskCount += 1 }
    }
    for (const person of props.people) {
      const code = findAreaCode(person)
      if (!code || !matched.has(code)) continue
      if (person.state === 'danger') { tone = 'danger'; riskCount += 1 }
      else if (person.state === 'warning') { tone = maxTone(tone, 'warning'); riskCount += 1 }
    }
    for (const pair of riskyPairs.value) {
      const fromCode = equipmentArea.value.get(pair.fromId)
      const toCode = equipmentArea.value.get(pair.toId)
      if ((fromCode && matched.has(fromCode)) || (toCode && matched.has(toCode))) {
        tone = maxTone(tone, pair.state === 'danger' ? 'danger' : 'warning')
      }
    }

    chips.push({ code: zone.code, label: zone.label, tone, riskCount })
  }
  return chips
})

const topRiskyPair = computed(() => riskyPairs.value[0])
const topRiskyTone = computed<ZoneTone>(() => (topRiskyPair.value?.state === 'danger' ? 'danger' : 'warning'))
</script>

<template>
  <div class="map-zone-bar" role="toolbar" aria-label="重点作业区快速切换">
    <div class="map-zone-bar__chips">
      <button
        v-for="chip in zoneChips"
        :key="chip.code || 'all'"
        type="button"
        class="map-zone-chip"
        :class="{ 'is-active': activeAreaCode === chip.code }"
        :data-tone="chip.tone"
        :aria-pressed="activeAreaCode === chip.code"
        @click="emit('selectArea', chip.code)"
      >
        <i class="map-zone-chip__dot" aria-hidden="true"></i>
        <span>{{ chip.label }}</span>
        <em v-if="chip.riskCount > 0 && chip.code" class="map-zone-chip__count">{{ chip.riskCount }}</em>
      </button>
    </div>
    <button
      v-if="topRiskyPair"
      type="button"
      class="map-zone-bar__alert"
      :data-tone="topRiskyTone"
      @click="emit('focusPair', topRiskyPair)"
    >
      <i aria-hidden="true"></i>
      <span>防碰撞关注 {{ riskyPairs.length }} 组</span>
      <small v-if="topRiskyPair.distance != null && !topRiskyPair.radarDown">{{ topRiskyPair.distance.toFixed(1) }}m</small>
      <small v-else>待确认</small>
    </button>
  </div>
</template>
