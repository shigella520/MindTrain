import { describe, expect, it } from 'vitest'
import { initialTrainingDomainId } from '../src/domain/trainingDomains'
import type { KnowledgeDomain } from '../src/types/api'

function domain(id: string, activeQuestionCount = 0): KnowledgeDomain {
  return {
    id,
    name: id,
    description: '',
    originType: 'ai_dialogue',
    rootTopicCount: 1,
    topicCount: 1,
    activeQuestionCount,
    createdAt: '',
    updatedAt: '',
  }
}

describe('training domain selection', () => {
  it('does not invent a domain for an empty catalog', () => {
    expect(initialTrainingDomainId([])).toBe('')
  })

  it('automatically selects the sole domain', () => {
    expect(initialTrainingDomainId([domain('sole')])).toBe('sole')
  })

  it('requires an explicit choice when multiple domains exist', () => {
    expect(initialTrainingDomainId([domain('first'), domain('second')])).toBe('')
  })

  it('selects the only domain that has questions', () => {
    expect(initialTrainingDomainId([domain('empty'), domain('java', 67)])).toBe('java')
  })

  it('requires a choice when several domains have questions', () => {
    expect(initialTrainingDomainId([domain('a', 3), domain('b', 5)])).toBe('')
  })
})
