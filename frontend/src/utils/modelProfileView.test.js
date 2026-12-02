import test from 'node:test'
import assert from 'node:assert/strict'
import { canRemoveProfile, chatProfiles, chatProfileSelection, createModelDiscoveryLoader, discoveredModelSelection,
  embeddingProfileSpaceChanged, paramProfileSelection, preferredDiscoveredModels, profilePurpose, profileSaveBody,
  profileTargetsForTask, routingTargetLabel } from './modelProfileView.js'

const profiles = [
  { id: 'old', name: '旧档案', model: 'chat-old' },
  { id: 'chat', purpose: 'chat', name: '对话档案', model: 'chat-new' },
  { id: 'embed', purpose: 'embedding', name: '嵌入档案', model: 'custom-vector' },
]

test('legacy profiles remain chat while parameters and sessions exclude embedding profiles', () => {
  assert.equal(profilePurpose(profiles[0]), 'chat')
  assert.deepEqual(chatProfiles(profiles).map(p => p.id), ['old', 'chat'])
  assert.equal(paramProfileSelection(profiles, 'embed', 'chat'), 'chat')
  assert.equal(paramProfileSelection([profiles[2]], 'embed', 'embed'), '')
  assert.equal(chatProfileSelection(profiles, 'embed'), '')
  assert.equal(chatProfileSelection(profiles, 'old'), 'old')
  assert.equal(canRemoveProfile(profiles[2], [profiles[2]]), true)
  assert.equal(canRemoveProfile(profiles[0], [profiles[0], profiles[2]]), false)
})

test('routing uses per-row choices without leaking chat profiles into embeddings or the reverse', () => {
  const embed = { task: 'embed', targets: [{ id: 'disabled', label: '未配置', purpose: 'embedding' }, { id: 'legacy', label: '旧配置', model: 'old-vector', purpose: 'embedding' }, ...profiles] }
  assert.deepEqual(profileTargetsForTask(embed, profiles).map(p => p.id), ['disabled', 'legacy', 'embed'])
  assert.deepEqual(profileTargetsForTask({ task: 'chat', targets: embed.targets }, profiles).map(p => p.id), ['old', 'chat'])
  assert.deepEqual(profileTargetsForTask({ task: 'embed' }, profiles).map(p => p.id), ['disabled', 'legacy', 'embed'])
  assert.deepEqual(profileTargetsForTask({ task: 'chat', targets: [] }, profiles), [])
  assert.equal(routingTargetLabel({ label: '未配置', model: '' }), '未配置')
})

test('OCR routes show unconfigured and only saved profiles of their own service protocol', () => {
  const ocrProfiles = [
    { id: 'text', purpose: 'ocr', provider: 'tesseract', name: '合成文字 OCR' },
    { id: 'structure', purpose: 'ocr', provider: 'ppstructure', name: '合成版面 OCR' },
    { id: 'cloud', purpose: 'ocr', provider: 'deepseek_ocr', name: '合成云端 OCR' },
  ]
  const supplied = [
    { id: 'disabled', label: '旧状态', purpose: 'ocr' },
    { id: 'builtin', label: '沿用部署配置', purpose: 'ocr', provider: 'deepseek_ocr' },
    { id: 'legacy', label: '旧密钥', purpose: 'ocr', provider: 'deepseek_ocr' },
    { id: 'untyped', purpose: 'ocr' },
    ...ocrProfiles,
    ...profiles,
  ]
  for (const [task, profileId] of [['ocr_text', 'text'], ['ocr_structure', 'structure'], ['ocr_cloud', 'cloud']]) {
    const row = { task }
    assert.deepEqual(profileTargetsForTask(row, []).map(target => target.id), ['disabled'])
    assert.deepEqual(profileTargetsForTask(row, ocrProfiles).map(target => target.id), ['disabled', profileId])
    const explicit = profileTargetsForTask({ ...row, targets: supplied }, ocrProfiles)
    assert.deepEqual(explicit.map(target => target.id), ['disabled', profileId])
    assert.equal(explicit[0].label, '未配置')
  }
})

