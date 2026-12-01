// Newer Node releases define their own (disabled) Web Storage globals that shadow jsdom's,
// so install an in-memory Storage when the environment does not provide a working one.
class MemoryStorage implements Storage {
  private values = new Map<string, string>()
  get length() { return this.values.size }
  clear() { this.values.clear() }
  getItem(key: string) { return this.values.get(key) ?? null }
  key(index: number) { return [...this.values.keys()][index] ?? null }
  removeItem(key: string) { this.values.delete(key) }
  setItem(key: string, value: string) { this.values.set(key, String(value)) }
}

for (const name of ['localStorage', 'sessionStorage'] as const) {
  let usable: boolean
  try {
    usable = typeof globalThis[name]?.getItem === 'function'
  } catch {
    usable = false
  }
  if (!usable) {
    Object.defineProperty(globalThis, name, { value: new MemoryStorage(), configurable: true, writable: true })
  }
}
