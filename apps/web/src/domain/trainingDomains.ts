import type { KnowledgeDomain } from '../types/api'

/**
 * Preselects a domain only when the choice is unambiguous: the single domain, or the only domain
 * that has questions (the Web can only review existing questions).
 */
export function initialTrainingDomainId(domains: KnowledgeDomain[]): string {
  if (domains.length === 1) return domains[0].id
  const trainable = domains.filter(domain => domain.activeQuestionCount > 0)
  return trainable.length === 1 ? trainable[0].id : ''
}
