import assert from 'node:assert/strict'
import test from 'node:test'
import { watch } from 'vue'

const key = 'learnhub-note-selection-toolbar-hidden'

function browser(t, storage) {
  const previous = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: storage })
  t.after(() => {
    if (previous) Object.defineProperty(globalThis, 'localStorage', previous)
    else delete globalThis.localStorage
  })
}

test('笔记选区浮动工具栏默认显示，关闭即时生效并保留，开启恢复默认', async t => {
  const saved = new Map([['learnhub-agent-launcher-hidden', '1']])
  browser(t, {
    getItem: name => saved.get(name) ?? null,
    setItem: (name, value) => saved.set(name, value),
    removeItem: name => saved.delete(name),
  })
  const first = await import('./useNoteSelectionToolbar.js?first')
  const changes = []
  t.after(watch(first.noteSelectionToolbarVisible, value => changes.push(value), { flush: 'sync' }))
  assert.equal(first.noteSelectionToolbarVisible.value, true)
  first.setNoteSelectionToolbarVisible(false)
  assert.deepEqual(changes, [false])
  assert.equal(saved.get(key), '1')
  const reloaded = await import('./useNoteSelectionToolbar.js?reload')
  assert.equal(reloaded.noteSelectionToolbarVisible.value, false)
  reloaded.setNoteSelectionToolbarVisible(true)
  assert.equal(reloaded.noteSelectionToolbarVisible.value, true)
  assert.equal(saved.has(key), false)
  assert.equal(saved.get('learnhub-agent-launcher-hidden'), '1')
})

test('浏览器禁止本地存储时仍能在本次会话内切换', async t => {
  function denied() { throw new Error('Storage disabled') }
  browser(t, { getItem: denied, setItem: denied, removeItem: denied })
  const toolbar = await import('./useNoteSelectionToolbar.js?blocked')
  assert.equal(toolbar.noteSelectionToolbarVisible.value, true)
  toolbar.setNoteSelectionToolbarVisible(false)
  assert.equal(toolbar.noteSelectionToolbarVisible.value, false)
  toolbar.setNoteSelectionToolbarVisible(true)
  assert.equal(toolbar.noteSelectionToolbarVisible.value, true)
})
