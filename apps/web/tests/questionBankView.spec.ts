import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import QuestionBankView from '../src/views/QuestionBankView.vue'
import { coreApi, CoreApiError } from '../src/services/core'
import { useConfigStore } from '../src/stores/config'
import type { QuestionPage, QuestionSummary } from '../src/types/api'

vi.mock('vue-router', () => ({ useRoute: () => ({ query: {} }) }))
vi.mock('../src/services/core', async importOriginal => {
  const actual = await importOriginal<typeof import('../src/services/core')>()
  return { ...actual, coreApi: { knowledgeDomains: vi.fn(), questions: vi.fn(), question: vi.fn() } }
})

function summary(id: string, title = id): QuestionSummary {
  return {
    id, title, stem: `${title} stem`, domainId: 'd', version: 1, type: 'single_choice', topicIds: [], difficulty: 2,
    sources: [], attemptCount: 1, correctCount: 1, wrongCount: 0, lastAnsweredAt: null, nextReviewAt: null,
    createdAt: '2026-01-01T00:00:00Z', status: 'active', deletedAt: null, deletionReason: null,
  }
}

function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>(done => { resolve = done })
  return { promise, resolve }
}

function mountView() {
  return mount(QuestionBankView, { global: { stubs: { RouterLink: { template: '<a><slot /></a>' } } } })
}

beforeEach(() => {
  setActivePinia(createPinia())
  useConfigStore().token = 'test-only'
  vi.mocked(coreApi.knowledgeDomains).mockResolvedValue([])
})
afterEach(() => { vi.useRealTimers(); vi.resetAllMocks() })

describe('QuestionBankView', () => {
  it('ignores a slow response for an older search and aborts it', async () => {
    vi.useFakeTimers()
    const initial = deferred<QuestionPage>()
    const stale = deferred<QuestionPage>()
    const fresh = deferred<QuestionPage>()
    const signals: AbortSignal[] = []
    vi.mocked(coreApi.questions)
      .mockImplementationOnce(async (_filters, signal) => { signals.push(signal!); return initial.promise })
      .mockImplementationOnce(async (_filters, signal) => { signals.push(signal!); return stale.promise })
      .mockImplementationOnce(async (_filters, signal) => { signals.push(signal!); return fresh.promise })
    const wrapper = mountView()
    initial.resolve({ items: [summary('initial')], total: 1, nextCursor: null })
    await flushPromises()

    const search = wrapper.get('input[placeholder="搜索题目标题或题干"]')
    await search.setValue('old')
    await vi.advanceTimersByTimeAsync(200)
    await search.setValue('new')
    await vi.advanceTimersByTimeAsync(200)
    expect(coreApi.questions).toHaveBeenCalledTimes(3)
    expect(signals[1].aborted).toBe(true)

    fresh.resolve({ items: [summary('fresh', 'Fresh result')], total: 1, nextCursor: null })
    await flushPromises()
    stale.resolve({ items: [summary('stale', 'Stale result')], total: 1, nextCursor: null })
    await flushPromises()

    expect(wrapper.text()).toContain('Fresh result')
    expect(wrapper.text()).not.toContain('Stale result')
  })

  it('loads more questions with nextCursor and hides the button on the last page', async () => {
    vi.mocked(coreApi.questions)
      .mockResolvedValueOnce({ items: [summary('q1', 'First')], total: 2, nextCursor: '1' })
      .mockResolvedValueOnce({ items: [summary('q2', 'Second')], total: 2, nextCursor: null })
    const wrapper = mountView()
    await flushPromises()
    expect(vi.mocked(coreApi.questions).mock.calls[0][0]).not.toHaveProperty('cursor')

    const more = wrapper.findAll('button').find(button => button.text().includes('加载更多'))
    expect(more?.text()).toContain('1 / 2')
    await more!.trigger('click')
    await flushPromises()

    expect(vi.mocked(coreApi.questions).mock.calls[1][0]).toMatchObject({ cursor: '1' })
    expect(wrapper.findAll('.question-row').map(row => row.find('strong').text())).toEqual(['First', 'Second'])
    expect(wrapper.findAll('button').some(button => button.text().includes('加载更多'))).toBe(false)
  })

  it('surfaces a domain-list failure instead of swallowing it', async () => {
    vi.mocked(coreApi.knowledgeDomains).mockRejectedValue(new CoreApiError('Core unavailable', 503))
    vi.mocked(coreApi.questions).mockResolvedValue({ items: [], total: 0, nextCursor: null })
    const wrapper = mountView()
    await flushPromises()
    expect(wrapper.get('[role="alert"]').text()).toContain('领域列表读取失败：Core unavailable')
  })
})
