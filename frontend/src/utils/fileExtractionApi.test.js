import test from 'node:test'
import assert from 'node:assert/strict'
import request, { fileApi } from '../api/index.js'

test('formula crop keeps the completeness status and optional preview revision on the pinned endpoint', async () => {
  const adapter = request.defaults.adapter
  const blob = new Blob(['synthetic formula crop'], { type: 'image/png' })
  const signal = new AbortController().signal
  let headers = { 'x-learnhub-formula-crop': 'possible-clipping' }
  request.defaults.adapter = async config => {
    assert.equal(config.url, '/files/41/extraction-block-image?page=2')
    assert.equal(config.responseType, 'blob')
    assert.equal(config.signal, signal)
    return { data: blob, status: 200, statusText: '', headers, config }
  }
  try {
    assert.deepEqual(await fileApi.formulaCrop('/api/files/41/extraction-block-image?page=2', signal),
      { blob, status: 'possible-clipping' })
    const revision = 'd'.repeat(64)
    headers = { 'x-learnhub-formula-crop': 'complete', 'x-learnhub-crop-revision': revision }
    assert.deepEqual(await fileApi.formulaCrop('/api/files/41/extraction-block-image?page=2', signal),
      { blob, status: 'complete', revision })
  } finally { request.defaults.adapter = adapter }
})

test('extraction read APIs preserve their contracts and uploads wait for OCR without retrying', async () => {
  const adapter = request.defaults.adapter
  const calls = []
  request.defaults.adapter = async config => {
    calls.push(config)
    return { data: { code: 200, data: { synthetic: true } }, status: 200, statusText: '', headers: {}, config }
  }
  try {
    await fileApi.extraction(41)
    await fileApi.extractionCaps()
    await fileApi.sourceLocations(41, '合成正文')
    await fileApi.upload(new Blob(['synthetic document']), null, null)
    assert.deepEqual(calls.slice(0, 3).map(call => [call.url, call.method]), [
      ['/files/41/extraction', 'get'], ['/files/document-extraction/capabilities', 'get'], ['/files/41/source-locations', 'post'],
    ])
    assert.deepEqual(JSON.parse(calls[2].data), { text: '合成正文' })
    assert.ok(calls.slice(0, 3).every(call => call.silentError))
    assert.equal(calls[3].url, '/files/upload')
    assert.equal(calls[3].timeout, 0)
    assert.equal(calls.length, 4)
    const pageImage = new URL(fileApi.extractionPageImageUrl(41, 2, 'a'.repeat(64)), 'http://synthetic.local')
    assert.equal(pageImage.searchParams.get('page'), '2')
    assert.equal(pageImage.searchParams.get('sourceRevision'), 'a'.repeat(64))
    const blockImage = new URL(fileApi.extractionBlockImageUrl(41, {
      page: 2, blockId: 'formula + 1', sourceRevision: 'a'.repeat(64), version: 'published',
    }), 'http://synthetic.local')
    assert.equal(blockImage.pathname, '/api/files/41/extraction-block-image')
    assert.deepEqual(Object.fromEntries(blockImage.searchParams), {
      page: '2', blockId: 'formula + 1', sourceRevision: 'a'.repeat(64), version: 'published',
    })
    assert.equal(new URL(fileApi.extractionBlockImageUrl(41, { page: 2, blockId: 'paragraph', exact: true }), 'http://synthetic.local')
      .searchParams.get('exact'), 'true')
    await fileApi.markdown(41)
    await fileApi.downloadMarkdown(41)
    await fileApi.downloadMarkdown(41, true)
    await fileApi.processMedia(41, true)
    await fileApi.mediaJob('media-1')
    await fileApi.migrateMarkdown({ method: 'vision', fileIds: [41, 42] })
    await fileApi.markdownMigration('migration-1')
    assert.deepEqual(calls.slice(4).map(call => call.url), ['/files/41/markdown', '/files/41/markdown/download', '/files/41/markdown/bundle', '/files/41/process-media', '/files/media-jobs/media-1', '/files/markdown-migrations', '/files/markdown-migrations/migration-1'])
    assert.equal(calls[5].responseType, 'blob')
    assert.deepEqual(JSON.parse(calls[7].data), { force: true })
    assert.deepEqual(JSON.parse(calls[9].data), { force: false, processMedia: true, method: 'vision', fileIds: [41, 42] })
    await fileApi.processStructure(41, { resume: true })
    await fileApi.structureJob('structure-1')
    await fileApi.confirmStructureFormula(41, { blockId: 'formula-1', sourceRevision: 'a'.repeat(64), expectedLatex: 'x', latex: 'y' })
    assert.deepEqual(calls.slice(11).map(call => [call.url, call.method]), [
      ['/files/41/process-structure', 'post'], ['/files/structure-jobs/structure-1', 'get'], ['/files/41/confirm-structure-formula', 'post'],
    ])
    assert.deepEqual(JSON.parse(calls[13].data), { blockId: 'formula-1', sourceRevision: 'a'.repeat(64), expectedLatex: 'x', latex: 'y' })
    assert.ok(calls.slice(11).every(call => call.silentError))
    assert.deepEqual(JSON.parse(calls[11].data), { resume: true })
    await fileApi.startExtraction(41, { resume: true })
    await fileApi.extractionJob('body-1')
    assert.deepEqual(calls.slice(14).map(call => [call.url, call.method]), [
      ['/files/41/extraction-jobs', 'post'], ['/files/extraction-jobs/body-1', 'get'],
    ])
    assert.deepEqual(JSON.parse(calls[14].data), { resume: true })
    await fileApi.startExtraction(41, { method: 'vision', force: true })
    assert.deepEqual(JSON.parse(calls[16].data), { resume: false, force: true, method: 'vision' })
    await fileApi.startExtraction(41, { method: 'deepseek_ocr', resume: true })
    assert.deepEqual(JSON.parse(calls[17].data), { resume: true, method: 'deepseek_ocr' })
    await fileApi.pauseExtractionJob('body 1', 'extraction')
    await fileApi.resumeExtractionJob('body 1', 'extraction')
    await fileApi.pauseExtractionJob('high 1', 'structure')
    await fileApi.resumeExtractionJob('high 1', 'structure')
    await fileApi.activeCleaningJobs()
    assert.deepEqual(calls.slice(18).map(call => [call.url, call.method]), [
      ['/files/extraction-jobs/body%201/pause', 'post'], ['/files/extraction-jobs/body%201/resume', 'post'],
      ['/files/structure-jobs/high%201/pause', 'post'], ['/files/structure-jobs/high%201/resume', 'post'],
      ['/files/active-cleaning-jobs', 'get'],
    ])
    await fileApi.processMedia(41, false, true)
    assert.equal(calls.at(-1).url, '/files/41/process-media')
    assert.deepEqual(JSON.parse(calls.at(-1).data), { force: false, localScan: true })
  } finally { request.defaults.adapter = adapter }
})

