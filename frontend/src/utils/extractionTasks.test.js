import test from 'node:test'
import assert from 'node:assert/strict'
import { createExtractionTaskMonitor, extractionPageProgress, extractionTaskFinished, extractionTaskLabel, extractionTaskPauseAction, extractionTasksFromRoute, pendingScanCoverage, readDismissedExtractionTasks, readExtractionTasks, rememberDismissedExtractionTask, rememberExtractionTask } from './extractionTasks.js'

function deferred() { let resolve, reject; const promise = new Promise((ok, fail) => { resolve = ok; reject = fail }); return { promise, resolve, reject } }
async function flush() { for (let n = 0; n < 10; n++) await Promise.resolve() }
function harness() {
  const requests = [], states = [], finished = [], paused = [], errors = [], scheduled = []
  const monitor = createExtractionTaskMonitor({
    load(id) { const request = { id, ...deferred() }; requests.push(request); return request.promise },
    onState: value => states.push(value), onFinished: value => finished.push(value), onPaused: value => paused.push(value), onError: error => errors.push(error.message),
    schedule: callback => { scheduled.push(callback); return callback },
    unschedule: callback => { const index = scheduled.indexOf(callback); if (index >= 0) scheduled.splice(index, 1) },
  })
  return { monitor, requests, states, finished, paused, errors, scheduled }
}

test('queued jobs poll until partial, retain source identity and never claim complete success', async () => {
  const h = harness()
  const watching = h.monitor.watch({ id: 'media-1', status: 'queued', fileId: '41' })
  h.requests[0].resolve({ id: 'media-1', status: 'running', done: 0, total: 2 })
  await watching
  assert.equal(h.scheduled.length, 1)
  h.scheduled.shift()()
  h.requests[1].resolve({ id: 'media-1', status: 'partial', done: 2, total: 2, failed: 1 })
  await flush()
  assert.equal(h.finished.length, 1)
  assert.equal(h.finished[0].fileId, '41')
  assert.match(extractionTaskLabel(h.finished[0]), /部分完成.*待处理/)
  assert.equal(h.scheduled.length, 0)
  h.monitor.dispose()
})

test('late job responses and disposal cannot replace current progress or cancel a server task', async () => {
  const h = harness()
  const old = h.monitor.watch({ id: 'old', status: 'queued' })
  const current = h.monitor.watch({ id: 'current', status: 'queued' })
  h.requests[1].resolve({ status: 'completed' })
  await current
  h.requests[0].resolve({ status: 'failed' })
  await old
  assert.equal(h.states.at(-1).id, 'current')
  const late = h.monitor.watch({ id: 'background', status: 'queued' })
  h.monitor.dispose()
  h.requests[2].resolve({ status: 'completed' })
  await late
  assert.deepEqual(h.finished.map(job => job.id), ['current'])
})

test('status failures pause polling and can be retried without creating another job', async () => {
  const h = harness()
  const job = { id: 'migration-1', status: 'running' }
  const first = h.monitor.watch(job)
  h.requests[0].reject(new Error('合成暂时离线'))
  await first
  assert.deepEqual(h.errors, ['合成暂时离线'])
  assert.equal(h.scheduled.length, 0)
  const retry = h.monitor.watch(job)
  h.requests[1].resolve({ status: 'completed' })
  await retry
  assert.deepEqual(h.requests.map(request => request.id), ['migration-1', 'migration-1'])
  assert.equal(h.finished.length, 1)
  h.monitor.dispose()
})

