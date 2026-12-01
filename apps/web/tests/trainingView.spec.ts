import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import TrainingView from '../src/views/TrainingView.vue'
import { coreApi } from '../src/services/core'
import { useConfigStore } from '../src/stores/config'
import type { KnowledgeDomain, NextAssignment } from '../src/types/api'

vi.mock('../src/services/core', async importOriginal => {
  const actual = await importOriginal<typeof import('../src/services/core')>()
  return { ...actual, coreApi: { knowledgeDomains: vi.fn(), createSession: vi.fn(), nextAssignment: vi.fn(), submitAnswer: vi.fn() } }
})

const INTRO_KEY = 'mindtrain-codex-intro-seen'
const domain = { id: 'domain-a', name: 'Domain A' } as KnowledgeDomain

function mountView() {
  return mount(TrainingView, { global: { stubs: { RouterLink: { template: '<a><slot /></a>' } } } })
}

beforeEach(() => {
  localStorage.clear()
  setActivePinia(createPinia())
  useConfigStore().token = 'test-only'
})
afterEach(() => vi.resetAllMocks())

describe('TrainingView', () => {
  it('loads training domains on mount for a returning visitor who already saw the intro', async () => {
    localStorage.setItem(INTRO_KEY, '1')
    vi.mocked(coreApi.knowledgeDomains).mockResolvedValue([domain])

    const wrapper = mountView()
    await flushPromises()

    expect(coreApi.knowledgeDomains).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain('本次训练：Domain A')
    expect(wrapper.text()).not.toContain('推荐使用 Codex 完成完整训练')
  })

  it('waits for the intro to be dismissed before loading domains and explains the /mcp proxy', async () => {
    vi.mocked(coreApi.knowledgeDomains).mockResolvedValue([domain])

    const wrapper = mountView()
    await flushPromises()

    expect(coreApi.knowledgeDomains).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('转发到 Trainer MCP')
  })

  it('exposes option selection through aria-pressed without hinting at the answer count', async () => {
    localStorage.setItem(INTRO_KEY, '1')
    vi.mocked(coreApi.knowledgeDomains).mockResolvedValue([domain])
    vi.mocked(coreApi.createSession).mockResolvedValue({ id: 's', targetCount: 5, completedMainQuestions: 0 } as never)
    vi.mocked(coreApi.nextAssignment).mockResolvedValue({
      status: 'assignment',
      assignment: {
        assignmentId: 'a', attemptType: 'main', sourceKind: 'review',
        question: { id: 'q', type: 'multiple_choice', title: 'T', stem: 'Stem', difficulty: 2,
          options: [{ id: 'A', text: 'Alpha' }, { id: 'B', text: 'Beta' }] },
      },
    } as unknown as NextAssignment)

    const wrapper = mountView()
    await flushPromises()
    await wrapper.findAll('button').find(button => button.text().includes('开始今日训练'))!.trigger('click')
    await flushPromises()

    const options = wrapper.findAll('.option-list button')
    expect(options.map(option => option.attributes('aria-pressed'))).toEqual(['false', 'false'])
    expect(options[0].attributes('aria-label')).toBe('选项 A：Alpha')
    await options[1].trigger('click')
    expect(options.map(option => option.attributes('aria-pressed'))).toEqual(['false', 'true'])
    expect(wrapper.text()).toContain('点击选项作答，确认后提交')
  })

  it('answers with A–D or 1–4 keys and submits on Enter', async () => {
    localStorage.setItem(INTRO_KEY, '1')
    vi.mocked(coreApi.knowledgeDomains).mockResolvedValue([domain])
    vi.mocked(coreApi.createSession).mockResolvedValue({ id: 's', targetCount: 5, completedMainQuestions: 0 } as never)
    vi.mocked(coreApi.nextAssignment).mockResolvedValue({
      status: 'assignment',
      assignment: {
        assignmentId: 'a', attemptType: 'main', sourceKind: 'review',
        question: { id: 'q', type: 'multiple_choice', title: 'T', stem: 'Stem', difficulty: 2,
          options: [{ id: 'A', text: 'Alpha' }, { id: 'B', text: 'Beta' }, { id: 'C', text: 'Gamma' }, { id: 'D', text: 'Delta' }] },
      },
    } as unknown as NextAssignment)
    vi.mocked(coreApi.submitAnswer).mockResolvedValue({
      correct: true, score: 100, correctOptionIds: ['A', 'C'],
      explanation: { conclusion: 'Because.', mechanism: [], optionAnalysis: [] },
    } as never)

    const wrapper = mountView()
    await flushPromises()
    await wrapper.findAll('button').find(button => button.text().includes('开始今日训练'))!.trigger('click')
    await flushPromises()

    const press = async (key: string) => { window.dispatchEvent(new KeyboardEvent('keydown', { key })); await flushPromises() }
    await press('3')
    await press('a')
    await press('b')
    await press('B')
    const pressed = wrapper.findAll('.option-list button').map(option => option.attributes('aria-pressed'))
    expect(pressed).toEqual(['true', 'false', 'true', 'false'])

    await press('Enter')
    expect(coreApi.submitAnswer).toHaveBeenCalledWith('a', 'A,C')
    expect(wrapper.text()).toContain('Because.')
    wrapper.unmount()
  })
})