test('OCR noise review lists eligible saved profiles and marks cloud services', () => {
  const row = { task: 'decorative', targets: [
    { id: 'disabled', label: '未配置', local: false },
    { id: 'builtin', label: '沿用部署配置', purpose: 'chat', local: true },
    { id: 'legacy', label: '旧配置', purpose: 'chat', local: true },
    { id: 'vision', label: '合成本地视觉档案', model: 'local-vision', purpose: 'chat', local: true },
    { id: 'cloud', name: '合成云端视觉档案', model: 'cloud-vision', purpose: 'chat', local: false },
    { id: 'ocr', purpose: 'ocr', local: true },
  ] }
  const choices = profileTargetsForTask(row, profiles)
  assert.deepEqual(choices.map(p => p.id), ['disabled', 'vision', 'cloud'])
  assert.deepEqual(choices.map(target => routingTargetLabel(target, row)),
    ['未配置', '合成本地视觉档案（local-vision）', '云端 · 合成云端视觉档案（cloud-vision）'])
  assert.equal(routingTargetLabel(choices[2], { task: 'document_vision' }), '合成云端视觉档案（cloud-vision）')
  assert.deepEqual(profileTargetsForTask({ task: 'decorative' }, profiles), [])
})

test('image-task choices come from the backend and retain the formula inheritance choice', () => {
  const localVision = { id: 'local', purpose: 'chat', name: '合成本地视觉档案', local: true }
  const cloudVision = { id: 'cloud', purpose: 'chat', name: '合成云端视觉档案', local: false }
  const row = {
    task: 'document_vision', requiresImages: true,
    targets: [{ id: 'follow_formula', label: '跟随公式原图识别' }, { id: 'disabled', label: '未配置' }, localVision, cloudVision, profiles[2]],
  }
  assert.deepEqual(profileTargetsForTask(row, profiles).map(target => target.id), ['follow_formula', 'disabled', 'local', 'cloud'])
  assert.deepEqual(profileTargetsForTask({ task: 'formula', requiresImages: true }, profiles), [])
})

test('discovery prioritizes the requested purpose without deleting unknown service model names', () => {
  const models = [{ id: 'custom-unknown' }, { id: 'vector', embedding: true }, { id: 'chat', embedding: false }]
  assert.deepEqual(preferredDiscoveredModels(models, 'embedding').map(m => m.id), ['vector', 'custom-unknown', 'chat'])
  assert.deepEqual(preferredDiscoveredModels(models, 'chat').map(m => m.id), ['custom-unknown', 'chat', 'vector'])
  assert.equal(discoveredModelSelection(models, 'embedding'), 'vector')
  assert.equal(discoveredModelSelection([{ id: 'unknown' }], 'embedding'), '')
  assert.equal(discoveredModelSelection(models, 'embedding', ' my-endpoint '), 'my-endpoint')
  assert.deepEqual(models.map(m => m.id), ['custom-unknown', 'vector', 'chat'])
})

test('embedding saves preserve masked keys and only service/model changes invalidate the assigned space', () => {
  const previous = { id: 'embed', purpose: 'embedding', provider: 'custom', baseUrl: 'https://example.invalid/v1', model: 'vector' }
  const editor = { ...previous, name: ' 向量 ', apiKey: '', note: ' 本地备注 ' }
  assert.deepEqual(profileSaveBody(editor), { name: '向量', purpose: 'embedding', provider: 'custom', baseUrl: previous.baseUrl, model: 'vector', note: '本地备注', apiKey: '__KEEP__' })
  assert.equal(profileSaveBody({ ...editor, id: '', apiKey: '' }).apiKey, '')
  assert.equal(embeddingProfileSpaceChanged(previous, editor, 'embed'), false)
  assert.equal(embeddingProfileSpaceChanged(previous, { ...editor, model: 'new-vector' }, 'embed'), true)
  assert.equal(embeddingProfileSpaceChanged(previous, { ...editor, model: 'new-vector' }, 'other'), false)
})