test('only unfinished identifiers persist for later route visits; terminal jobs clear their own entry', () => {
  const values = new Map(), storage = { getItem: key => values.get(key), setItem: (key, value) => values.set(key, value) }
  rememberExtractionTask('media', { id: 'media-1', fileId: '41', status: 'running' }, storage)
  rememberExtractionTask('migration', { id: 'migration-1', status: 'queued' }, storage)
  rememberExtractionTask('structure', { id: 'structure-1', fileId: '41', status: 'queued' }, storage)
  assert.equal(readExtractionTasks(storage).media.fileId, '41')
  rememberExtractionTask('media', { id: 'media-1', status: 'partial' }, storage)
  assert.deepEqual(Object.keys(readExtractionTasks(storage)), ['migration', 'cleaning'])
  assert.equal(readExtractionTasks(storage).cleaning[41].fileId, '41')
  rememberExtractionTask('extraction', { id: 'body-1', fileId: '91', status: 'running' }, storage)
  rememberExtractionTask('structure', { id: 'structure-1', status: 'completed' }, storage)
  assert.deepEqual(readExtractionTasks(storage).cleaning[91], { id: 'body-1', fileId: '91', status: 'running', kind: 'extraction' })
  rememberExtractionTask('extraction', { id: 'body-1', status: 'partial' }, storage)
  assert.deepEqual(Object.keys(readExtractionTasks(storage)), ['migration'])
  assert.deepEqual(readExtractionTasks({ getItem() { throw new Error('storage unavailable') } }), {})
})

test('dismissed extraction notices persist by task ID independently of ongoing tasks', () => {
  const values = new Map()
  const storage = { getItem: key => values.get(key), setItem: (key, value) => values.set(key, value) }
  const running = { id: 'new-scan', fileId: '41', kind: 'extraction', status: 'running' }
  rememberExtractionTask(running.kind, running, storage)
  rememberDismissedExtractionTask('old-scan', storage)
  rememberDismissedExtractionTask('../invalid', storage)
  assert.deepEqual(readDismissedExtractionTasks(storage), new Set(['old-scan']))
  assert.deepEqual(readExtractionTasks(storage).cleaning[41], running)
})

test('finishing one book retains the saved media task for another book', () => {
  const values = new Map()
  const storage = { getItem: key => values.get(key), setItem: (key, value) => values.set(key, value) }
  const a = { id: 'book-a', fileId: '41', status: 'running' }
  const b = { id: 'book-b', fileId: '42', status: 'queued' }
  rememberExtractionTask('media', a, storage)
  rememberExtractionTask('media', b, storage)
  assert.deepEqual(readExtractionTasks(storage).mediaByFile, { 41: a, 42: b })
  rememberExtractionTask('media', { ...b, status: 'completed' }, storage)
  assert.deepEqual(readExtractionTasks(storage).mediaByFile, { 41: a })
  assert.deepEqual(readExtractionTasks(storage).media, a)
})

test('dismissal preferences keep recent entries and tolerate unavailable or invalid storage', () => {
  let saved = '{invalid json'
  const storage = { getItem: () => saved, setItem: (_key, value) => { saved = value } }
  assert.deepEqual(readDismissedExtractionTasks(storage), new Set())
  for (let n = 0; n < 101; n++) rememberDismissedExtractionTask(`scan-${n}`, storage)
  const dismissed = readDismissedExtractionTasks(storage)
  assert.equal(dismissed.size, 100)
  assert.equal(dismissed.has('scan-0'), false)
  assert.equal(dismissed.has('scan-100'), true)

  const blocked = { getItem() { throw new Error('blocked') }, setItem() { throw new Error('blocked') } }
  assert.deepEqual(readDismissedExtractionTasks(blocked), new Set())
  assert.doesNotThrow(() => rememberDismissedExtractionTask('scan', blocked))
})

