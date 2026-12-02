const IMAGE_ASSET = /^assets\/([a-f\d]{64})\.png$/i
const IMAGE_TYPES = new Set(['figure', 'image'])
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

function needsReview(block, originalImageOnly, originalImageMissing) {
  if (['review_excluded', 'review_original', 'review_decorative', IMAGE_FRAGMENT, SCAN_ARTIFACT].includes(block.quality)) return false
  if (block.latexStatus === 'needs_review' || block.quality === 'uncertain_formula') return true
  if (originalImageOnly || block.type === 'page_break' || block.indexed === true) return false
  if (originalImageMissing) return true
  return block.type === 'formula' ? !INTENTIONAL_EXCLUSIONS.has(block.quality) : !NO_REVIEW.has(block.quality)
}

function blockMethod(block, page) {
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

function blockReviewState(block, manifest) {
  const isImage = IMAGE_TYPES.has(block.type)
  const hasImage = isImage && hasOriginalImage(block, manifest)
  const originalImageOnly = hasImage && isImageWithoutRecognizedContent(block)
  const originalImageMissing = !!manifest && isImage && IMAGE_ASSET.test(block.src || '') && !hasImage
  return { originalImageOnly, originalImageMissing, needsReview: needsReview(block, originalImageOnly, originalImageMissing) }
}

export function isPublicationFormulaExclusion(block) {
  return block.type === 'published_formula_exclusion'
}

export function extractionReviewCount(extraction, includeBlock = () => true) {
  const manifest = extractionAssetManifest(extraction)
  let count = 0
  for (const page of Array.isArray(extraction?.pages) ? extraction.pages : []) {
    for (const block of Array.isArray(page.blocks) ? page.blocks : []) {
      if (!isPublicationFormulaExclusion(block) && includeBlock(block, page.page) && blockReviewState(block, manifest).needsReview) count++
    }
  }
  return count
}

export function extractionBlocks(extraction) {
  const manifest = extractionAssetManifest(extraction)
  return (Array.isArray(extraction?.pages) ? extraction.pages : []).flatMap(page =>
    (Array.isArray(page.blocks) ? page.blocks : []).flatMap((block, index) => {
      if (isPublicationFormulaExclusion(block)) return []
      return [{ ...block,
        page: Number(block.page || page.page), width: block.width || page.width, height: block.height || page.height,
        coordinateUnit: page.coordinateUnit, method: blockMethod(block, page),
        key: `${page.page}:${block.id || index}`,
        text: String(block.cleanText || block.rawText || block.text || ''),
        rejected: block.quality === 'rejected' || block.indexed !== true,
        ...blockReviewState(block, manifest),
      }]
    }))
}

export function extractionSourceLabel(method, ocrLabel = 'OCR') {
  return {
    ocr: ocrLabel,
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

export function confidenceLabel(value) {
  return typeof value === 'number' && Number.isFinite(value) && value >= 0 && value <= 1 ? `${Math.round(value * 100)}%` : '未提供'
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
    code: '代码', figure: '图片', image: '图片', bullet: '列表', markdown: '格式化文字', authors: '作者', meta: '文档信息' }[value] || '文字块'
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
