import { ref } from 'vue'

const maxFiles = 4
const maxFileSize = 10 * 1024 * 1024

function clipboardFiles(data) {
  const files = Array.from(data?.files || [])
  const unmatched = [...files]
  for (const item of data?.items || []) {
    if (item.kind !== 'file') continue
    const file = item.getAsFile()
    if (!file) continue
    const index = unmatched.findIndex(other => other === file ||
      (other.name === file.name && other.size === file.size && other.type === file.type))
    if (index >= 0) unmatched.splice(index, 1)
    else files.push(file)
  }
  return files
}

export function useChatAttachments() {
  const files = ref([])
  const error = ref('')
  const preparing = ref('')
  let sequence = 0
  let controller

  function paste(event) {
    const pasted = clipboardFiles(event.clipboardData)
    if (!pasted.length) return
    event.preventDefault()
    if (controller) return
    const rejected = []
    for (const file of pasted) {
      const image = file.type.startsWith('image/') || /\.(png|jpe?g|jfif|bmp|gif|webp|tiff?)$/i.test(file.name)
      const name = file.name || (image ? '粘贴的图片' : '粘贴的文件')
      if (!file.size) rejected.push(name + ' 是空文件')
      else if (file.size > maxFileSize) rejected.push(name + ' 超过 10 MiB')
      else if (files.value.length >= maxFiles) rejected.push('每条消息最多添加 4 个附件')
      else files.value.push({ id: ++sequence, file, name, kind: image ? 'image' : 'file' })
    }
    error.value = [...new Set(rejected)].join('；')

    // File pastes require preventDefault. Preserve accompanying plain text at the caret.
    const text = event.clipboardData.getData('text/plain')
    const field = event.currentTarget
    if (text && !field.ownerDocument.execCommand?.('insertText', false, text)) {
      field.setRangeText(text, field.selectionStart, field.selectionEnd, 'end')
      field.dispatchEvent(new Event('input', { bubbles: true }))
    }
  }

  function remove(id) {
    if (controller) return
    files.value = files.value.filter(item => item.id !== id)
    error.value = ''
  }

  function reset() {
    controller?.abort()
    controller = null
    files.value = []
    error.value = ''
    preparing.value = ''
  }

  async function prepare(items, upload) {
    const run = new AbortController()
    controller = run
    error.value = ''
    try {
      for (const item of items) {
        preparing.value = item.name
        // Keep successful recognition when another file fails, including paid vision calls.
        if (!item.prepared) {
          const result = await upload(item.file, run.signal)
          if (run.signal.aborted) return null
          if (!result?.text?.trim()) throw new Error('附件未返回可读取的内容')
          item.prepared = result
        }
      }
      return items.map(item => item.prepared)
    } catch (failure) {
      if (!run.signal.aborted) error.value = preparing.value + '：' + (failure.message || '读取失败，请重试')
      return null
    } finally {
      if (controller === run) {
        controller = null
        preparing.value = ''
      }
    }
  }

  return { files, error, preparing, paste, remove, reset, prepare }
}
