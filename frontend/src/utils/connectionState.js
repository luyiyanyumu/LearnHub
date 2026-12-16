import { ref } from 'vue'

export const backendDown = ref(false)
export const backendDownReason = ref('')

// A transport failure or a proxy error warrants a check, never a global verdict.
export function isLinkError(err) {
  if (!err || err.code === 'ERR_CANCELED' || err.name === 'AbortError') return false
  if (err.config?.serverMayContinueOnTimeout && ['ECONNABORTED', 'ETIMEDOUT'].includes(err.code)) return false
  return !err.response || [502, 503, 504].includes(err.response.status)
}

export function markBackendDown(err) {
  backendDownReason.value = err?.message || '网络错误'
  backendDown.value = true
}

async function healthRequest(signal) {
  const response = await fetch('/api/health', { signal, cache: 'no-store', headers: { Accept: 'application/json' } })
  // A login page or a static fallback from a proxy is not a successful heartbeat.
  if (response.ok) {
    const body = await response.json()
    return body?.code === 200 && body?.data === 'ok'
  }
  // A previous backend may be serving requests during a rolling upgrade.
  // A permission error or a missing route still proves that it answered.
  return response.status >= 400 && response.status < 500
}

export function createBackendMonitor({ probe = healthRequest, schedule = setTimeout, cancel = clearTimeout } = {}) {
  const normal = 30000, confirm = 1500, recovery = 5000
  let running = false
  let failures = 0
  let timer, current

  function later(ms) {
    cancel(timer)
    timer = schedule(check, ms)
  }

  function invalidate() {
    const previous = current
    current = null
    previous?.controller.abort()
  }

  function reachable() {
    if (!backendDown.value && !failures && !current) return
    invalidate()
    failures = 0
    backendDown.value = false
    backendDownReason.value = ''
    if (running) later(normal)
  }

  async function run(request) {
    const timeout = setTimeout(() => request.controller.abort(), 3000)
    let ok = false
    try {
      ok = await probe(request.controller.signal)
    } catch {
      // Health requests bypass the business interceptor and its error toasts.
    } finally {
      clearTimeout(timeout)
    }
    if (current !== request) return // superseded by a successful API call or unmount
    if (ok) return reachable()
    current = null
    if (++failures >= 2) markBackendDown({ message: '连续两次未能连接到后端，正在自动重试' })
    later(failures === 1 ? confirm : recovery)
  }

  function check() {
    if (!running || current) return current?.promise
    cancel(timer)
    const request = { controller: new AbortController() }
    current = request
    request.promise = run(request)
    return request.promise
  }

  function suspect() {
    // Bursts of failed requests share one probe and cannot accelerate confirmation.
    if (!failures && !backendDown.value) return check()
  }

  function resume() {
    if (globalThis.document?.visibilityState === 'visible') check()
  }

  function start() {
    if (running) return
    running = true
    globalThis.window?.addEventListener('online', check)
    globalThis.window?.addEventListener('offline', suspect)
    globalThis.document?.addEventListener('visibilitychange', resume)
    later(backendDown.value ? recovery : normal)
  }

  function stop() {
    running = false
    cancel(timer)
    invalidate()
    failures = 0
    globalThis.window?.removeEventListener('online', check)
    globalThis.window?.removeEventListener('offline', suspect)
    globalThis.document?.removeEventListener('visibilitychange', resume)
  }

  return { start, stop, check, suspect, reachable }
}

export const backendMonitor = createBackendMonitor()
export const markBackendUp = backendMonitor.reachable
