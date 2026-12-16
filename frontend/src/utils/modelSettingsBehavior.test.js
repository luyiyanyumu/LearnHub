import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as icons from '@element-plus/icons-vue'
import * as vue from 'vue'
import { renderToString } from 'vue/server-renderer'
import * as profileView from './modelProfileView.js'
import * as theme from '../composables/useTheme.js'
import * as agentLauncher from '../composables/useAgentLauncher.js'
import * as noteSelectionToolbar from '../composables/useNoteSelectionToolbar.js'
import { extractPromptFromMd } from './promptFromMd.js'
import { maintenanceUpdateHint } from './knowledgeIndexView.js'

// Run the real Settings setup with mock APIs. No DOM, user database or model service is used.
const source = readFileSync(new URL('../components/SettingsDialog.vue', import.meta.url), 'utf8')
const compiled = compileScript(parse(source).descriptor, { id: 'settings-behavior-test' }).content
const setupSource = compiled.replace(/^import\s+([\s\S]*?)\s+from\s+['"]([^'"]+)['"]\s*;?\r?$/gm,
  (_, names, from) => `const ${names.replace(/\bas\b/g, ':')} = modules[${JSON.stringify(from)}]`)
  .replace('export default', 'return')
const componentFactory = new Function('modules', setupSource)

const ocrRoutes = [
  { task: 'ocr_text', field: 'modelForOcr_text', purpose: 'ocr', provider: 'tesseract' },
  { task: 'ocr_structure', field: 'modelForOcr_structure', purpose: 'ocr', provider: 'ppstructure' },
  { task: 'ocr_cloud', field: 'modelForOcr_cloud', purpose: 'ocr', provider: 'deepseek_ocr' },
]

function mountSettings(initialProfiles = [], maintenance = { enabled: true, pending: true, message: '后台维护已排队，等待执行' }, builtinOcrProfiles = [], sourceWorkspace = async () => ({ configured: false, available: false }), props = {}) {
  const previousWindow = globalThis.window
  globalThis.window = new EventTarget()
  const calls = [], messages = []
  let profiles = structuredClone(initialProfiles)
  let target = 'disabled'
  const ocrTargets = {}
  let visionTarget = 'follow_formula'
  let decorativeTarget = 'disabled'
  const visionRoute = { task: 'document_vision', field: 'modelForDocument_vision', requiresImages: true }
  const decorativeRoute = { task: 'decorative', field: 'modelForDecorative', requiresImages: true }
  const modelApi = {
    async profiles() { return { profiles, presets: [
      { name: '自定义', provider: 'custom' },
      { name: 'Tesseract OCR', purpose: 'ocr', provider: 'tesseract', model: 'tesseract', baseUrl: '' },
      { name: 'PP-StructureV3', purpose: 'ocr', provider: 'ppstructure', model: 'PP-StructureV3' },
      { name: 'DeepSeek OCR', purpose: 'ocr', provider: 'deepseek_ocr', model: 'rich_layout_recognition', baseUrl: 'https://ocr.example.invalid' },
    ], builtinOcrProfiles, activeId: profiles.find(p => p.active)?.id,
      routing: [{ task: 'embed', field: 'modelForEmbed', target, configured: target !== 'disabled', targets: profileView.profileTargetsForTask({ task: 'embed' }, profiles) },
        ...ocrRoutes.map(route => ({ ...route, target: ocrTargets[route.task] || 'disabled',
          targets: [{ id: 'disabled' }, ...profiles.filter(p => p.purpose === 'ocr' && p.provider === route.provider)] })),
        { ...visionRoute, target: visionTarget, targets: [{ id: 'follow_formula' }, ...profiles.filter(p => p.supportsImages === true)] },
        { ...decorativeRoute, target: decorativeTarget, targets: [{ id: 'disabled' }, ...profiles.filter(p => p.supportsImages === true)] }] } },
    async createProfile(body) { calls.push({ method: 'create', body }); profiles.push({ id: 'created', ...body }); return { id: 'created' } },
    async updateProfile(id, body) { calls.push({ method: 'update', id, body }); profiles = profiles.map(p => p.id === id ? { ...p, ...body } : p); return {} },
    async removeProfile(id) { calls.push({ method: 'remove', id }); profiles = profiles.filter(p => p.id !== id); target = 'disabled'; return {} },
    async activateProfile(id) { calls.push({ method: 'activate', id }) },
    async testProfile(id) { calls.push({ method: 'test', id }); return { ok: true, dimension: 1536, ms: 12, message: '嵌入接口可用' } },
    async discoverModels() { throw new Error('discovery must be replaced by this test') },
  }
  const settingsApi = { async update(body) {
    calls.push({ method: 'routing', body })
    if ('modelForEmbed' in body) target = body.modelForEmbed
    for (const route of ocrRoutes) {
      if (route.field in body) ocrTargets[route.task] = body[route.field]
    }
    if ('modelForDocument_vision' in body) visionTarget = body.modelForDocument_vision
    if ('modelForDecorative' in body) decorativeTarget = body.modelForDecorative
  } }
  const message = kind => value => messages.push({ kind, value })
  const modules = {
    vue, '@element-plus/icons-vue': icons, 'element-plus': { ElMessage: { success: message('success'), warning: message('warning'), error: message('error'), info: message('info') }, ElMessageBox: { confirm: async () => {} } },
    '../api': { modelApi, settingsApi, categoryApi: {}, tagApi: {}, aiApi: {}, wikiApi: {} },
    '../utils/modelProfileView': profileView, '../utils/promptFromMd': { extractPromptFromMd },
    '../composables/useTheme': theme,
    '../composables/useAgentLauncher.js': agentLauncher,
    '../composables/useNoteSelectionToolbar.js': noteSelectionToolbar,
    '../api/knowledgeMaintenance.js': { knowledgeMaintenanceApi: { async status() { return maintenance } } },
    '../api/sourceWorkspace.js': { sourceWorkspaceApi: { status: sourceWorkspace } },
    '../utils/knowledgeIndexView': { maintenanceUpdateHint },
  }
  const renderer = vue.createRenderer({
    createElement: tag => ({ tag, children: [] }), createText: text => ({ text }), createComment: text => ({ text }),
    insert: (child, parent) => parent.children.push(child), remove() {}, setText() {}, setElementText() {}, patchProp() {}, parentNode: () => null, nextSibling: () => null,
  })
  const component = componentFactory(modules)
  component.render = () => null
  const app = renderer.createApp(component, props)
  app.mount({ children: [] })
  return { state: app._instance.setupState, calls, messages, modelApi,
    cleanup() { app.unmount(); globalThis.window = previousWindow } }
}

