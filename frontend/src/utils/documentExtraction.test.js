import test from 'node:test'
import assert from 'node:assert/strict'
import { confidenceLabel, extractionBlocks, extractionStatus, extractionQualityLabel, extractionBlockTypeLabel, extractionSourceLabel, extractionMediaLabel, extractionReviewCount, isLocalImageScanReview } from './documentExtraction.js'

test('unprocessed and partial reports cannot be presented as a successful extraction', () => {
  assert.equal(extractionStatus(null).type, 'info')
  assert.equal(extractionStatus({ status: 'not_processed', report: null }).label, '尚未清洗')
  assert.equal(extractionStatus({ status: 'ok', report: { partial: true } }).label, '部分完成')
  assert.equal(extractionStatus({ status: 'ok', report: { truncated: true } }).type, 'warning')
  assert.equal(extractionStatus({ status: 'failed' }).type, 'danger')
  assert.equal(extractionStatus({ status: 'failed', report: { partial: true } }).type, 'danger')
  assert.equal(extractionStatus({ status: 'empty', report: { partial: true } }).label, '暂无可检索正文，需核对')
  assert.equal(extractionStatus({ status: 'ok', report: { partial: false } }).type, 'success')
})

test('an official DeepSeek page keeps its source label when a recognized block is reviewed', () => {
  const [block] = extractionBlocks({ pages: [{ page: 1, method: 'deepseek_ocr', blocks: [
    { id: 'formula-1', quality: 'recognized', indexed: true },
  ] }] })
  assert.equal(block.method, 'deepseek_ocr')
  assert.equal(extractionSourceLabel(block.method), 'DeepSeek 官方 OCR')
  assert.equal(extractionSourceLabel('ocr', '高精度扫描'), '高精度扫描')
})

test('a saved multimodal review identifies an accepted block without reopening it for review', () => {
  const [block] = extractionBlocks({ pages: [{ page: 1, method: 'ocr', blocks: [
    { id: 'p1-text', type: 'para', quality: 'accepted', indexed: true, latexMessage: '已多模态核对' },
  ] }] })
  assert.equal(extractionMediaLabel(block), '已多模态核对')
  assert.equal(block.needsReview, false)
})

const localScanHash = '6'.repeat(64)
const localScanSrc = `assets/${localScanHash}.png`
const localScanAsset = { name: localScanSrc, sha256: localScanHash, mediaType: 'image/png', bytes: 64 }
const localScanMessage = '本地高精度扫描：high-quality-v2；结果：needs_review；合格块：2；待核对块：1'
const localScanParent = { id: 'synthetic-figure', type: 'figure', src: localScanSrc, quality: 'non_text', indexed: false,
  markdown: `![合成原图](${localScanSrc})` }
const localScanMarker = { id: 'synthetic-figure-local-scan', type: 'para', src: localScanSrc, quality: 'accepted', indexed: true,
  cleanText: '已收录的合成片段', latexMessage: localScanMessage,
  presentation: { placement: 'annotation', sourceRef: `local-scan:high-quality-v2:${localScanSrc}` } }

test('indexed Word image scans with partial results enter review without discarding accepted text', () => {
  const blocks = Array.from({ length: 23 }, (_, index) => {
    const id = `image-${index}`
    return [{ ...localScanParent, id }, { ...localScanMarker, id: `${id}-local-scan` }]
  }).flat()
  const artifact = { pages: [{ page: 1, coordinateUnit: 'chapter', blocks }], assets: [localScanAsset] }
  const pending = extractionBlocks(artifact).filter(row => row.needsReview)
  assert.equal(extractionReviewCount(artifact), 23)
  assert.equal(pending.length, 23)
  assert.ok(pending.every(row => row.localImageScanReview && row.indexed && !row.rejected))
  assert.equal(pending[0].text, localScanMarker.cleanText)
  assert.equal(extractionMediaLabel(pending[0]), '图片文字待核对')
})

