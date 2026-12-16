import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as vue from 'vue'
import { ArrowDown, Close, Document, FolderOpened, Notebook, Plus, Reading } from '@element-plus/icons-vue'
import * as tabUtils from './useNoteTabs.js'
import { useReaderTabs } from './useReaderTabs.js'
import * as noteEditUtils from '../utils/agentNoteEdit.js'

function compileComponent(name, modules) {
  const source = readFileSync(new URL(`../components/${name}.vue`, import.meta.url), 'utf8')
  const compiled = compileScript(parse(source).descriptor, { id: `workspace-${name}`, inlineTemplate: true }).content
  const body = compiled
    .replace(/^import\s+([\s\S]*?)\s+from\s+['"]([^'"]+)['"]\s*;?\r?$/gm, (_, names, from) => {
      const binding = names.trim().replace(/\bas\b/g, ':')
      return `const ${binding} = modules[${JSON.stringify(from)}]`
    })
    .replace("import('../views/NoteEdit.vue')", 'Promise.resolve(modules.NoteEdit)')
    .replace("import('../views/FileLibrary.vue')", 'Promise.resolve(modules.FileLibrary)')
    .replace('export default', 'return')
  return new Function('modules', body)(modules)
}

function hostElement(tag, text = '') {
  return { tag, text, children: [], props: {}, style: {}, parent: null, focus() { this.focused = true } }
}

const renderer = vue.createRenderer({
  createElement: hostElement, createText: text => hostElement('#text', text), createComment: text => hostElement('#comment', text),
  insert(child, parent, anchor = null) {
    if (child.parent) this.remove(child)
    child.parent = parent
    const index = anchor ? parent.children.indexOf(anchor) : -1
    parent.children.splice(index < 0 ? parent.children.length : index, 0, child)
  },
  remove(child) { const index = child.parent?.children.indexOf(child); if (index >= 0) child.parent.children.splice(index, 1); child.parent = null },
  setText: (node, text) => { node.text = text }, setElementText: (node, text) => { node.text = text; node.children = [] },
  patchProp: (node, key, _previous, value) => { node.props[key] = value },
  parentNode: node => node.parent,
  nextSibling: node => node.parent?.children[node.parent.children.indexOf(node) + 1] || null,
})

async function flush() { for (let index = 0; index < 8; index++) { await Promise.resolve(); await vue.nextTick() } }
function locate(root, predicate) { if (predicate(root)) return root; for (const child of root.children || []) { const hit = locate(child, predicate); if (hit) return hit } return null }

function registerTabMenu(app) {
  for (const name of ['el-dropdown', 'el-dropdown-menu', 'el-dropdown-item']) {
    app.component(name, { setup: (_, { slots }) => () => vue.h('div', slots.default?.()) })
  }
}

