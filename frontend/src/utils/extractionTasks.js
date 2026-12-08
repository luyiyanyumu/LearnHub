const TERMINAL = new Set(['completed', 'partial', 'failed', 'cancelled'])
const STORAGE_KEY = 'learnhub-document-tasks-v1'
const DISMISSED_STORAGE_KEY = 'learnhub-dismissed-document-tasks-v1'
const MAX_DISMISSED_TASKS = 100
const TASK_ID = /^[\w-]{1,200}$/
const UUID = /^[a-f\d]{8}-[a-f\d]{4}-[a-f\d]{4}-[a-f\d]{4}-[a-f\d]{12}$/i

export function extractionTasksFromRoute(query = {}) {
  const tasks = {}
  if (typeof query.read === 'string' && /^[1-9]\d*$/.test(query.read)) {
    for (const kind of ['media', 'extraction', 'structure']) {
      const id = query[`${kind}Job`]
      if (typeof id === 'string' && UUID.test(id)) tasks[kind] = { id: id.toLowerCase(), fileId: query.read, status: 'queued' }
    }
  }
  if (typeof query.migrationJob === 'string' && UUID.test(query.migrationJob)) {
    tasks.migration = { id: query.migrationJob.toLowerCase(), status: 'queued' }
  }
  return tasks
}

export const extractionTaskFinished = job => TERMINAL.has(job?.status)
export const extractionTaskPaused = job => job?.status === 'paused'

export function extractionTaskPauseAction(job) {
  if (job?.pausable !== true) return null
  if (extractionTaskPaused(job) && job.canResume === true) return 'resume'
  if (['queued', 'running'].includes(job.status) && job.canPause === true) return 'pause'
  return null
}

export function extractionTaskLabel(job) {
  if (job?.status === 'partial' && job.pendingUpgrade === true) {
    const coverage = pendingScanCoverage(job)
    if (coverage?.totalPages > 0 && coverage.completedPages === coverage.totalPages) return '扫描完成，待审核发布'
  }
  return { queued: '排队中', running: '处理中', pausing: '正在暂停', paused: '已暂停', completed: '已完成', partial: '部分完成，仍有内容待处理', failed: '处理失败', cancelled: '已取消' }[job?.status] || '等待状态'
}

const PAGE_STAGE_LABELS = {
  preparing: '准备读取原件',
  extracting: '识别正文',
  repairing: 'DeepSeek OCR 正在分区补扫',
  fallback: '正在用多模态模型补读',
  media: '处理公式与图片',
  saving: '保存正文并更新索引',
}
const NUMBER = new Intl.NumberFormat('zh-CN')

/** A staged scan is not published coverage: keep these counts separate in the UI. */
export function pendingScanCoverage(source) {
  if (!source?.pendingUpgrade || !source.scanProgress) return null
  const scan = source.scanProgress
  return {
    ...scan.report,
    completedPages: scan.completedPages ?? scan.report?.completedPages,
    limitReasons: scan.limitReasons ?? scan.report?.limitReasons,
    canResumeCharacterLimit: scan.canResumeCharacterLimit ?? scan.report?.canResumeCharacterLimit,
  }
}

export function extractionPageProgress(job) {
  const scan = job?.scanMode === true || job?.pendingUpgrade === true
  const candidate = pendingScanCoverage(job)
  const { stage, currentPage, completedPages, totalPages } = job?.pageProgress || candidate || {}
  const validTotal = Number.isInteger(totalPages) && totalPages > 0
  const validCount = validTotal && Number.isInteger(completedPages) && completedPages >= 0 && completedPages <= totalPages
  const pages = validCount ? `${scan ? '扫描通过' : '可用'} ${NUMBER.format(completedPages)} / ${NUMBER.format(totalPages)} 页` : ''
  const working = !extractionTaskFinished(job) && !extractionTaskPaused(job)
  const current = working && (stage === 'extracting' || stage === 'fallback') && Number.isInteger(currentPage) && currentPage > 0
    ? `正在处理原文第 ${NUMBER.format(currentPage)} 页` : ''
  const step = extractionTaskPaused(job)
    ? validCount ? '进度已保存' : ''
    : job?.status === 'pausing'
      ? job.stage || '正在保存已处理的页'
      : job?.stage || (working ? scan && stage === 'extracting' ? '逐页扫描' : PAGE_STAGE_LABELS[stage] : '')
  return {
    pages,
    detail: [step, !job?.stage && job?.status !== 'pausing' && current, job?.pendingUpgrade ? '新结果待发布，原有正文仍可用' : ''].filter(Boolean).join(' · '),
    percentage: validCount ? Math.floor(completedPages / totalPages * 100) : null,
  }
}

