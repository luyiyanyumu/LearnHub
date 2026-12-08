const IMAGE_ASSET = /^assets\/([a-f\d]{64})\.png$/i
const IMAGE_TYPES = new Set(['figure', 'image'])
const LOCAL_SCAN_SUFFIX = '-local-scan'
const OFFICE_SCAN_PROFILE = 'local-scan:high-quality-v2:'
const EPUB_SCAN_PROFILE = 'local-scan:epub-image-v1:'
const LOCAL_SCAN_OUTCOME = /；结果：(accepted|empty|needs_review|request_failed|batch_limit)(?:；|$)/
const LOCAL_SCAN_REVIEW_DECISIONS = ['；已人工核对', '；已保留原图与已收录文字']
const IMAGE_ONLY_QUALITY = new Set(['non_text', 'empty', 'vision_unavailable', 'vision_uncertain', 'pending', 'failed'])
const IMAGE_FRAGMENT = 'review_in_original_image'
const SCAN_ARTIFACT = 'review_scan_artifact'
const INTENTIONAL_EXCLUSIONS = new Set(['empty', 'page_furniture', 'superseded_by_formula', 'review_excluded', 'review_decorative', IMAGE_FRAGMENT, SCAN_ARTIFACT])
const NO_REVIEW = new Set(['accepted', 'legacy', 'recognized', 'non_text', ...INTENTIONAL_EXCLUSIONS])