async function workspaceHarness(options = {}) {
  const previousWindow = globalThis.window
  globalThis.window = new EventTarget()
  let stored = JSON.stringify(options.savedTabs || [])
  const manager = tabUtils.createNoteTabsManager({ getItem: () => stored, setItem: (_key, value) => { stored = value } })
  const route = vue.reactive({ path: '/notes/1', fullPath: '/notes/1', params: { id: '1' }, query: {}, hash: '' })
  const navigation = [], instances = new Map(), mountCounts = new Map(), closeChecks = [], titleReads = []
  let allowClose = true
  function changeRoute(location) {
    const path = typeof location === 'string' ? location : location.path
    const query = typeof location === 'string' ? {} : location.query || {}
    const hash = typeof location === 'string' ? '' : location.hash || ''
    Object.assign(route, { path, query, hash, params: /^\/notes\/\d+$/.test(path) ? { id: path.split('/')[2] } : {}, fullPath: path + JSON.stringify(query) + hash })
  }
  if (options.initialRoute) changeRoute(options.initialRoute)
  const router = {
    async push(location) { navigation.push(['push', location]); changeRoute(location); await vue.nextTick() },
    async replace(location) { navigation.push(['replace', location]); changeRoute(location); await vue.nextTick() },
  }
  const NoteEdit = {
    props: ['noteId', 'noteQuery', 'tabKey', 'active'], emits: ['tab-state'],
    setup(props, { emit, expose }) {
      const content = vue.ref(`initial ${props.noteId}`)
      const handle = { content, props }
      expose({ async prepareTabClose() { closeChecks.push(props.tabKey); return allowClose } })
      vue.onMounted(() => {
        mountCounts.set(props.tabKey, (mountCounts.get(props.tabKey) || 0) + 1)
        instances.set(props.tabKey, handle)
        emit('tab-state', { title: `笔记 ${props.noteId}`, dirty: false })
      })
      vue.onUnmounted(() => instances.delete(props.tabKey))
      return () => vue.h('div', { 'data-note': props.noteId, 'data-active': props.active }, content.value)
    },
  }
  const modules = {
    vue, 'vue-router': { useRoute: () => route, useRouter: () => router }, NoteEdit,
    '@element-plus/icons-vue': { ArrowDown, Close, Document, FolderOpened, Notebook, Plus, Reading },
    FileLibrary: {
      props: ['readerSession', 'active'], emits: ['reader-title', 'reader-view', 'reader-position', 'close-reader'],
      setup(props, { emit }) {
        const key = 'file:' + props.readerSession.query.read
        const page = vue.ref(1)
        instances.set(key, { page, props, emit })
        mountCounts.set(key, (mountCounts.get(key) || 0) + 1)
        vue.onMounted(() => emit('reader-title', '合成资料 ' + key))
        vue.onUnmounted(() => instances.delete(key))
        return () => vue.h('div', { 'data-file': key }, String(page.value))
      },
    },
    '../composables/useNoteTabs.js': { ...tabUtils, ...manager, findNoteRouteTab: manager.findRouteTab },
    '../composables/useReaderTabs.js': { useReaderTabs: current => useReaderTabs(current, options.readerStorage || null) },
    '../utils/agentNoteEdit': noteEditUtils,
    '../api': { noteApi: { async detail(id, config) {
      titleReads.push([id, config])
      return options.detail?.(id)
    } } },
  }
  modules['./NoteTabs.vue'] = compileComponent('NoteTabs', modules)
  const component = compileComponent('NoteWorkspace', modules)
  const app = renderer.createApp(options.topNavigation
    ? { render: () => vue.h(component, { topNavigation: options.topNavigation.value }, { navigation: options.navigation }) }
    : component)
  const root = hostElement('root')
  registerTabMenu(app)
  app.mount(root)
  await flush()
  return { root, manager, route, navigation, instances, mountCounts, closeChecks, titleReads, changeRoute,
    setAllowClose(value) { allowClose = value },
    persistedTabs: () => JSON.parse(stored),
    notifyUpdate(noteId) { window.dispatchEvent(new CustomEvent(noteEditUtils.AGENT_NOTE_UPDATED_EVENT, { detail: { noteId, changed: true } })) },
    dispose() { app.unmount(); globalThis.window = previousWindow },
  }
}

test('switching to horizontal navigation keeps drafts, readers and folder return targets', async () => {
  const topNavigation = vue.ref(false)
  const h = await workspaceHarness({
    topNavigation,
    navigation: locations => vue.h('nav', { locations }),
  })
  try {
    const editor = h.instances.get('note:1')
    editor.content.value = '未保存的笔记'
    h.changeRoute({ path: '/notes', query: { folderId: '3' } })
    await flush()
    h.changeRoute({ path: '/files', query: { read: '9', folderId: '5', page: '6' } })
    await flush()
    const reader = h.instances.get('file:9')
    reader.page.value = 6
    const listButton = () => locate(h.root, node => node.props?.['aria-label'] === '返回笔记列表')
    assert.ok(listButton())
    topNavigation.value = true
    await flush()
    assert.equal(listButton(), null)
    const { locations } = locate(h.root, node => node.tag === 'nav').props
    assert.deepEqual(locations.notes, { path: '/notes', query: { folderId: '3' } })
    assert.deepEqual(locations.files, { path: '/files', query: { folderId: '5' } })
    topNavigation.value = false
    await flush()
    assert.ok(listButton())
    assert.equal(h.instances.get('note:1').content.value, '未保存的笔记')
    assert.equal(h.instances.get('file:9').page.value, 6)
    assert.equal(h.mountCounts.get('note:1'), 1)
    assert.equal(h.mountCounts.get('file:9'), 1)
    assert.deepEqual(h.navigation, [])
  } finally { h.dispose() }
})