/** Stops only local polling. It never cancels or re-submits a server-side job. */
export function createExtractionTaskMonitor({ load, onState, onFinished, onPaused, onError, interval = 2000, schedule = setTimeout, unschedule = clearTimeout }) {
  let generation = 0, timer = null, disposed = false
  function stop() { generation++; if (timer !== null) unschedule(timer); timer = null }
  async function poll(job, current) {
    try {
      const latest = await load(job.id)
      if (disposed || current !== generation) return
      const result = { ...job, ...latest }
      onState(result)
      if (extractionTaskFinished(result)) await onFinished?.(result)
      else if (extractionTaskPaused(result)) await onPaused?.(result)
      else timer = schedule(() => { timer = null; poll(result, current) }, interval)
    } catch (error) { if (!disposed && current === generation) onError?.(error, job) }
  }
  return {
    async watch(job) {
      if (disposed || !job?.id) return
      const current = ++generation
      if (timer !== null) unschedule(timer)
      timer = null
      onState(job)
      if (extractionTaskFinished(job)) await onFinished?.(job)
      else await poll(job, current)
    },
    stop,
    dispose() { disposed = true; stop() },
  }
}

export function readExtractionTasks(storage = globalThis.localStorage) {
  try {
    const value = JSON.parse(storage?.getItem(STORAGE_KEY) || '{}')
    const tasks = Object.fromEntries(['media', 'migration'].filter(kind => validSavedTask(value?.[kind])).map(kind => [kind, value[kind]]))
    const mediaByFile = {}
    for (const job of [tasks.media, ...Object.values(value?.mediaByFile || {})]) {
      if (validSavedTask(job) && /^[1-9]\d*$/.test(String(job.fileId))) mediaByFile[job.fileId] = job
    }
    if (Object.keys(mediaByFile).length) tasks.mediaByFile = mediaByFile
    const cleaning = {}
    const legacy = ['extraction', 'structure'].map(kind => ({ ...value?.[kind], kind }))
    for (const item of [...legacy, ...Object.values(value?.cleaning || {})]) {
      if (validSavedTask(item) && ['extraction', 'structure'].includes(item.kind) && /^[1-9]\d*$/.test(String(item.fileId))) {
        cleaning[item.fileId] = item
      }
    }
    if (Object.keys(cleaning).length) tasks.cleaning = cleaning
    return tasks
  } catch { return {} }
}

function validSavedTask(item) {
  return validTaskId(item?.id) && !extractionTaskFinished(item)
}

function validTaskId(id) {
  return typeof id === 'string' && TASK_ID.test(id)
}

export function readDismissedExtractionTasks(storage) {
  try {
    const target = storage === undefined ? globalThis.localStorage : storage
    const value = JSON.parse(target?.getItem(DISMISSED_STORAGE_KEY) || '[]')
    return new Set(Array.isArray(value) ? value.filter(validTaskId).slice(-MAX_DISMISSED_TASKS) : [])
  } catch { return new Set() }
}

export function rememberDismissedExtractionTask(id, storage) {
  if (!validTaskId(id)) return
  try {
    const target = storage === undefined ? globalThis.localStorage : storage
    const dismissed = readDismissedExtractionTasks(target)
    dismissed.delete(id)
    dismissed.add(id)
    target?.setItem(DISMISSED_STORAGE_KEY, JSON.stringify([...dismissed].slice(-MAX_DISMISSED_TASKS)))
  } catch { /* A denied storage write does not affect dismissal in the current view. */ }
}

export function rememberExtractionTask(kind, job, storage = globalThis.localStorage) {
  try {
    const tasks = readExtractionTasks(storage)
    const item = job && { id: String(job.id), fileId: job.fileId, status: job.status }
    if (kind === 'extraction' || kind === 'structure') {
      const cleaning = tasks.cleaning || {}
      if (validSavedTask(item) && /^[1-9]\d*$/.test(String(item.fileId))) cleaning[item.fileId] = { ...item, kind }
      else if (item) {
        for (const [id, saved] of Object.entries(cleaning)) {
          if (saved.id === item.id && saved.kind === kind) delete cleaning[id]
        }
      }
      if (Object.keys(cleaning).length) tasks.cleaning = cleaning
      else delete tasks.cleaning
    } else if (kind === 'media' && item) {
      const active = tasks.mediaByFile || {}
      if (validSavedTask(item) && /^[1-9]\d*$/.test(String(item.fileId))) active[item.fileId] = item
      else for (const [id, saved] of Object.entries(active)) if (saved.id === item.id) delete active[id]
      if (Object.keys(active).length) {
        tasks.mediaByFile = active
        tasks.media = validSavedTask(item) ? item : Object.values(active)[0]
      } else {
        delete tasks.mediaByFile
        delete tasks.media
      }
    } else if (validSavedTask(item)) tasks[kind] = item
    else delete tasks[kind]
    storage?.setItem(STORAGE_KEY, JSON.stringify(tasks))
  } catch { /* Polling still works when browser storage is unavailable. */ }
}