export function approvedAssetHash(asset) {
  const hash = String(asset?.sha256 || '').toLowerCase()
  const name = String(asset?.name || '').replace(/^assets\//, '').toLowerCase()
  return /^[a-f\d]{64}$/.test(hash) && name === `${hash}.png` && asset.mediaType === 'image/png' && Number(asset.bytes) > 0 ? hash : ''
}

export function isImageWithoutRecognizedContent(block) {
  if (!IMAGE_TYPES.has(block.type) || block.indexed === true) return false
  if (block.quality === 'review_original') return true
  return IMAGE_ONLY_QUALITY.has(block.quality)
    && block.latexStatus !== 'needs_review'
    && ![block.cleanText, block.rawText, block.text, block.latex, block.presentation?.questionText]
      .some(value => typeof value === 'string' && !!value.trim())
}

function hasOriginalImage(block, manifest) {
  const match = typeof block.src === 'string' && block.src.match(IMAGE_ASSET)
  if (!match) return false
  if (manifest) return manifest.has(match[1].toLowerCase())
  // Older published reports omit the asset manifest, but retain the generated image in the block's Markdown.
  const markdown = typeof block.markdown === 'string' ? block.markdown : ''
  return markdown.includes(`src="${block.src}"`) || markdown.includes(`](${block.src})`)
}

function hasLocalImageScanId(block) {
  return typeof block?.id === 'string' && block.id.length > LOCAL_SCAN_SUFFIX.length && block.id.endsWith(LOCAL_SCAN_SUFFIX)
}

function hasLocalImageScanSource(block) {
  if (!hasLocalImageScanId(block) || typeof block.src !== 'string' || !IMAGE_ASSET.test(block.src)) return false
  const sourceRef = block.presentation?.sourceRef
  return sourceRef === EPUB_SCAN_PROFILE + block.src && ['para', 'code'].includes(block.type)
    || sourceRef === OFFICE_SCAN_PROFILE + block.src && block.type === 'para'
}

export function localImageScanSourceParent(page, block, manifest) {
  if (!hasLocalImageScanSource(block) || !hasOriginalImage(block, manifest)) return null
  const parentId = block.id.slice(0, -LOCAL_SCAN_SUFFIX.length)
  const possible = page.blocks.filter(item => item.id === parentId && (item.page == null || Number(item.page) === Number(page.page)))
  return possible.length === 1 && IMAGE_TYPES.has(possible[0].type) && possible[0].src === block.src ? possible[0] : null
}

export function isLocalImageScanReview(block) {
  if (!hasLocalImageScanSource(block) || ['review_original', 'review_excluded'].includes(block.quality)) return false
  const message = block.latexMessage
  return typeof message === 'string' && !LOCAL_SCAN_REVIEW_DECISIONS.some(decision => message.endsWith(decision))
    && message.match(LOCAL_SCAN_OUTCOME)?.[1] === 'needs_review'
}

export function localImageScanReviewParents(page, manifest) {
  const confirmedParents = new Map()
  const pageNumber = Number(page?.page)
  if (!manifest?.size || !Array.isArray(page?.blocks) || !Number.isSafeInteger(pageNumber) || pageNumber < 1) return confirmedParents
  const onPage = block => block.page == null || Number(block.page) === pageNumber
  const markers = page.blocks.filter(block => isLocalImageScanReview(block) && onPage(block) && hasOriginalImage(block, manifest))
  if (!markers.length) return confirmedParents
  const parents = new Map()
  for (const block of page.blocks) {
    if (!IMAGE_TYPES.has(block.type) || !onPage(block)) continue
    parents.set(block.id, parents.has(block.id) ? null : block)
  }
  const markerIds = new Set()
  const duplicateIds = new Set()
  for (const marker of markers) {
    if (markerIds.has(marker.id)) duplicateIds.add(marker.id)
    markerIds.add(marker.id)
  }
  for (const marker of markers) {
    const parent = parents.get(marker.id.slice(0, -LOCAL_SCAN_SUFFIX.length))
    if (!duplicateIds.has(marker.id) && parent?.src === marker.src) confirmedParents.set(marker, parent)
  }
  return confirmedParents
}

export function isLocalImageScanReviewEntry(block) {
  return isLocalImageScanReview(block) || block?.quality === 'local_scan_review' && hasLocalImageScanId(block)
}

// The recognition endpoint resolves both IDs again in the selected artifact.
export function isRecognizableEpubImageReview(row, report) {
  if (!row.localImageScanReview || row.coordinateUnit !== 'chapter' || row.presentation?.sourceRef !== EPUB_SCAN_PROFILE + row.src) return false
  const pages = report.pages.filter(page => Number(page.page) === row.page)
  if (pages.length !== 1) return false
  const blocks = pages[0].blocks
  const parentId = row.id.slice(0, -LOCAL_SCAN_SUFFIX.length)
  return blocks.filter(block => block.id === row.id).length === 1 && blocks.filter(block => block.id === parentId).length === 1
}

function needsReview(block, originalImageOnly, originalImageMissing) {
  if (['review_excluded', 'review_original', 'review_decorative', IMAGE_FRAGMENT, SCAN_ARTIFACT].includes(block.quality)) return false
  if (block.latexStatus === 'needs_review' || block.quality === 'uncertain_formula') return true
  if (originalImageOnly || block.type === 'page_break' || block.indexed === true) return false
  if (originalImageMissing) return true
  return block.type === 'formula' ? !INTENTIONAL_EXCLUSIONS.has(block.quality) : !NO_REVIEW.has(block.quality)
}

function blockMethod(block, page) {
  if (hasLocalImageScanId(block) && block.presentation?.sourceRef === EPUB_SCAN_PROFILE + block.src) return 'epub_image_ocr'
  if (page.method === 'deepseek_ocr') {
    const id = typeof block.id === 'string' ? block.id : ''
    if (id.endsWith('-reused-published')) return 'reused_published'
    return id.endsWith('-vision-fallback') ? 'vision_fallback' : page.method
  }
  return block.quality === 'recognized' ? 'vision' : block.method || page.method
}

function extractionAssetManifest(extraction) {
  return Array.isArray(extraction?.assets) ? new Set(extraction.assets.map(approvedAssetHash).filter(Boolean)) : null
}

function blockReviewState(block, manifest, localScanParents) {
  const isImage = IMAGE_TYPES.has(block.type)
  const hasImage = isImage && hasOriginalImage(block, manifest)
  const originalImageOnly = hasImage && isImageWithoutRecognizedContent(block)
  const originalImageMissing = !!manifest && isImage && IMAGE_ASSET.test(block.src || '') && !hasImage
  const localImageScanReview = localScanParents.has(block)
  const pending = isLocalImageScanReviewEntry(block) ? localImageScanReview : needsReview(block, originalImageOnly, originalImageMissing)
  return { originalImageOnly, originalImageMissing, localImageScanReview, needsReview: pending }
}

export function isPublicationFormulaExclusion(block) {
  return block.type === 'published_formula_exclusion'
}

export function extractionReviewCount(extraction, includeBlock = () => true) {
  const manifest = extractionAssetManifest(extraction)
  let count = 0
  for (const page of Array.isArray(extraction?.pages) ? extraction.pages : []) {
    const localScanParents = localImageScanReviewParents(page, manifest)
    for (const block of Array.isArray(page.blocks) ? page.blocks : []) {
      if (!isPublicationFormulaExclusion(block) && includeBlock(block, page.page) && blockReviewState(block, manifest, localScanParents).needsReview) count++
    }
  }
  return count
}

export function extractionBlocks(extraction) {
  const manifest = extractionAssetManifest(extraction)
  return (Array.isArray(extraction?.pages) ? extraction.pages : []).flatMap(page => {
    const localScanParents = localImageScanReviewParents(page, manifest)
    return (Array.isArray(page.blocks) ? page.blocks : []).flatMap((block, index) => {
      if (isPublicationFormulaExclusion(block)) return []
      return [{ ...block,
        page: Number(block.page || page.page), width: block.width || page.width, height: block.height || page.height,
        coordinateUnit: page.coordinateUnit, method: blockMethod(block, page),
        key: `${page.page}:${block.id || index}`,
        text: String(block.cleanText || block.rawText || block.text || ''),
        rejected: block.quality === 'rejected' || block.indexed !== true,
        ...blockReviewState(block, manifest, localScanParents),
      }]
    })
  })
}

export function extractionSourceLabel(method, ocrLabel = 'OCR') {
  return {
    ocr: ocrLabel,
    epub_image_ocr: '本地图片识别',
    vision: '多模态大模型',
    deepseek_ocr: 'DeepSeek 官方 OCR',
    vision_fallback: '多模态补读',
    reused_published: '复用已发布识别',
  }[method] || '原生文字'
}

export function extractionStatus(extraction) {
  if (!extraction || extraction.status === 'not_processed') return { label: '尚未清洗', type: 'info' }
  if (['failed', 'error', 'rejected'].includes(extraction.status)) return { label: '清洗未通过', type: 'danger' }
  if (extraction.status === 'empty') return { label: extraction.report?.partial ? '暂无可检索正文，需核对' : '暂无可检索正文', type: 'warning' }
  if (extraction.report?.partial || extraction.report?.truncated) return { label: '部分完成', type: 'warning' }
  if (['ok', 'success', 'completed'].includes(extraction.status)) return { label: '清洗完成', type: 'success' }
  if (extraction.status === 'partial') return { label: '部分完成', type: 'warning' }
  return { label: '暂无可检索正文', type: 'info' }
}

export function confidencePercent(value) {
  return Number.isFinite(value) && value >= 0 && value <= 1 ? Math.round(value * 100) : null
}

export function confidenceLabel(value) {
  const percent = confidencePercent(value)
  return percent === null ? '未提供' : `${percent}%`
}

const COUNT = new Intl.NumberFormat('zh-CN')
const validLimitAmount = amount => Number.isInteger(amount) && amount > 0
function pixelCount(amount) {
  return amount % 10000 === 0 ? `${COUNT.format(amount / 10000)} 万像素` : `${COUNT.format(amount)} 像素`
}

const LIMIT_HINTS = {
  document_capacity: (_, coverage) => coverage.canResumeCharacterLimit === true
    ? '上次清洗达到当时的累计容量上限' : '已达到单份资料的累计容量上限',
  page_pixels: amount => validLimitAmount(amount) ? `部分页面超过单页 ${pixelCount(amount)}上限` : '部分页面超过单页像素上限',
  batch_time: amount => validLimitAmount(amount) ? `本批达到 ${COUNT.format(amount)} 秒时限` : '本批达到处理时限',
  batch_pixels: amount => validLimitAmount(amount) ? `本批达到 ${pixelCount(amount)} 预算` : '本批达到像素预算',
  batch_ocr_pages: amount => validLimitAmount(amount) ? `本批达到 ${COUNT.format(amount)} 页 OCR 预算` : '本批达到 OCR 页数预算',
  batch_pages: amount => validLimitAmount(amount) ? `本批达到 ${COUNT.format(amount)} 页处理预算` : '本批达到页数预算',
  interrupted: () => '上次清洗中断',
  pixel_budget: () => '部分页面因图像像素超限待核对',
  media_limit: () => '本批公式与图片处理达到预算',
}

export function extractionLimitHints(coverage) {
  const limits = Array.isArray(coverage?.limitReasons) ? coverage.limitReasons : []
  return Object.entries(LIMIT_HINTS).flatMap(([code, describe]) => {
    const reason = limits.find(limit => limit?.code === code)
    return reason ? [{ code, text: describe(reason.amount, coverage) }] : []
  })
}

export function hasExtractionLimit(coverage, code) {
  return Array.isArray(coverage?.limitReasons) && coverage.limitReasons.some(limit => limit?.code === code)
}

export function extractionQualityLabel(value) {
  return { accepted: '质量通过', low_confidence: '识别置信度较低', garbled: '含有乱码', empty: '没有可用文字',
    non_text: '图片或非文字内容', uncertain_formula: '公式识别待核对', character_limit: '达到正文处理上限', rejected: '质量未通过',
    ocr_required: '扫描页需要 OCR 识别', deepseek_ocr_truncated: 'DeepSeek 的单页输出不完整', page_furniture: '重复页眉或页脚（已排除）',
    vision_unavailable: '图片模型不可用，保留原图', vision_uncertain: '识别结果待核对', pending: '本次仍有内容待处理',
    failed: '处理失败，原件已保留', recognized: '媒体识别结果已保存', superseded_by_formula: '已由可靠公式替代',
    review_original: '原图保留', review_excluded: '核对后已排除', review_decorative: '已归入装饰原图',
    [IMAGE_FRAGMENT]: '已随原图保留', [SCAN_ARTIFACT]: '原文区域无可辨认字符' }[value] || '未建立检索索引'
}

export function extractionBlockTypeLabel(value) {
  return { title: '标题', heading: '小节', para: '段落', paragraph: '段落', text: '文字', formula: '公式', table: '表格',
    code: '代码', codeblock: '代码', figure: '图片', image: '图片', bullet: '列表', markdown: '格式化文字', authors: '作者', meta: '文档信息' }[value] || '文字块'
}

export function isManuallyReviewedFormula(block) {
  return block?.latexStatus === 'recognized' && block.latexMessage === '已人工核对'
}

export function isAutomaticallyReviewedFormula(block) {
  const message = block?.latexMessage
  return block?.type === 'formula' && block.latexStatus === 'recognized' && typeof message === 'string'
    && ['已通过重新识别一致性核对', '已由云端模型对照原图核对'].some(confirmed =>
      message === confirmed || message.endsWith('；' + confirmed))
}

export function extractionMediaLabel(block) {
  const state = block?.latexStatus
  if (block?.localImageScanReview) return ['code', 'codeblock'].includes(block.type) ? '图片代码待核对' : '图片文字待核对'
  if (block?.originalImageOnly) return '原图保留'
  if (block?.originalImageMissing) return '原图不可用'
  if (block?.quality === 'vision_unavailable') return '图片模型不可用，原图保留'
  if (block?.quality === 'vision_uncertain') return '识别结果待核对'
  if (block?.quality === 'pending') return '仍有媒体待处理'
  if (block?.quality === 'superseded_by_formula') return '已由可靠公式替代'
  if (block?.latexMessage === '已多模态核对') return '已多模态核对'
  if (state === 'needs_review') return '公式转写待核对'
  if (isManuallyReviewedFormula(block)) return '已人工核对'
  if (isAutomaticallyReviewedFormula(block)) return '公式已自动核对'
  if (state === 'recognized') return '视觉识别已保存'
  if (state === 'restored') return '公式已还原'
  if (state === 'partial') return '识别结果待核对'
  if (['failed', 'error'].includes(state) || /failed|error/.test(block?.quality || '')) return '处理失败，保留原图'
  if (state === 'described' || /described/.test(block?.quality || '') || block?.quality === 'recognized' && ['figure', 'image'].includes(block.type)) return '图片说明已生成'
  if (['formula', 'figure', 'image'].includes(block?.type)) return '原图已保留，待处理'
  return ''
}