test('an agent update refreshes only the matching restored tab without mounting its editor', async () => {
  const h = await workspaceHarness({ savedTabs: [{ id: 2, title: '旧标题' }, { id: 3, title: '其他笔记' }],
    detail: id => ({ id, title: '合成新标题' }),
  })
  try {
    h.notifyUpdate(1)
    h.notifyUpdate(8)
    h.notifyUpdate('2')
    await flush()
    assert.deepEqual(h.titleReads, [[2, { silentError: true }]])
    assert.equal(h.mountCounts.has('note:2'), false)
    assert.equal(locate(h.root, node => node.props?.role === 'tab' && node.props?.title === '合成新标题').props.id, 'note-tab-note%3A2')
    assert.equal(h.persistedTabs().find(tab => tab.id === 2).title, '合成新标题')
    assert.equal(h.persistedTabs().find(tab => tab.id === 3).title, '其他笔记')
  } finally { h.dispose() }
})

test('late title reads cannot update a newer, visited, or reopened tab', async () => {
  const responses = []
  const h = await workspaceHarness({ savedTabs: [2, 3].map(id => ({ id, title: `旧标题 ${id}` })),
    detail: () => new Promise(resolve => responses.push(resolve)),
  })
  try {
    h.notifyUpdate(2)
    h.notifyUpdate(2)
    responses[1]({ title: '最新标题' })
    await flush()
    responses[0]({ title: '过期标题' })
    await flush()
    assert.equal(h.persistedTabs().find(tab => tab.id === 2).title, '最新标题')

    h.notifyUpdate(3)
    h.changeRoute({ path: '/notes/3' })
    await flush()
    responses[2]({ title: '过期标题' })
    await flush()
    assert.equal(h.persistedTabs().find(tab => tab.id === 3).title, '笔记 3')

    h.notifyUpdate(2)
    locate(h.root, node => node.props?.['aria-label'] === '关闭 最新标题').props.onClick()
    await flush()
    h.manager.openNoteRoute({ path: '/notes/2' })
    h.manager.updateNoteTab('note:2', { title: '重新打开后的标题' })
    responses[3]({ title: '过期标题' })
    await flush()
    assert.equal(h.persistedTabs().find(tab => tab.id === 2).title, '重新打开后的标题')
  } finally { h.dispose() }
})

test('switching notes and visiting the list keep mounted editor content and active flags independent', async () => {
  const h = await workspaceHarness()
  try {
    assert.equal(h.mountCounts.get('note:1'), 1)
    h.instances.get('note:1').content.value = 'unsaved chapter one'
    h.manager.updateNoteTab('note:1', { dirty: true })
    h.changeRoute({ path: '/notes/2' })
    await flush()
    assert.equal(h.instances.get('note:1').props.active, false)
    assert.equal(h.instances.get('note:2').props.active, true)
    h.instances.get('note:2').content.value = 'unsaved chapter two'
    h.changeRoute({ path: '/notes', query: { folderId: '3' } })
    await flush()
    assert.equal(h.instances.get('note:1').props.active, false)
    assert.equal(h.instances.get('note:2').props.active, false)
    const tabOne = locate(h.root, node => node.props?.role === 'tab' && node.props?.title?.startsWith('笔记 1'))
    tabOne.props.onClick()
    await flush()
    assert.equal(h.instances.get('note:1').content.value, 'unsaved chapter one')
    assert.equal(h.instances.get('note:2').content.value, 'unsaved chapter two')
    assert.equal(h.mountCounts.get('note:1'), 1)
    assert.equal(h.mountCounts.get('note:2'), 1)
    assert.equal(h.manager.noteTabs.value[0].dirty, true)
  } finally { h.dispose() }
})