test('Markdown version reads and exports remain pinned while publication is a separate explicit write', async () => {
  const adapter = request.defaults.adapter
  const calls = []
  request.defaults.adapter = async config => {
    calls.push(config)
    return { data: { code: 200, data: {} }, status: 200, statusText: '', headers: {}, config }
  }
  try {
    await fileApi.markdown(41)
    const signal = new AbortController().signal
    await fileApi.markdown(41, 'published', signal)
    const revision = { version: 'candidate', sourceRevision: 'a'.repeat(64), artifactRevision: 'b'.repeat(64) }
    await fileApi.downloadMarkdown(41, false, revision)
    await fileApi.downloadMarkdown(41, true, revision)
    assert.deepEqual(calls.map(call => call.method), ['get', 'get', 'get', 'get'])
    assert.deepEqual(calls[0].params, { version: 'latest', reader: true })
    assert.deepEqual(calls[1].params, { version: 'published', reader: true })
    assert.equal(calls[1].signal, signal)
    assert.equal(calls[1].timeout, 120000)
    assert.deepEqual(calls[2].params, revision)
    assert.deepEqual(calls[3].params, revision)
    await fileApi.publishScan(41, revision)
    assert.equal(calls[4].url, '/files/41/publish-scan')
    assert.equal(calls[4].method, 'post')
    assert.deepEqual(JSON.parse(calls[4].data), { sourceRevision: revision.sourceRevision, artifactRevision: revision.artifactRevision })
  } finally { request.defaults.adapter = adapter }
})

test('single-block recognition requests a preview with the chosen method and artifact version', async () => {
  const adapter = request.defaults.adapter
  const calls = []
  const preview = { content: '合成识别结果', contentType: 'text', method: 'ocr' }
  request.defaults.adapter = async config => {
    calls.push(config)
    return { data: { code: 200, data: preview }, status: 200, statusText: '', headers: {}, config }
  }
  try {
    const data = { page: 2, blockId: 'block + 1', sourceRevision: 'a'.repeat(64), artifactRevision: 'b'.repeat(64),
      version: 'candidate', method: 'ocr' }
    assert.deepEqual(await fileApi.recognizeExtractionBlock('file 1', data), preview)
    assert.equal(calls.length, 1)
    assert.equal(calls[0].url, '/files/file%201/recognize-extraction-block')
    assert.equal(calls[0].method, 'post')
    assert.deepEqual(JSON.parse(calls[0].data), data)
    assert.equal(calls[0].silentError, true)
    assert.equal(calls[0].timeout, 300000)
  } finally { request.defaults.adapter = adapter }
})

test('cloud formula review starts the background task with only the pinned report revision', async () => {
  const adapter = request.defaults.adapter
  const calls = []
  const job = { id: 'synthetic-job', method: 'cloud_formula_review', status: 'queued' }
  request.defaults.adapter = async config => {
    calls.push(config)
    return { data: { code: 200, data: job }, status: 200, statusText: '', headers: {}, config }
  }
  try {
    const data = { sourceRevision: 'a'.repeat(64), artifactRevision: 'b'.repeat(64), version: 'candidate' }
    assert.deepEqual(await fileApi.startCloudFormulaReviewJob('file 1', data), job)
    assert.equal(calls.length, 1)
    assert.equal(calls[0].url, '/files/file%201/block-recognition-jobs/cloud-formula-review')
    assert.equal(calls[0].method, 'post')
    assert.deepEqual(JSON.parse(calls[0].data), data)
    assert.equal(calls[0].silentError, true)
  } finally { request.defaults.adapter = adapter }
})