test('pause commands follow server capabilities and a paused checkpoint remains resumable after reload', () => {
  const running = { id: 'body-1', fileId: '41', status: 'running', pausable: true, canPause: true, canResume: false }
  const pausing = { ...running, status: 'pausing', canPause: false }
  const paused = { ...pausing, status: 'paused', canResume: true }
  assert.equal(extractionTaskPauseAction(running), 'pause')
  assert.equal(extractionTaskPauseAction(pausing), null)
  assert.equal(extractionTaskPauseAction(paused), 'resume')
  assert.equal(extractionTaskPauseAction({ ...running, pausable: false }), null)
  assert.equal(extractionTaskPauseAction({ ...running, canPause: false }), null)
  assert.equal(extractionTaskFinished(paused), false)
  assert.equal(extractionTaskLabel(pausing), '正在暂停')
  assert.equal(extractionTaskLabel(paused), '已暂停')
  const cancelled = { ...paused, status: 'cancelled', canResume: false }
  assert.equal(extractionTaskFinished(cancelled), true)
  assert.equal(extractionTaskPauseAction(cancelled), null)
  assert.equal(extractionTaskLabel(cancelled), '已取消')

  const values = new Map(), storage = { getItem: key => values.get(key), setItem: (key, value) => values.set(key, value) }
  rememberExtractionTask('extraction', paused, storage)
  assert.deepEqual(readExtractionTasks(storage).cleaning[41], { id: 'body-1', fileId: '41', status: 'paused', kind: 'extraction' })
})

test('keeping two cleaning checkpoints migrates the legacy single job and finishes only its own file', () => {
  const values = new Map([['learnhub-document-tasks-v1', JSON.stringify({ extraction: { id: 'legacy', fileId: '41', status: 'paused' } })]])
  const storage = { getItem: key => values.get(key), setItem: (key, value) => values.set(key, value) }
  const cloud = { id: 'deepseek', fileId: 42, status: 'running' }
  rememberExtractionTask('extraction', cloud, storage)
  assert.deepEqual(Object.keys(readExtractionTasks(storage).cleaning), ['41', '42'])
  rememberExtractionTask('extraction', { ...cloud, status: 'completed' }, storage)
  assert.deepEqual(readExtractionTasks(storage).cleaning, { 41: { id: 'legacy', fileId: '41', status: 'paused', kind: 'extraction' } })
})

test('polling waits for a saved checkpoint, checks paused task on reload once, then resumes the same job', async () => {
  const h = harness()
  const job = { id: 'body-1', status: 'pausing', fileId: '41' }
  const watching = h.monitor.watch(job)
  h.requests[0].resolve({ status: 'pausing' })
  await watching
  assert.equal(h.scheduled.length, 1)
  h.scheduled.shift()()
  const checkpoint = { status: 'paused', pageProgress: { stage: 'extracting', currentPage: 12, completedPages: 11, totalPages: 24 } }
  h.requests[1].resolve(checkpoint)
  await flush()
  assert.equal(h.scheduled.length, 0)
  assert.equal(h.finished.length, 0)
  assert.deepEqual(extractionPageProgress(h.paused[0]), { pages: '可用 11 / 24 页', detail: '进度已保存', percentage: 45 })

  const restored = h.monitor.watch({ ...job, status: 'paused' })
  h.requests[2].resolve(checkpoint)
  await restored
  assert.equal(h.scheduled.length, 0)
  assert.equal(h.paused.length, 2)

  const resumed = h.monitor.watch({ ...job, status: 'queued' })
  h.requests[3].resolve({ status: 'running' })
  await resumed
  assert.equal(h.scheduled.length, 1)
  assert.ok(h.requests.every(request => request.id === 'body-1'))
  h.monitor.dispose()
})

test('page progress uses accepted page coverage and waits for a trustworthy total', () => {
  assert.deepEqual(extractionPageProgress({ status: 'queued', total: 1, done: 0 }), { pages: '', detail: '', percentage: null })
  assert.deepEqual(extractionPageProgress({ status: 'running', pageProgress: { stage: 'extracting', totalPages: 431, completedPages: 430, currentPage: 9 } }), {
    pages: '可用 430 / 431 页', detail: '识别正文 · 正在处理原文第 9 页', percentage: 99,
  })
  assert.deepEqual(extractionPageProgress({ status: 'running', stage: '更新分块与索引', pageProgress: { stage: 'saving', totalPages: 5, completedPages: 5 } }), {
    pages: '可用 5 / 5 页', detail: '更新分块与索引', percentage: 100,
  })
  assert.deepEqual(extractionPageProgress({ status: 'running', scanMode: true, pageProgress: { stage: 'repairing', totalPages: 431, completedPages: 422 } }), {
    pages: '扫描通过 422 / 431 页', detail: 'DeepSeek OCR 正在分区补扫', percentage: 97,
  })
})

