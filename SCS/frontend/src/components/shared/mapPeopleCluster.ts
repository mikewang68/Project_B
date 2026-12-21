import type { PersonnelPoint } from '@/types/overview'

export const DEFAULT_PEOPLE_CLUSTER_DISTANCE = 40

export interface PersonnelCluster {
  key: string
  people: PersonnelPoint[]
  x: number
  y: number
  state: PersonnelPoint['state']
}

function stateForPerson(person: PersonnelPoint): PersonnelPoint['state'] {
  if (person.state === 'danger' || person.risk === '高风险') return 'danger'
  if (person.state === 'warning' || person.risk === '关注') return 'warning'
  if (person.state === 'offline') return 'offline'
  return 'normal'
}

function riskRankForState(state: PersonnelPoint['state']): number {
  return state === 'danger' ? 3 : state === 'warning' ? 2 : state === 'normal' ? 1 : 0
}

function pixelPosition(person: PersonnelPoint, width: number, height: number): { x: number; y: number } {
  return { x: (person.x / 100) * width, y: (person.y / 100) * height }
}

export function personnelPixelDistance(
  first: PersonnelPoint,
  second: PersonnelPoint,
  width: number,
  height: number,
): number {
  const a = pixelPosition(first, width, height)
  const b = pixelPosition(second, width, height)
  return Math.hypot(a.x - b.x, a.y - b.y)
}

export function highestPersonnelRiskState(people: PersonnelPoint[]): PersonnelPoint['state'] {
  if (!people.length) return 'normal'
  return people.reduce<PersonnelPoint['state']>((highest, person) => {
    const state = stateForPerson(person)
    return riskRankForState(state) > riskRankForState(highest) ? state : highest
  }, 'offline')
}

/**
 * Groups points by their current CSS-pixel distance. Connected groups are kept
 * together so a chain of overlapping markers cannot leave a person unrepresented.
 */
export function clusterPersonnel(
  people: PersonnelPoint[],
  width: number,
  height: number,
  threshold = DEFAULT_PEOPLE_CLUSTER_DISTANCE,
): PersonnelCluster[] {
  const visited = new Set<number>()
  const clusters: PersonnelCluster[] = []

  people.forEach((person, startIndex) => {
    if (visited.has(startIndex)) return
    const queue = [startIndex]
    const memberIndexes: number[] = []
    visited.add(startIndex)

    while (queue.length) {
      const currentIndex = queue.shift()
      if (currentIndex === undefined) continue
      memberIndexes.push(currentIndex)
      const current = people[currentIndex]
      if (!current) continue

      people.forEach((candidate, candidateIndex) => {
        if (visited.has(candidateIndex)) return
        if (personnelPixelDistance(current, candidate, width, height) > threshold) return
        visited.add(candidateIndex)
        queue.push(candidateIndex)
      })
    }

    const members = memberIndexes
      .map(index => people[index])
      .filter((member): member is PersonnelPoint => member !== undefined)
    if (!members.length) return
    clusters.push({
      key: members.map(member => member.id).join('|'),
      people: members,
      x: members.reduce((sum, member) => sum + member.x, 0) / members.length,
      y: members.reduce((sum, member) => sum + member.y, 0) / members.length,
      state: highestPersonnelRiskState(members),
    })
  })

  return clusters
}

export function personnelRiskState(person: PersonnelPoint): PersonnelPoint['state'] {
  return stateForPerson(person)
}
