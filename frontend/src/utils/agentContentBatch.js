export const CONTENT_BATCH_ACTION = 'prepare_content_batch'

function isPositiveId(id) {
  return typeof id === 'number' ? Number.isSafeInteger(id) && id > 0 : typeof id === 'string' && /^[1-9]\d{0,18}$/.test(id)
}

export function batchNoteIds(action) {
  const listed = Array.isArray(action.noteIds) ? action.noteIds : []
  const preview = Array.isArray(action.preview?.items) ? action.preview.items : []
  return new Set([...listed, ...preview.filter(item => item?.kind === 'note').map(item => item.id)]
    .filter(isPositiveId).map(String))
}

export function findDirtyBatchTab(tabs, targetIds, exceptId = null) {
  return tabs.find(tab => tab.dirty && String(tab.id) !== String(exceptId) && targetIds.has(String(tab.id)))
}

export function readBatchResult(response) {
  const result = response?.batchResult
  return Array.isArray(result?.items) ? result : null
}

/** The receipt describes which writes took effect, including when the overall batch failed. */
export function batchAppliedNoteEdits(receipt) {
  const edits = new Map()
  const noteEdits = Array.isArray(receipt?.noteEdits) ? receipt.noteEdits : []
  for (const item of receipt?.items || []) {
    if (item?.kind !== 'note' || item.status !== 'applied' || !isPositiveId(item.id)) continue
    const edit = item.noteEdit || noteEdits.find(value => String(value?.noteId) === String(item.id))
    edits.set(String(item.id), { ...(edit || {}), noteId: item.id, changed: true })
  }
  return [...edits.values()]
}

/** The current run and restored history can both carry the same action receipt. */
export function batchReceipts(progress) {
  const receipts = new Map()
  for (const step of progress || []) {
    const result = readBatchResult(step)
    if (result) receipts.set(String(step.actionId ?? step.id), result)
  }
  return [...receipts].map(([id, result]) => ({ id, result }))
}

export const batchStatusLabels = { applied: '已写入', failed: '未写入', skipped: '已跳过', unchanged: '无需修改' }
export const batchTypeLabels = { text: '正文', para: '正文', code: '代码块', formula: '公式', table: '表格', markdown: 'Markdown' }
