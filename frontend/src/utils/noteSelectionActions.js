import MarkdownIt from 'markdown-it'
import mdMath from './mdMath.js'

export const selectionLabels = {
  explain: '解释选文', polish: '润色选文', expand: '扩写选文', shorten: '精简选文',
  translate: '翻译选文', quickRef: '生成速查卡', speak: '选文发音',
}
export const selectionLanguages = ['简体中文', 'English', '日本語', '한국어']
export const selectionLimit = 4000

// Render generated answers locally. Never load model-provided images, links or raw markup.
let renderer
export function renderSelectionAnswer(text) {
  renderer ||= new MarkdownIt({ html: false, breaks: true }).disable(['link', 'image']).use(mdMath)
  return renderer.render(text)
}

// Each action owns a single preview. Replacing the request (for example after changing
// the target language) must invalidate its result even if the transport ignores abort.
export function createSelectionRequest(send, update) {
  let current
  function cancel() {
    current?.abort()
    current = null
  }
  async function run(action, text, targetLang) {
    cancel()
    if (!Object.hasOwn(selectionLabels, action) || action === 'speak') return
    if (!text?.trim()) return update({ error: '请先选中文字。' })
    if (text.length > selectionLimit) return update({ error: '一次最多处理 ' + selectionLimit + ' 个字符，请缩小选区。' })
    const data = { action, text }
    if (action === 'translate') {
      if (!selectionLanguages.includes(targetLang)) return update({ error: '请选择目标语言。' })
      data.targetLang = targetLang
    }
    const controller = current = new AbortController()
    update({ loading: true })
    try {
      const preview = await send(data, controller.signal)
      if (controller !== current) return
      if (!preview?.content?.trim() || (action === 'quickRef' && !preview.title?.trim())) {
        throw new Error('没有收到有效结果，请重试。')
      }
      update({ content: preview.content, title: preview.title || '', model: preview.model, profile: preview.profile })
    } catch (e) {
      if (controller === current) update({ error: e?.message || '处理失败，请稍后重试。' })
    } finally {
      if (controller === current) current = null
    }
  }
  return { run, cancel }
}