test('closing a background dirty tab confirms, cancellation preserves it, and the last active close returns to the list', async () => {
  const h = await workspaceHarness()
  try {
    h.changeRoute({ path: '/notes/2' })
    await flush()
    const closeOne = () => locate(h.root, node => node.props?.['aria-label'] === '关闭 笔记 1').props.onClick()
    h.setAllowClose(false)
    closeOne()
    await flush()
    assert.equal(h.manager.noteTabs.value.length, 2)
    assert.equal(h.route.path, '/notes/2')
    h.setAllowClose(true)
    closeOne()
    await flush()
    assert.equal(h.manager.noteTabs.value.length, 1)
    assert.equal(h.route.path, '/notes/2')
    assert.deepEqual(h.closeChecks, ['note:1', 'note:1'])
    locate(h.root, node => node.props?.['aria-label'] === '关闭 笔记 2').props.onClick()
    await flush()
    assert.equal(h.route.path, '/notes')
    assert.equal(h.manager.noteTabs.value.length, 0)
    assert.equal(h.instances.size, 0)
  } finally { h.dispose() }
})

test('left/right tab navigation selects and focuses the adjacent tab without remounting either editor', async () => {
  const h = await workspaceHarness()
  try {
    h.changeRoute({ path: '/notes/2' })
    await flush()
    const tabTwo = locate(h.root, node => node.props?.role === 'tab' && node.props?.title === '笔记 2')
    let prevented = false
    tabTwo.props.onKeydown({ key: 'ArrowLeft', preventDefault() { prevented = true } })
    await flush()
    const tabOne = locate(h.root, node => node.props?.role === 'tab' && node.props?.title === '笔记 1')
    assert.equal(prevented, true)
    assert.equal(h.route.path, '/notes/1')
    assert.equal(tabOne.focused, true)
    assert.equal(h.mountCounts.get('note:1'), 1)
    assert.equal(h.mountCounts.get('note:2'), 1)
  } finally { h.dispose() }
})

test('global tabs keep note drafts, reader pages and source links independent across routes', async () => {
  const h = await workspaceHarness()
  const click = label => locate(h.root, node => node.props?.['aria-label'] === label).props.onClick()
  const select = title => locate(h.root, node => node.props?.role === 'tab' && node.props.title.startsWith(title)).props.onClick()
  try {
    h.instances.get('note:1').content.value = '合成草稿'
    h.changeRoute({ path: '/files', query: { folderId: '45' } })
    await flush()
    h.changeRoute({ path: '/files', query: { read: '1', page: '12' } })
    await flush()
    h.instances.get('file:1').page.value = 37
    h.changeRoute({ path: '/files', query: { read: '2' } })
    await flush()
    assert.equal(h.instances.get('file:1').props.active, false)
    assert.equal(h.instances.get('file:1').props.readerSession.query.page, '12')
    h.changeRoute({ path: '/knowledge' })
    await flush()
    select('笔记 1')
    await flush()
    assert.equal(h.instances.get('note:1').content.value, '合成草稿')
    assert.equal(h.instances.get('file:2').props.active, false)
    select('合成资料 file:1')
    await flush()
    assert.equal(h.instances.get('file:1').props.active, true)
    assert.equal(h.instances.get('file:1').page.value, 37)
    assert.equal(h.mountCounts.get('file:1'), 1)
    assert.deepEqual(h.route.query, { folderId: '45', read: '1' })
    click('关闭 合成资料 file:2')
    await flush()
    assert.equal(h.instances.has('file:2'), false)
    assert.equal(h.route.query.read, '1')
    click('返回资料库')
    await flush()
    assert.deepEqual(h.route.query, { folderId: '45' })
    click('打开新笔记')
    await flush()
    assert.equal(h.route.path, '/notes/new')
    assert.equal(h.route.query.folderId, undefined)
  } finally { h.dispose() }
})

