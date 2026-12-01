import { computed, ref } from 'vue'
import { defineStore } from 'pinia'

/** Non-secret settings (API base URL) persist across browser restarts. */
export const SETTINGS_STORAGE_KEY = 'mindtrain.web.config.v1'
/** The bootstrap token is scoped to the current tab and cleared when it closes. */
export const TOKEN_STORAGE_KEY = 'mindtrain.web.token.v1'
export const DEFAULT_API_BASE = '/api/v1'
export const UNAUTHORIZED_MESSAGE = '令牌无效或已过期，请重新输入'

interface SavedConfig {
  apiBaseUrl: string
  token: string
}

function storage(kind: 'localStorage' | 'sessionStorage'): Storage | null {
  try {
    return window[kind] ?? null
  } catch {
    return null
  }
}

function readJson(value: string | null): Record<string, unknown> {
  if (!value) return {}
  try {
    const parsed: unknown = JSON.parse(value)
    return parsed && typeof parsed === 'object' ? parsed as Record<string, unknown> : {}
  } catch {
    // Ignore invalid browser state and allow the user to configure again.
    return {}
  }
}

/**
 * Reads saved settings and migrates a token left in localStorage by older releases
 * into sessionStorage, removing it from localStorage.
 */
function readSavedConfig(): SavedConfig {
  const local = storage('localStorage')
  const session = storage('sessionStorage')
  const saved = readJson(local?.getItem(SETTINGS_STORAGE_KEY) ?? null)
  const apiBaseUrl = typeof saved.apiBaseUrl === 'string' && saved.apiBaseUrl ? saved.apiBaseUrl : DEFAULT_API_BASE
  let token = session?.getItem(TOKEN_STORAGE_KEY) ?? ''
  if ('token' in saved) {
    const legacyToken = typeof saved.token === 'string' ? saved.token.trim() : ''
    if (!token && legacyToken) {
      token = legacyToken
      session?.setItem(TOKEN_STORAGE_KEY, token)
    }
    local?.setItem(SETTINGS_STORAGE_KEY, JSON.stringify({ apiBaseUrl }))
  }
  return { apiBaseUrl, token }
}

export const useConfigStore = defineStore('config', () => {
  const saved = readSavedConfig()
  const apiBaseUrl = ref(saved.apiBaseUrl)
  const token = ref(saved.token)
  const authNotice = ref('')
  const configured = computed(() => token.value.trim().length > 0)

  function persistToken() {
    if (token.value) storage('sessionStorage')?.setItem(TOKEN_STORAGE_KEY, token.value)
    else storage('sessionStorage')?.removeItem(TOKEN_STORAGE_KEY)
  }

  function save(next: SavedConfig) {
    apiBaseUrl.value = normalizeApiBase(next.apiBaseUrl)
    token.value = next.token.trim()
    authNotice.value = ''
    storage('localStorage')?.setItem(SETTINGS_STORAGE_KEY, JSON.stringify({ apiBaseUrl: apiBaseUrl.value }))
    persistToken()
  }

  /** Drops a rejected token so the user is asked to enter a new one. */
  function expireToken(rejectedToken: string) {
    // A newer token may have been saved while the rejected request was in flight.
    if (token.value !== rejectedToken) return false
    token.value = ''
    authNotice.value = UNAUTHORIZED_MESSAGE
    persistToken()
    return true
  }

  function clear() {
    apiBaseUrl.value = DEFAULT_API_BASE
    token.value = ''
    authNotice.value = ''
    storage('localStorage')?.removeItem(SETTINGS_STORAGE_KEY)
    persistToken()
  }

  return { apiBaseUrl, token, authNotice, configured, save, expireToken, clear }
})

export function normalizeApiBase(input: string): string {
  const value = input.trim().replace(/\/+$/, '')
  if (!value) return DEFAULT_API_BASE
  if (value.endsWith('/api/v1')) return value
  if (value.startsWith('/')) return value
  return `${value}/api/v1`
}