test('chat profile saves preserve an unmarked legacy capability and store explicit image support', () => {
  const editor = { id: 'old-chat', name: '合成档案', purpose: 'chat', provider: 'custom', baseUrl: 'http://localhost:8080/v1',
    model: 'custom-model', apiKey: '', supportsImages: null }
  assert.equal('supportsImages' in profileSaveBody(editor), false)
  assert.equal(profileSaveBody({ ...editor, id: '' }).supportsImages, false)
  assert.equal(profileSaveBody({ ...editor, supportsImages: true }).supportsImages, true)
  assert.equal(profileSaveBody({ ...editor, supportsImages: false }).supportsImages, false)
  assert.equal('supportsImages' in profileSaveBody({ ...editor, supportsImages: true, purpose: 'ocr' }), false)
})

test('JSON continuation is saved only as a capability of an image-enabled chat profile', () => {
  const editor = { id: 'vision', name: '合成档案', purpose: 'chat', provider: 'custom', baseUrl: 'http://localhost:8080/v1',
    model: 'custom-model', apiKey: '', supportsImages: true, jsonPrefill: null }
  assert.equal('jsonPrefill' in profileSaveBody(editor), false)
  assert.equal(profileSaveBody({ ...editor, id: '' }).jsonPrefill, false)
  assert.equal(profileSaveBody({ ...editor, jsonPrefill: true }).jsonPrefill, true)
  assert.equal(profileSaveBody({ ...editor, jsonPrefill: false }).jsonPrefill, false)
  assert.equal('jsonPrefill' in profileSaveBody({ ...editor, supportsImages: false, jsonPrefill: true }), false)
  assert.equal('jsonPrefill' in profileSaveBody({ ...editor, purpose: 'ocr', jsonPrefill: true }), false)
})

function deferred() { let resolve, reject; const promise = new Promise((ok, fail) => { resolve = ok; reject = fail }); return { promise, resolve, reject } }

test('a response from an old profile cannot overwrite the new endpoint model list or suggest its address', async () => {
  const calls = [], states = [], results = []
  const loader = createModelDiscoveryLoader({ load: input => { const d = deferred(); calls.push({ ...d, input }); return d.promise }, onState: value => states.push(value), onResult: result => results.push(result) })
  const first = loader.request({ profileId: 'A', baseUrl: 'https://a.invalid/v1', purpose: 'chat' })
  loader.reset()
  const second = loader.request({ profileId: 'B', baseUrl: 'https://b.invalid/v1', purpose: 'embedding' })
  calls[1].resolve({ ok: true, models: [{ id: 'B-vector', embedding: true }] }); await second
  const latest = structuredClone(states.at(-1))
  calls[0].resolve({ ok: true, suggestedBaseUrl: 'https://a.invalid/fixed', models: [{ id: 'A-chat' }] }); await first
  assert.deepEqual(states.at(-1), latest)
  assert.equal(results.length, 1)
  assert.equal(results[0].models[0].id, 'B-vector')
})

test('purpose/key/address reset and disposal suppress old failures and late model discovery', async () => {
  const d = deferred(), states = [], results = []
  const loader = createModelDiscoveryLoader({ load: () => d.promise, onState: value => states.push(value), onResult: value => results.push(value) })
  const request = loader.request({ baseUrl: 'https://example.invalid', purpose: 'chat' }); loader.reset()
  d.reject(new Error('old endpoint failed')); await request
  assert.equal(states.at(-1).ok, null)
  assert.equal(states.at(-1).message, '')
  loader.dispose(); await loader.request({ purpose: 'embedding' })
  assert.equal(results.length, 0)
})
