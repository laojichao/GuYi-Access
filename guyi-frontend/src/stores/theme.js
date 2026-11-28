import { computed, ref } from 'vue'

const STORAGE_KEY = 'guyi_theme'

function prefersLight() {
  return typeof window !== 'undefined'
    && typeof window.matchMedia === 'function'
    && window.matchMedia('(prefers-color-scheme: light)').matches
}

function readInitialTheme() {
  if (typeof document !== 'undefined' && document.documentElement.dataset.theme) {
    return document.documentElement.dataset.theme === 'light' ? 'light' : 'dark'
  }
  try {
    const saved = localStorage.getItem(STORAGE_KEY)
    if (saved === 'light' || saved === 'dark') return saved
  } catch (e) { /* storage can be unavailable in private mode */ }
  return prefersLight() ? 'light' : 'dark'
}

function applyTheme(value, persist) {
  if (typeof document !== 'undefined') {
    document.documentElement.dataset.theme = value
    document.documentElement.style.colorScheme = value
    const meta = document.querySelector('meta[name="theme-color"]')
    if (meta) meta.setAttribute('content', value === 'light' ? '#eef2f8' : '#050508')
  }
  if (persist) {
    try { localStorage.setItem(STORAGE_KEY, value) } catch (e) { /* ignore */ }
  }
}

const theme = ref(readInitialTheme())
const isDark = computed(() => theme.value === 'dark')

// Keep the attribute and the mobile browser chrome in sync with the stored/system theme.
applyTheme(theme.value, false)

function setTheme(value) {
  if (value !== 'light' && value !== 'dark') return
  theme.value = value
  applyTheme(value, true)
}

function toggleTheme() {
  setTheme(theme.value === 'dark' ? 'light' : 'dark')
}

export function useTheme() {
  return { theme, isDark, setTheme, toggleTheme }
}