const chat = { id: 'chat', name: '对话', purpose: 'chat', provider: 'custom', model: 'chat-model', baseUrl: 'https://chat.invalid/v1', active: true }
const embed = { id: 'embed', name: '向量', purpose: 'embedding', provider: 'custom', model: 'vector-model', baseUrl: 'https://vector.invalid/v1', hasKey: true }

test('the agent opens chat model settings directly, while a regular first visit starts on appearance', async () => {
  const ordinary = mountSettings()
  try {
    ordinary.state.visible = true
    await vue.nextTick()
    assert.equal(ordinary.state.pane, 'appearance')
    ordinary.state.pane = 'model-usage'
    ordinary.state.visible = false
    await vue.nextTick()
    ordinary.state.visible = true
    await vue.nextTick()
    assert.equal(ordinary.state.pane, 'model-usage')
  } finally { ordinary.cleanup() }
  const direct = mountSettings([chat], undefined, [], undefined, { initialPane: 'model', modelValue: true })
  try {
    await vue.nextTick()
    assert.equal(direct.state.pane, 'model')
    assert.equal(direct.state.modelGroup, 'chat')
  } finally { direct.cleanup() }
})

test('only the triple extraction row describes batch costs for either selected model', async () => {
  const local = { ...chat, id: 'local', name: '本地合成模型', local: true }
  const h = mountSettings([chat, local])
  try {
    await h.state.loadRouting()
    const template = source.match(/<div v-for="row in groupRoutes"[\s\S]*?<\/el-select>\s*<\/div>/)[0]
    for (const target of ['chat', 'local']) {
      const row = { label: '概念三元组抽取', why: '合成分工说明', target, targets: [chat, local] }
      const app = vue.createSSRApp({
        setup: () => ({ ...h.state, groupRoutes: [{ ...row, task: 'triple' }, { ...row, task: 'wiki', label: '生成主题 Wiki' }] }),
        render: vue.compile(template),
      })
      app.component('ElSelect', { render() { return vue.h('select', this.$attrs) } })
      app.component('ElOption', () => null)
      const [triple, wiki] = (await renderToString(app)).split('class="route-row"').slice(1)
      assert.match(triple, /合成分工说明/)
      assert.match(triple, /<span class="hint">资料会分批抽取，云端模型调用量大时费用可能较高，建议优先选择本地大语言模型。<\/span>/)
      assert.match(triple, /aria-label="概念三元组抽取。资料会分批抽取/)
      assert.doesNotMatch(wiki, /云端模型调用量/)
    }
  } finally { h.cleanup() }
})

test('source worktree status refresh supersedes old responses and only names supported local shells', async () => {
  const reads = []
  const h = mountSettings([], undefined, [], signal => new Promise((resolve, reject) => reads.push({ signal, resolve, reject })))
  try {
    const old = h.state.refreshSourceWorkspaceStatus()
    assert.equal(h.state.sourceStatusLabel, '正在检查')
    const current = h.state.refreshSourceWorkspaceStatus()
    assert.equal(reads[0].signal.aborted, true)
    reads[1].resolve({ configured: true, available: true, workspace: 'synthetic-worktree', head: 'a'.repeat(40), shells: ['bash', 'cmd', 'powershell', 'worker-unsupported', 'bash'] })
    await current
    reads[0].resolve({ configured: false, available: false })
    await old
    assert.equal(h.state.sourceStatusLabel, '已连接')
    assert.equal(h.state.sourceWorkspaceStatus.workspace, 'synthetic-worktree')
    assert.deepEqual(h.state.sourceShells, ['Bash', 'CMD', 'PowerShell'])

    const disconnected = h.state.refreshSourceWorkspaceStatus()
    reads[2].resolve({ configured: true, available: false })
    await disconnected
    assert.equal(h.state.sourceStatusLabel, '未连接')
    assert.deepEqual(h.state.sourceShells, [])

    const failed = h.state.refreshSourceWorkspaceStatus()
    reads[3].reject(new Error('synthetic link failure'))
    await failed
    assert.equal(h.state.sourceStatusLabel, '读取失败')
  } finally { h.cleanup() }
})

test('an existing chat profile appears in vision routing only after image support is explicitly saved', async () => {
  const h = mountSettings([chat, embed])
  try {
    await h.state.loadRouting()
    const visionRoute = () => h.state.groupRoutes.find(row => row.task === 'document_vision')
    const visionChoices = () => profileView.profileTargetsForTask(visionRoute(), h.state.profiles).map(row => row.id)
    assert.deepEqual(visionChoices(), ['follow_formula'])

    h.state.openProfileEditor(chat)
    assert.equal(h.state.editor.supportsImages, null)
    assert.equal(h.state.editor.jsonPrefill, null)
    await h.state.saveProfile()
    assert.equal('supportsImages' in h.calls[0].body, false)
    assert.equal('jsonPrefill' in h.calls[0].body, false)
    assert.deepEqual(visionChoices(), ['follow_formula'])

    h.state.openProfileEditor(chat)
    h.state.editor.supportsImages = true
    h.state.editor.jsonPrefill = true
    await h.state.saveProfile()
    assert.equal(h.calls[1].body.supportsImages, true)
    assert.equal(h.calls[1].body.jsonPrefill, true)
    assert.deepEqual(visionChoices(), ['follow_formula', 'chat'])

    h.state.openProfileEditor(h.state.profiles.find(p => p.id === 'chat'))
    assert.equal(h.state.editor.supportsImages, true)
    assert.equal(h.state.editor.jsonPrefill, true)
    await h.state.setTaskTarget(visionRoute(), 'chat')
    assert.deepEqual(h.calls[2], { method: 'routing', body: { modelForDocument_vision: 'chat' } })
    assert.equal(visionRoute().target, 'chat')
  } finally { h.cleanup() }
})

test('a cloud vision profile becomes the OCR review target only after an explicit choice', async () => {
  const h = mountSettings([{ ...chat, local: false, supportsImages: true }, embed])
  try {
    await h.state.loadRouting()
    const route = () => h.state.groupRoutes.find(row => row.task === 'decorative')
    assert.deepEqual(profileView.profileTargetsForTask(route(), h.state.profiles).map(target => target.id), ['disabled', 'chat'])
    assert.equal(route().target, 'disabled')
    assert.deepEqual(h.calls, [])

    await h.state.setTaskTarget(route(), 'chat')
    assert.deepEqual(h.calls, [{ method: 'routing', body: { modelForDecorative: 'chat' } }])
    assert.equal(route().target, 'chat')
  } finally { h.cleanup() }
})

test('embedding creation is explicit, blank by default, refreshes configuration and never activates or tests automatically', async () => {
  const h = mountSettings([chat])
  try {
    let events = 0
    window.addEventListener(profileView.MODEL_CONFIGURATION_CHANGED_EVENT, () => events++)
    await h.state.loadRouting()
    h.state.addEmbeddingProfile()
    assert.equal(h.state.editor.purpose, 'embedding')
    assert.equal(h.state.editor.provider, 'custom')
    assert.equal(h.state.editor.model, '')
    h.state.editor.baseUrl = 'https://vector.invalid/v1'
    h.state.editor.model = 'unknown-vector-endpoint'
    await h.state.saveProfile()
    assert.equal(h.calls[0].body.purpose, 'embedding')
    assert.equal(h.calls[0].body.model, 'unknown-vector-endpoint')
    assert.deepEqual(h.calls.map(c => c.method), ['create'])
    assert.equal(events, 1)
    assert.deepEqual(h.state.chatProfileOptions.map(p => p.id), ['chat'])
    assert.equal(h.state.paramProfile, 'chat')
    await h.state.activateProfile({ ...embed, id: 'created' })
    assert.equal(h.calls.length, 1)
  } finally { h.cleanup() }
})

test('embedding assignment and service changes show backend pending state without browser-triggered rebuilds', async () => {
  const h = mountSettings([chat, embed])
  try {
    let events = 0
    window.addEventListener(profileView.MODEL_CONFIGURATION_CHANGED_EVENT, () => events++)
    await h.state.loadRouting()
    await h.state.setTaskTarget(h.state.routing.table[0], 'embed')
    assert.deepEqual(h.calls[0], { method: 'routing', body: { modelForEmbed: 'embed' } })
    h.state.openProfileEditor(embed)
    h.state.editor.model = 'vector-new'
    await h.state.saveProfile()
    assert.equal(h.calls[1].body.apiKey, '__KEEP__')
    assert.match(h.messages.at(-1).value, /后台维护已排队/)
    assert.doesNotMatch(h.messages.at(-1).value, /已完成|手动重建/)
    await h.state.removeProfile(embed)
    assert.equal(h.state.routing.table[0].target, 'disabled')
    assert.deepEqual(h.calls.map(c => c.method), ['routing', 'update', 'remove'])
    assert.equal(events, 3)
  } finally { h.cleanup() }
})

test('embedding changes honor a disabled maintenance switch instead of promising background updates', async () => {
  const h = mountSettings([chat, embed], { enabled: false, message: '自动维护已关闭' })
  try {
    await h.state.loadRouting()
    await h.state.setTaskTarget(h.state.routing.table[0], 'embed')
    assert.match(h.messages.at(-1).value, /自动维护已关闭/)
    assert.match(h.messages.at(-1).value, /立即维护/)
    assert.doesNotMatch(h.messages.at(-1).value, /后台将自动/)
    assert.deepEqual(h.calls.map(c => c.method), ['routing'])
  } finally { h.cleanup() }
})

test('embedding connection test displays dimension and generation controls stay limited to chat', async () => {
  const h = mountSettings([chat, embed])
  try {
    await h.state.loadRouting()
    await h.state.probeProfile(embed)
    assert.match(h.messages.at(-1).value, /1536 维/)
    h.state.paramProfile = 'embed'
    await h.state.saveParam('temperature', 0.8)
    await h.state.testParamProfile()
    await h.state.activateParamProfile()
    assert.deepEqual(h.calls.map(c => c.method), ['test'])
    h.state.openProfileEditor(chat)
    assert.equal(h.state.editorActiveChat, true)
  } finally { h.cleanup() }
})

test('the unified model pane routes a custom OCR address and key independently of chat and embedding', async () => {
  const h = mountSettings([chat, embed])
  try {
    await h.state.loadRouting()
    assert.ok(h.state.PANES.some(pane => pane.id === 'model' && pane.name === '模型'))
    assert.ok(!h.state.PANES.some(pane => pane.id === 'legacy'))
    h.state.changeModelGroup('ocr')
    h.state.addModelProfile()
    assert.equal(h.state.editor.purpose, 'ocr')
    h.state.editor.provider = 'deepseek_ocr'
    h.state.changeEditorProvider()
    h.state.editor.baseUrl = 'https://ocr.example.invalid/gateway'
    h.state.editor.apiKey = 'synthetic-test-key'
    await h.state.saveProfile()
    assert.deepEqual(h.state.groupProfiles.map(p => p.id), ['created'])
    assert.deepEqual(h.state.chatProfileOptions.map(p => p.id), ['chat'])
    assert.deepEqual(h.calls[0].body, {
      name: '新 OCR 档案', provider: 'deepseek_ocr', purpose: 'ocr', baseUrl: 'https://ocr.example.invalid/gateway',
      model: 'rich_layout_recognition', note: '', apiKey: 'synthetic-test-key',
    })
    const route = h.state.groupRoutes.find(row => row.task === 'ocr_cloud')
    await h.state.setTaskTarget(route, 'created')
    assert.deepEqual(h.calls[1], { method: 'routing', body: { modelForOcr_cloud: 'created' } })
    assert.equal(h.state.paramProfile, 'chat')
  } finally { h.cleanup() }
})

test('OCR ignores obsolete deployment cards and retains user templates for each task', async () => {
  const builtin = [
    { id: 'builtin-ocr_structure', task: 'ocr_structure', purpose: 'ocr', name: 'PP-StructureV3',
      provider: 'ppstructure', baseUrl: 'http://structure.example.invalid:8084', model: 'pp-structurev3', configured: true, hasKey: false },
    { id: 'builtin-ocr_cloud', task: 'ocr_cloud', purpose: 'ocr', name: 'DeepSeek 官方 OCR',
      provider: 'deepseek_ocr', baseUrl: 'https://api.deepseek.com', model: 'rich_layout_recognition', configured: true, hasKey: true },
  ]
  const h = mountSettings([chat, embed], undefined, builtin)
  try {
    await h.state.loadRouting()
    assert.deepEqual(h.state.groupProfiles.map(row => row.id), ['chat'])
    h.state.changeModelGroup('ocr')
    assert.deepEqual(h.state.groupProfiles, [])
    assert.deepEqual(h.state.groupPresets.map(row => row.provider), ['tesseract', 'ppstructure', 'deepseek_ocr'])
    assert.deepEqual(h.state.groupRoutes.map(row => row.target), ['disabled', 'disabled', 'disabled'])
    for (const row of h.state.groupRoutes) {
      assert.deepEqual(profileView.profileTargetsForTask(row, h.state.profiles).map(target => target.id), ['disabled'])
    }
    assert.deepEqual(h.calls, [])
  } finally { h.cleanup() }
})

for (const { task, field, provider } of ocrRoutes) {
  test(`a fresh installation can create and assign a saved profile for ${task}`, async () => {
    const h = mountSettings()
    try {
      await h.state.loadRouting()
      h.state.changeModelGroup('ocr')
      const route = () => h.state.groupRoutes.find(row => row.task === task)
      assert.equal(route().target, 'disabled')
      assert.deepEqual(h.state.groupProfiles, [])
      h.state.openProfileEditor(null, h.state.groupPresets.find(preset => preset.provider === provider))
      assert.equal(h.state.editor.apiKey, '')
      h.state.editor.baseUrl = 'https://ocr.example.invalid/team'
      h.state.editor.model = 'fixture-model'
      h.state.editor.apiKey = 'user-provided-synthetic-key'
      await h.state.saveProfile(true)
      assert.deepEqual(h.calls.map(call => call.method), ['create', 'routing'])
      assert.equal(h.calls[0].body.provider, provider)
      assert.equal(h.calls[0].body.baseUrl, 'https://ocr.example.invalid/team')
      assert.equal(h.calls[0].body.model, 'fixture-model')
      assert.equal(h.calls[0].body.apiKey, 'user-provided-synthetic-key')
      assert.deepEqual(h.calls[1], { method: 'routing', body: { [field]: 'created' } })
      assert.equal(route().target, 'created')
      assert.deepEqual([...h.state.assignedOcrProfiles].filter(id => id !== 'disabled'), ['created'])
    } finally { h.cleanup() }
  })
}