test('refresh keeps all reader tabs on a note, lazily resumes them and honors both close actions', async () => {
  let snapshot
  const readerStorage = { getItem: () => snapshot, setItem: (_, value) => { snapshot = value } }
  const position = { readPage: 17, readMode: 'continuous', readScale: 1.25 }
  let h = await workspaceHarness({ readerStorage })
  const tab = title => locate(h.root, node => node.props?.role === 'tab' && node.props.title === title)
  const close = id => locate(h.root, node => node.props?.['aria-label'] === '关闭 合成资料 file:' + id).props.onClick()
  try {
    h.changeRoute({ path: '/files', query: { folderId: '5', read: '1', page: '4', token: 'private', mediaJob: 'job' } })
    await flush()
    const first = h.instances.get('file:1')
    first.emit('reader-view', 'doc')
    first.emit('reader-position', { ...position, body: '不保存正文' })
    h.changeRoute({ path: '/files', query: { read: '2' } })
    await flush()
    h.instances.get('file:2').emit('reader-view', 'extraction')
    h.changeRoute({ path: '/notes/1' })
    await flush()
    assert.deepEqual(JSON.parse(snapshot), { list: { folderId: '5' }, files: [
      { id: '1', title: '合成资料 file:1', view: 'doc', position },
      { id: '2', title: '合成资料 file:2', view: 'extraction' },
    ] })
    h.dispose()
    h = await workspaceHarness({ readerStorage })
    assert.deepEqual([...h.instances.keys()], ['note:1'])
    assert.equal(h.route.path, '/notes/1')
    assert.ok(tab('合成资料 file:2'))
    tab('合成资料 file:1').props.onClick()
    await flush()
    assert.deepEqual(h.route.query, { folderId: '5', read: '1' })
    const session = h.instances.get('file:1').props.readerSession
    assert.deepEqual(session.position, position)
    assert.deepEqual(session.query, { ...h.route.query, readerView: 'doc' })
    h.dispose()
    h = await workspaceHarness({ readerStorage, initialRoute: { path: '/files', query: { read: '2' } } })
    assert.deepEqual([...h.instances.keys()], ['file:2'])
    assert.equal(h.instances.get('file:2').props.readerSession.query.readerView, 'extraction')
    assert.equal(h.instances.get('file:2').props.active, true)
    close('1')
    await flush()
    assert.equal(h.route.query.read, '2')
    assert.deepEqual(JSON.parse(snapshot).files.map(file => file.id), ['2'])
    close('2')
    await flush()
    assert.deepEqual(h.route.query, { folderId: '5' })
    h.dispose()
    h = await workspaceHarness({ readerStorage })
    assert.ok(!tab('合成资料 file:1') && !tab('合成资料 file:2'))
  } finally { h.dispose() }
})

test('refresh resumes beyond a stale source page but subsequent source links still take precedence', async t => {
  t.mock.method(globalThis.performance, 'getEntriesByType', () => [{ type: 'reload' }])
  const previous = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: {
    getItem: key => key === 'lh-original-progress:1' ? JSON.stringify({ page: 10, offset: 120 }) : null,
  } })
  t.after(() => {
    if (previous) Object.defineProperty(globalThis, 'localStorage', previous)
    else delete globalThis.localStorage
  })
  const files = [{ id: '1', view: 'doc' },
    { id: '2', view: 'doc', position: { readPage: 22, readMode: 'double', readScale: 1.25 } },
    { id: '3', view: 'text' }]
  for (const file of files) {
    const initialRoute = { path: '/files', query: { read: file.id, page: '4', readerView: 'doc' } }
    const h = await workspaceHarness({ initialRoute, readerStorage: { getItem: () => JSON.stringify({ files }), setItem() {} } })
    try {
      const session = h.instances.get('file:' + file.id).props.readerSession
      assert.equal(session.query.readerView, file.view)
      assert.equal(session.query.page, undefined)
      const query = { read: file.id, page: '5', readerView: 'doc' }
      h.changeRoute({ path: '/files', query })
      await flush()
      assert.deepEqual(session.query, query)
    } finally { h.dispose() }
  }
})

test('malformed, duplicate or unavailable session data never hijacks a fresh source link', async () => {
  const files = [null, { id: '0' }, { id: '1e3' }, { id: '9'.repeat(40) }, { id: ['5'] },
    { id: '5', view: 'extraction', position: { readPage: -5, readMode: 'bogus' }, route: { query: { read: '6' } } },
    { id: '5' }]
  const initialRoute = { path: '/files', query: { read: '5', page: '21', readerView: 'doc' } }
  for (const payload of ['{', JSON.stringify({ files, list: { folderId: 'bad' } }), null]) {
    const readerStorage = {
      getItem() { if (payload === null) throw new Error('disabled'); return payload },
      setItem() { throw new Error('quota') },
    }
    const h = await workspaceHarness({ readerStorage, initialRoute })
    try {
      assert.deepEqual([...h.instances.keys()], ['file:5'])
      const reader = h.instances.get('file:5')
      assert.deepEqual(reader.props.readerSession.query, initialRoute.query)
      assert.equal(reader.props.readerSession.position, undefined)
      assert.equal(locate(h.root, node => node.props?.['aria-label'] === '切换已打开的标签'), null)
    } finally { h.dispose() }
  }
})