test('image scan review requires its exact result, unique same-page parent, and approved PNG', () => {
  assert.equal(isLocalImageScanReview(localScanMarker), true)
  for (const patch of [
    { type: 'text' }, { id: 'other' }, { src: 'unverified.png' },
    { presentation: { sourceRef: `local-scan:other-profile:${localScanSrc}` } },
    { latexMessage: localScanMessage.replace('needs_review', 'needs_reviews') },
    { latexMessage: localScanMessage.replace('needs_review', 'accepted') },
    { quality: 'review_original' }, { quality: 'review_excluded' },
    { latexMessage: `${localScanMessage}；已人工核对` },
    { latexMessage: `${localScanMessage}；已保留原图与已收录文字` },
  ]) assert.equal(isLocalImageScanReview({ ...localScanMarker, ...patch }), false)

  const unindexed = { ...localScanMarker, indexed: false, quality: 'local_scan_review', cleanText: '' }
  const correct = { page: 1, blocks: [localScanParent, unindexed] }
  assert.equal(extractionReviewCount({ pages: [correct], assets: [localScanAsset] }), 1)
  for (const artifact of [
    { pages: [correct] },
    { pages: [correct], assets: [{ ...localScanAsset, mediaType: 'image/jpeg' }] },
    { pages: [{ page: 1, blocks: [localScanParent] }, { page: 2, blocks: [unindexed] }], assets: [localScanAsset] },
    { pages: [{ page: 1, blocks: [localScanParent, { ...localScanParent }, unindexed] }], assets: [localScanAsset] },
    { pages: [{ page: 1, blocks: [{ ...localScanParent, id: 'other-figure' }, unindexed] }], assets: [localScanAsset] },
    { pages: [{ page: 1, blocks: [localScanParent, unindexed, { ...unindexed }] }], assets: [localScanAsset] },
    { pages: [{ page: 1, blocks: [localScanParent, { ...unindexed, presentation: null }] }], assets: [localScanAsset] },
  ]) {
    assert.ok(extractionBlocks(artifact).filter(row => row.id === unindexed.id).every(row => !row.localImageScanReview && !row.needsReview))
  }
})

test('EPUB code candidates can only be reviewed against their own recorded parent image', () => {
  const candidate = { ...localScanMarker, type: 'code', quality: 'local_scan_review', indexed: false,
    presentation: { placement: 'block', sourceRef: 'local-scan:epub-image-v1:' + localScanSrc } }
  const blocks = [localScanParent, candidate]
  const row = extractionBlocks({ assets: [localScanAsset], pages: [{ page: 1, blocks }] })[1]
  assert.equal(row.localImageScanReview, true)
  assert.equal(extractionMediaLabel(row), '图片代码待核对')
  assert.equal(row.needsReview, true)
  assert.equal(extractionSourceLabel(row.method), '本地图片识别')
  assert.equal(extractionBlocks({ assets: [], pages: [{ page: 1, blocks }] })[1].needsReview, false)
  assert.equal(isLocalImageScanReview({ ...candidate, presentation: localScanMarker.presentation }), false)
})

test('saved formula agreements and cloud reviews are labeled as automatic reviews', () => {
  const message = '已通过重新识别一致性核对'
  const cloud = '已由云端模型对照原图核对'
  const confirmed = { type: 'formula', quality: 'accepted', indexed: true, latexStatus: 'recognized' }
  const rows = extractionBlocks({ pages: [{ page: 1, blocks: [
    { ...confirmed, latexMessage: message },
    { ...confirmed, latexMessage: '合成原识别记录；' + message },
    { ...confirmed, latexMessage: '合成原识别记录' + message },
    { ...confirmed, latexStatus: 'needs_review', latexMessage: message },
    { ...confirmed, latexMessage: cloud },
    { ...confirmed, latexMessage: '合成原识别记录；' + cloud },
  ] }] })
  assert.deepEqual(rows.map(extractionMediaLabel), [
    '公式已自动核对', '公式已自动核对', '视觉识别已保存', '公式转写待核对', '公式已自动核对', '公式已自动核对',
  ])
  assert.deepEqual(rows.map(block => block.needsReview), [false, false, false, true, false, false])
})

test('a DeepSeek report labels fallback and reused blocks and retains other sources', () => {
  const blocks = extractionBlocks({ pages: [
    { page: 1, method: 'deepseek_ocr', blocks: [
      { id: 'table-1', quality: 'accepted', indexed: true },
      { id: 'code-2-vision-fallback', quality: 'accepted', indexed: true },
    ] },
    { page: 2, method: 'deepseek_ocr', blocks: [
      { id: 'text-1-reused-published', quality: 'accepted', indexed: true },
      { id: 'formula-2-vision-fallback-reused-published', quality: 'recognized', indexed: true },
    ] },
    { page: 3, method: 'ocr', blocks: [{ id: 'text-1', quality: 'accepted', indexed: true }] },
  ] })
  assert.deepEqual(blocks.map(block => extractionSourceLabel(block.method, '高精度扫描')),
    ['DeepSeek 官方 OCR', '多模态补读', '复用已发布识别', '复用已发布识别', '高精度扫描'])
  assert.ok(blocks.every(block => !block.rejected))
})

