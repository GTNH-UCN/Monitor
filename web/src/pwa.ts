import { ref } from 'vue'

interface BeforeInstallPromptEvent extends Event {
  readonly platforms?: string[]
  prompt(): Promise<void>
  readonly userChoice: Promise<{ outcome: 'accepted' | 'dismissed'; platform: string }>
}

const deferredPrompt = ref<BeforeInstallPromptEvent | null>(null)
export const canInstall = ref(false)
export const installing = ref(false)
export const isStandalone = ref(false)

let initialized = false

function detectStandalone() {
  if (typeof window === 'undefined') return false
  const mediaStandalone = typeof window.matchMedia === 'function'
    && window.matchMedia('(display-mode: standalone)').matches
  const iosStandalone = (window.navigator as { standalone?: boolean }).standalone === true
  return mediaStandalone || iosStandalone
}

export function initPwa() {
  if (initialized || typeof window === 'undefined') return
  initialized = true
  isStandalone.value = detectStandalone()

  if (typeof window.matchMedia === 'function') {
    const query = window.matchMedia('(display-mode: standalone)')
    const onChange = (event: MediaQueryListEvent) => {
      isStandalone.value = event.matches || detectStandalone()
      if (isStandalone.value) {
        deferredPrompt.value = null
        canInstall.value = false
      }
    }
    if (typeof query.addEventListener === 'function') query.addEventListener('change', onChange)
  }

  window.addEventListener('beforeinstallprompt', event => {
    event.preventDefault()
    deferredPrompt.value = event as BeforeInstallPromptEvent
    canInstall.value = true
  })

  window.addEventListener('appinstalled', () => {
    deferredPrompt.value = null
    canInstall.value = false
    isStandalone.value = true
  })

  if ('serviceWorker' in navigator && window.isSecureContext) {
    const register = () => {
      navigator.serviceWorker.register(import.meta.env.BASE_URL + 'sw.js', { updateViaCache: 'none' }).catch(() => {
        /* 浏览器限制或开发环境不允许注册 Service Worker 时静默回退 */
      })
    }
    if (document.readyState === 'complete') register()
    else window.addEventListener('load', register, { once: true })
  }
}

export async function installPwa() {
  const prompt = deferredPrompt.value
  if (!prompt || installing.value) return false
  installing.value = true
  deferredPrompt.value = null
  canInstall.value = false
  try {
    await prompt.prompt()
    const choice = await prompt.userChoice
    return choice.outcome === 'accepted'
  } catch {
    return false
  } finally {
    installing.value = false
  }
}
