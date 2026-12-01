import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { coreApi, CoreApiError, onUnauthorized } from '../src/services/core'
import {
  SETTINGS_STORAGE_KEY,
  TOKEN_STORAGE_KEY,
  UNAUTHORIZED_MESSAGE,
  useConfigStore,
} from '../src/stores/config'

function jsonResponse(status: number, body: unknown) {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
}

beforeEach(() => {
  localStorage.clear()
  sessionStorage.clear()
  setActivePinia(createPinia())
})

afterEach(() => {
  onUnauthorized(undefined)
  vi.unstubAllGlobals()
})

describe('config store token storage', () => {
  it('migrates a legacy localStorage token into sessionStorage and removes it from localStorage', () => {
    localStorage.setItem(SETTINGS_STORAGE_KEY, JSON.stringify({ apiBaseUrl: 'https://train.example.com/api/v1', token: 'legacy-token' }))

    const config = useConfigStore()

    expect(config.token).toBe('legacy-token')
    expect(config.apiBaseUrl).toBe('https://train.example.com/api/v1')
    expect(sessionStorage.getItem(TOKEN_STORAGE_KEY)).toBe('legacy-token')
    expect(JSON.parse(localStorage.getItem(SETTINGS_STORAGE_KEY)!)).toEqual({ apiBaseUrl: 'https://train.example.com/api/v1' })
  })

  it('keeps an existing session token over a stale legacy token while still scrubbing localStorage', () => {
    sessionStorage.setItem(TOKEN_STORAGE_KEY, 'session-token')
    localStorage.setItem(SETTINGS_STORAGE_KEY, JSON.stringify({ apiBaseUrl: '/api/v1', token: 'stale' }))

    expect(useConfigStore().token).toBe('session-token')
    expect(localStorage.getItem(SETTINGS_STORAGE_KEY)).not.toContain('stale')
  })

  it('saves the token only to sessionStorage', () => {
    const config = useConfigStore()
    config.save({ apiBaseUrl: 'https://train.example.com/', token: ' fresh ' })

    expect(sessionStorage.getItem(TOKEN_STORAGE_KEY)).toBe('fresh')
    expect(JSON.parse(localStorage.getItem(SETTINGS_STORAGE_KEY)!)).toEqual({ apiBaseUrl: 'https://train.example.com/api/v1' })

    config.clear()
    expect(sessionStorage.getItem(TOKEN_STORAGE_KEY)).toBeNull()
    expect(localStorage.getItem(SETTINGS_STORAGE_KEY)).toBeNull()
  })
})

describe('401 handling', () => {
  it('clears the rejected token, sets a notice and notifies the router hook once', async () => {
    const config = useConfigStore()
    config.save({ apiBaseUrl: '/api/v1', token: 'expired' })
    const handler = vi.fn()
    onUnauthorized(handler)
    vi.stubGlobal('fetch', vi.fn(async () => jsonResponse(401, { code: 'unauthorized', message: 'A valid bearer token is required' })))

    const error = await coreApi.knowledgeDomains().catch((cause: unknown) => cause)

    expect(error).toBeInstanceOf(CoreApiError)
    expect(error).toMatchObject({ status: 401, code: 'unauthorized', message: UNAUTHORIZED_MESSAGE })
    expect(config.token).toBe('')
    expect(config.configured).toBe(false)
    expect(config.authNotice).toBe(UNAUTHORIZED_MESSAGE)
    expect(sessionStorage.getItem(TOKEN_STORAGE_KEY)).toBeNull()
    expect(handler).toHaveBeenCalledTimes(1)

    // A follow-up anonymous 401 (e.g. public dashboard disabled) must not trigger another redirect.
    await coreApi.overview().catch(() => undefined)
    expect(handler).toHaveBeenCalledTimes(1)
  })

  it('does not clear a token saved while the rejected request was in flight', async () => {
    const config = useConfigStore()
    config.save({ apiBaseUrl: '/api/v1', token: 'old' })
    const handler = vi.fn()
    onUnauthorized(handler)
    vi.stubGlobal('fetch', vi.fn(async () => {
      config.save({ apiBaseUrl: '/api/v1', token: 'new' })
      return jsonResponse(401, {})
    }))

    await coreApi.overview().catch(() => undefined)

    expect(config.token).toBe('new')
    expect(handler).not.toHaveBeenCalled()
  })
})
