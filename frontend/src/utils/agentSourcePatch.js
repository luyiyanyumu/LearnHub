export const SOURCE_PATCH_ACTION = 'prepare_source_patch'

function sourceFileList(files) {
  return Array.isArray(files) ? files.filter(path => typeof path === 'string' && path.trim()) : []
}

export function isSourcePatchPreview(preview) {
  return preview?.kind === 'source_patch' && typeof preview.patch === 'string' && !!preview.patch.trim()
    && typeof preview.workspace === 'string' && !!preview.workspace.trim()
    && typeof preview.head === 'string' && !!preview.head.trim()
    && sourceFileList(preview.files).length > 0
}

export function readSourcePatchResult(response) {
  const result = response?.sourceResult
  if (typeof result?.ok !== 'boolean') return null
  return { ...result, files: sourceFileList(result.files) }
}

export function sourcePatchReceipts(progress) {
  const receipts = new Map()
  for (const step of progress || []) {
    const result = readSourcePatchResult(step)
    if (result) receipts.set(String(step.actionId ?? step.id), result)
  }
  return [...receipts].map(([id, result]) => ({ id, result }))
}
