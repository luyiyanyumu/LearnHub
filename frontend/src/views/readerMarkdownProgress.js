import { verifiedSourcePage } from '../utils/extractedMarkdown.js'

const SOURCE_PAGE = /^source-page-([1-9]\d*)$/

function storageKey(fileId, version) {
  return `lh-md-progress:${fileId}:${version}`
}

function validPosition(position) {
  return Number.isSafeInteger(position?.sectionIndex) && position.sectionIndex >= 0
    && Number.isFinite(position.offset)
    && (position.anchorId == null || typeof position.anchorId === 'string' && SOURCE_PAGE.test(position.anchorId))
}

export function markdownProgressDocument(artifact) {
  if (!/^[1-9]\d*$/.test(String(artifact.fileId)) || !/^[\da-f]{64}$/i.test(artifact.sourceSha256)) return null
  return {
    fileId: String(artifact.fileId),
    version: artifact.selectedVersion === 'candidate' ? 'candidate' : 'published',
    sourceRevision: artifact.sourceSha256,
    artifactRevision: artifact.artifactRevision || '',
  }
}

function readPosition(document, version) {
  try {
    const position = JSON.parse(globalThis.localStorage?.getItem(storageKey(document.fileId, version)) || 'null')
    return position?.sourceRevision === document.sourceRevision && validPosition(position) ? position : null
  } catch { return null }
}

export function restoreMarkdownProgress(document, artifact, sections, latest) {
  if (!document) return null
  const position = readPosition(document, document.version)
  const fallback = !position && latest
  const saved = position || (fallback ? readPosition(document, document.version === 'published' ? 'candidate' : 'published') : null)
  if (!saved) return null
  const sameArtifact = !fallback && saved.artifactRevision === document.artifactRevision
  const page = Number(saved.anchorId?.match(SOURCE_PAGE)?.[1])
  if (verifiedSourcePage(page, artifact)) {
    const index = sections.length ? sections.findIndex(section => section.pages.some(item => Number(item.page) === page)) : 0
    if (index >= 0) return { sectionIndex: index, anchorId: saved.anchorId, offset: sameArtifact ? saved.offset : 0 }
  }
  return sameArtifact && saved.sectionIndex < (sections.length || 1)
    ? { sectionIndex: saved.sectionIndex, offset: saved.offset } : null
}

export function saveMarkdownProgress(document, position) {
  if (!document || !validPosition(position)) return
  const { fileId, version, sourceRevision, artifactRevision } = document
  const { sectionIndex, anchorId = null, offset } = position
  try {
    globalThis.localStorage?.setItem(storageKey(fileId, version), JSON.stringify({ sourceRevision, artifactRevision, sectionIndex, anchorId, offset }))
  } catch { /* The reader remains usable when browser storage is unavailable. */ }
}