test('accepted and rejected blocks both retain original evidence, coordinates and confidence', () => {
  const blocks = extractionBlocks({ text: 'not rendered as one document', pages: [{ page: 2, width: 1000, height: 2000, coordinateUnit: 'px', method: 'ocr', blocks: [
    { id: 'accepted', rawText: '合成 原始', cleanText: '合成原始', indexed: true, quality: 'accepted', confidence: .95, rect: [10, 20, 30, 40] },
    { id: 'rejected', rawText: '合成低质量', cleanText: '', indexed: false, quality: 'rejected', confidence: .2 },
    { id: 'unknown', rawText: '合成未知' },
  ] }] })
  assert.deepEqual(blocks.map(b => b.rejected), [false, true, true])
  assert.deepEqual(blocks.map(b => b.text), ['合成原始', '合成低质量', '合成未知'])
  assert.equal(blocks[0].rawText, '合成 原始')
  assert.equal(blocks[0].width, 1000)
  assert.equal(blocks[0].coordinateUnit, 'px')
  assert.deepEqual(blocks[0].rect, [10, 20, 30, 40])
  assert.equal(confidenceLabel(blocks[0].confidence), '95%')
  for (const value of [null, undefined, NaN, -1, 2, '0.9']) assert.equal(confidenceLabel(value), '未提供')
  assert.equal(confidenceLabel(0), '0%')
  assert.equal(extractionQualityLabel('page_furniture'), '重复页眉或页脚（已排除）')
  assert.equal(extractionQualityLabel('ocr_required'), '扫描页需要 OCR 识别')
  assert.equal(extractionQualityLabel('deepseek_ocr_truncated'), 'DeepSeek 的单页输出不完整')
  assert.equal(extractionBlockTypeLabel('code'), '代码')
})

test('review filtering separates preserved images from content that needs checking', () => {
  const hash = 'a'.repeat(64)
  const src = `assets/${hash}.png`
  const image = { type: 'figure', indexed: false, src, markdown: `<img src="${src}" alt="合成原图">` }
  const pages = [{ page: 1, blocks: [
    { ...image, id: 'photo', quality: 'non_text' },
    { ...image, id: 'description', quality: 'vision_uncertain' },
    { ...image, id: 'question', quality: 'vision_uncertain', presentation: { questionText: '合成待核对题目' } },
    { ...image, id: 'missing', src: `assets/${'b'.repeat(64)}.png`, quality: 'non_text' },
    { ...image, id: 'formula', type: 'formula', quality: 'non_text', latexStatus: 'needs_review' },
    { id: 'table', type: 'table', indexed: false, quality: 'low_confidence', cleanText: '合成表格' },
    { id: 'ocr', type: 'para', indexed: false, quality: 'local_scan_review' },
    { id: 'heading', type: 'para', indexed: false, quality: 'page_furniture' },
    { id: 'decoration', type: 'para', indexed: false, quality: 'review_decorative', cleanText: '合成装饰碎片' },
    { id: 'picture-fragment', type: 'para', indexed: false, quality: 'review_in_original_image', cleanText: '合成图片内文字' },
    { id: 'blank-heading', type: 'heading', indexed: false, quality: 'review_scan_artifact', cleanText: 'Y' },
    { id: 'separator', type: 'page_break', indexed: false },
  ] }]
  const rows = extractionBlocks({ pages, assets: [{ name: src, sha256: hash, mediaType: 'image/png', bytes: 64 }] })
  assert.deepEqual(rows.filter(row => row.originalImageOnly).map(row => row.id), ['photo', 'description'])
  assert.deepEqual(rows.filter(row => row.needsReview).map(row => row.id), ['question', 'missing', 'formula', 'table', 'ocr'])
  assert.equal(rows.find(row => row.id === 'decoration').rejected, true)
  assert.equal(extractionQualityLabel('review_decorative'), '已归入装饰原图')
  assert.equal(extractionQualityLabel('review_in_original_image'), '已随原图保留')
  assert.equal(extractionQualityLabel('review_scan_artifact'), '原文区域无可辨认字符')
  assert.equal(rows[0].rejected, true)
  assert.equal(extractionMediaLabel(rows[0]), '原图保留')
  assert.equal(extractionMediaLabel(rows[3]), '原图不可用')
  assert.equal(extractionBlocks({ pages })[0].originalImageOnly, true)
  assert.equal(extractionBlocks({ pages, assets: [] })[0].originalImageOnly, false)
})