test('external active-key changes reveal only the current tab without focusing it or selecting a note', async () => {
  const activeKey = vue.ref('note:1')
  const tabs = [1, 2, 3].map(id => ({ key: `note:${id}`, title: `合成笔记 ${id}`, dirty: false }))
  const scrolls = [], focuses = [], selections = []
  const component = compileComponent('NoteTabs', { vue, '@element-plus/icons-vue': { ArrowDown, Close, Document, FolderOpened, Notebook, Plus, Reading } })
  const parent = {
    setup: () => () => vue.h(component, {
      tabs, activeKey: activeKey.value, listPath: activeKey.value ? '/notes/1' : '/notes',
      onSelect(key) { selections.push(key); activeKey.value = key },
    }),
  }
  const app = renderer.createApp(parent), root = hostElement('root')
  registerTabMenu(app)
  app.mount(root)
  const buttons = new Map(tabs.map(tab => [tab.key, locate(root, node => node.props?.id === `note-tab-${encodeURIComponent(tab.key)}`)]))
  for (const [key, button] of buttons) {
    button.scrollIntoView = options => scrolls.push([key, options])
    button.focus = () => focuses.push(key)
  }
  try {
    await flush()
    assert.deepEqual(scrolls, [['note:1', { block: 'nearest', inline: 'nearest' }]])
    scrolls.length = 0
    activeKey.value = 'note:2'
    // Multiple external route changes before rendering reveal the final key.
    activeKey.value = 'note:3'
    await flush()
    assert.deepEqual(scrolls, [['note:3', { block: 'nearest', inline: 'nearest' }]])
    assert.deepEqual(focuses, [])
    assert.deepEqual(selections, [])

    scrolls.length = 0
    activeKey.value = ''
    await flush()
    assert.deepEqual(scrolls, [])
    assert.equal(locate(root, node => node.props?.['aria-label'] === '返回笔记列表').props['aria-current'], 'page')
    assert.deepEqual(focuses, [])
    assert.deepEqual(selections, [])

    // Manual selection relies on the same watcher rather than scrolling twice.
    buttons.get('note:1').props.onClick()
    await flush()
    assert.deepEqual(selections, ['note:1'])
    assert.deepEqual(scrolls, [['note:1', { block: 'nearest', inline: 'nearest' }]])
    assert.deepEqual(focuses, [])
  } finally { app.unmount() }
})

test('saving a draft changes its note ID while keeping the same mounted editor and content', async () => {
  const h = await workspaceHarness()
  try {
    h.changeRoute({ path: '/notes/new', query: { draft: 'a', folderId: '3' } })
    await flush()
    const draft = h.instances.get('draft:a')
    draft.content.value = 'new draft body'
    h.manager.promoteNoteTab('draft:a', 55)
    h.changeRoute({ path: '/notes/55', query: { folderId: '3' } })
    await flush()
    assert.equal(h.instances.get('draft:a'), draft)
    assert.equal(draft.props.noteId, 55)
    assert.equal(draft.props.active, true)
    assert.equal(draft.content.value, 'new draft body')
    assert.equal(h.mountCounts.get('draft:a'), 1)
    assert.equal(h.manager.noteTabs.value.filter(tab => tab.id === 55).length, 1)
  } finally { h.dispose() }
})

test('a close confirmation that finishes after switching tabs cannot navigate away from the newly selected note', async () => {
  const h = await workspaceHarness()
  try {
    let finish
    h.setAllowClose(new Promise(resolve => { finish = resolve }))
    locate(h.root, node => node.props?.['aria-label'] === '关闭 笔记 1').props.onClick()
    await flush()
    h.changeRoute({ path: '/notes/2' })
    await flush()
    finish(true)
    await flush()
    assert.equal(h.route.path, '/notes/2')
    assert.equal(h.manager.noteTabs.value.length, 1)
    assert.equal(h.manager.noteTabs.value[0].id, 2)
    assert.deepEqual(h.navigation, [])
  } finally { h.dispose() }
})
