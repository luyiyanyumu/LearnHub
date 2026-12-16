import test from 'node:test'
import assert from 'node:assert/strict'
import { useChatAttachments } from './useChatAttachments.js'

test('a file reported twice is pasted once and files visible only through items are kept', () => {
  const draft = useChatAttachments()
  const a = new File(['a'], 'example.txt', { type: 'text/plain' })
  const b = new File(['b'], 'example.md', { type: 'text/markdown' })
  let prevented = false
  draft.paste({
    clipboardData: {
      files: [a], items: [a, b].map(file => ({ kind: 'file', getAsFile: () => file })),
      getData: () => '',
    },
    preventDefault() { prevented = true },
  })
  assert.equal(prevented, true)
  assert.deepEqual(draft.files.value.map(item => item.name), ['example.txt', 'example.md'])
})

test('ordinary text uses native paste, and canceling a session discards late attachment results', async () => {
  const draft = useChatAttachments()
  draft.paste({ clipboardData: { items: [{ kind: 'string' }] }, preventDefault: () => assert.fail() })
  const item = { name: 'example.txt', file: new File(['hello'], 'example.txt') }
  let finish
  const pending = draft.prepare([item], () => new Promise(resolve => { finish = resolve }))
  draft.reset()
  finish({ text: 'hello' })
  assert.equal(await pending, null)
  assert.equal(item.prepared, undefined)
  assert.equal(draft.preparing.value, '')
})