test('scan progress describes the candidate without claiming it is published coverage', () => {
  const job = {
    status: 'running', scanMode: true, pendingUpgrade: true,
    pageProgress: { stage: 'extracting', currentPage: 21, completedPages: 20, totalPages: 431 },
    extractionCoverage: { completedPages: 431, totalPages: 431 },
  }
  assert.deepEqual(extractionPageProgress(job), {
    pages: '扫描通过 20 / 431 页', detail: '逐页扫描 · 正在处理原文第 21 页 · 新结果待发布，原有正文仍可用', percentage: 4,
  })
  const staged = { pendingUpgrade: true, scanProgress: { completedPages: 20, report: { totalPages: 431, processedPages: 21, partial: true } } }
  assert.equal(pendingScanCoverage(staged).completedPages, 20)
  assert.equal(extractionPageProgress({ ...staged, status: 'partial' }).percentage, 4)
  assert.equal(extractionTaskLabel({ ...staged, status: 'partial', scanProgress: { ...staged.scanProgress, completedPages: 431 } }), '扫描完成，待审核发布')
  assert.equal(pendingScanCoverage({ ...staged, pendingUpgrade: false }), null)
  assert.equal(extractionPageProgress({ scanMode: true, status: 'running', pageProgress: { completedPages: 20 } }).percentage, null)
})

test('DeepSeek fallback shows the original page and keeps the accepted coverage', () => {
  const job = {
    status: 'running', scanMode: true, pendingUpgrade: true,
    pageProgress: { stage: 'fallback', currentPage: 427, completedPages: 422, totalPages: 431 },
  }
  assert.deepEqual(extractionPageProgress(job), {
    pages: '扫描通过 422 / 431 页',
    detail: '正在用多模态模型补读 · 正在处理原文第 427 页 · 新结果待发布，原有正文仍可用',
    percentage: 97,
  })
  assert.equal(extractionPageProgress({ ...job, stage: '正在用多模态模型补读原文第 427 页' }).detail,
    '正在用多模态模型补读原文第 427 页 · 新结果待发布，原有正文仍可用')
})

test('task links accept UUIDs and bind media only to an exact positive read id', () => {
  const id = '11111111-1111-4111-8111-111111111111'
  assert.deepEqual(extractionTasksFromRoute({ read: '41', mediaJob: id }), { media: { id, fileId: '41', status: 'queued' } })
  assert.deepEqual(extractionTasksFromRoute({ migrationJob: id.toUpperCase() }), { migration: { id, status: 'queued' } })
  assert.deepEqual(extractionTasksFromRoute({ read: '41', extractionJob: id }), { extraction: { id, fileId: '41', status: 'queued' } })
  for (const read of [undefined, '', '0', '-1', '1?read=2', ['41']]) assert.deepEqual(extractionTasksFromRoute({ read, mediaJob: id }), {})
  for (const mediaJob of [undefined, 'not-a-uuid', '../job', [id]]) assert.deepEqual(extractionTasksFromRoute({ read: '41', mediaJob }), {})
})

test('stopping a route watch ignores its pending result and still permits another existing job', async () => {
  const h = harness()
  const pending = h.monitor.watch({ id: 'old-route', status: 'queued' })
  h.monitor.stop()
  h.requests[0].resolve({ status: 'completed' })
  await pending
  assert.deepEqual(h.finished, [])
  const next = h.monitor.watch({ id: 'new-route', status: 'queued' })
  h.requests[1].resolve({ status: 'completed' })
  await next
  assert.deepEqual(h.finished.map(job => job.id), ['new-route'])
  h.monitor.dispose()
})
