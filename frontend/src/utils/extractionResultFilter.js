import { confidencePercent } from './documentExtraction.js'

const textTypes = new Set(['title', 'heading', 'para', 'paragraph', 'text', 'bullet', 'markdown', 'authors', 'meta'])

export function extractionResultKind(row) {
  if (row.originalImageOnly) return 'image'
  if (row.publicationFormula || row.type === 'formula' || row.latexStatus === 'needs_review') return 'formula'
  if (row.type === 'code' || row.type === 'codeblock') return 'code'
  if (row.type === 'table') return 'table'
  if (row.type === 'figure' || row.type === 'image') {
    return row.presentation?.questionText || row.cleanText || row.rawText || row.text ? 'text' : 'image'
  }
  return textTypes.has(row.type) ? 'text' : 'other'
}

function resultContains(row, keyword) {
  if (row.originalImageOnly) return false
  const formula = row.publicationFormula
  const contains = value => typeof value === 'string' && value.toLowerCase().includes(keyword)
  if (formula) return [formula.latex, formula.candidateResolutionLatex || formula.candidateLatex,
    formula.candidateLiteralText, formula.coveringContent?.text].some(contains)
  const kind = extractionResultKind(row)
  if (kind === 'formula') return contains(row.latex || row.cleanText || row.rawText || row.text)
  if (kind === 'code' || kind === 'table' || row.type === 'markdown') {
    return contains(row.markdown || row.cleanText || row.rawText || row.text)
  }
  return contains(row.presentation?.questionText || row.cleanText || row.rawText || row.text)
}

function percentBound(value) {
  if (value == null || value === '') return null
  const n = typeof value === 'number' || (typeof value === 'string' && /^\d+$/.test(value)) ? Number(value) : NaN
  return Number.isInteger(n) && n >= 0 && n <= 100 ? n : NaN
}

export function filterExtractionResults(rows, filters = {}) {
  const { type, unknownOnly } = filters
  const keyword = (filters.keyword || '').trim().toLowerCase()
  const min = percentBound(filters.minConfidence)
  const max = percentBound(filters.maxConfidence)
  const bounded = min !== null || max !== null
  if (!unknownOnly && (Number.isNaN(min) || Number.isNaN(max) || (min !== null && max !== null && min > max))) return []
  if (!type && !keyword && !unknownOnly && !bounded) return rows
  return rows.filter(row => {
    if (type && extractionResultKind(row) !== type) return false
    if (unknownOnly || bounded) {
      const confidence = confidencePercent(row.publicationFormula ? row.publicationFormula.confidence : row.confidence)
      if (unknownOnly ? confidence !== null :
        confidence === null || (min !== null && confidence < min) || (max !== null && confidence > max)) return false
    }
    return !keyword || resultContains(row, keyword)
  })
}
