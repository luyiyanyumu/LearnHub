package org.dyh.learnhub.service;

import org.dyh.learnhub.service.DocumentIngestionService.Block;
import org.dyh.learnhub.service.DocumentIngestionService.Extraction;
import org.dyh.learnhub.service.DocumentIngestionService.QualityReport;
import org.springframework.util.StringUtils;

import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Derives the visible cleaning status of a saved report without changing its evidence or revision. */
final class DocumentCleaningStatus {
    private static final Pattern HISTORICAL_PAGE_NOTICE = Pattern.compile(
            "第 [1-9]\\d* 页(?: DeepSeek OCR 的识别内容或版面坐标待核对"
                    + "|部分 OCR 块因 (?:low_confidence|garbled|empty) 未进入索引"
                    + "|存在未通过质量门槛的块：(?:low_confidence|garbled|empty)"
                    + "|有(?:结构化 OCR|多模态模型) ?块未通过文字质量校验"
                    + "|已补回版面解析遗漏的 OCR 行"
                    + "|表格结构已对照原文(?:修正|核对)"
                    + "| OCR：ocr_text_only: formulas and table semantics are not reconstructed)");
    private static final Pattern REUSED_PAGE_NOTICE = Pattern.compile(
            "已复用同一原件中第 [1-9]\\d* 页已发布的识别结果");
    private static final Pattern REPEATED_FURNITURE_NOTICE = Pattern.compile(
            "已排除 [1-9]\\d* 个跨页重复的页眉/页脚候选，原始块保留在报告中");
    private static final Pattern OFFICE_MEDIA_NOTICE = Pattern.compile(
            "区域 ([A-Za-z0-9._-]{1,250})(?:：[^\\r\\n]+| 由视觉档案「[^\\r\\n]+)");
    private static final Set<String> LOCAL_REVIEW_NOTICES = Set.of(
            "本地图片扫描仍有需核对或请求失败区域，已保留合格文字与原图",
            "图片本地扫描含未通过质量检查的文字，旧正文和原图保留");
    private static final Set<String> INFORMATIONAL_NOTICES = Set.of(
            "OCR 仅支持基础段落和简单分栏；标题层级、复杂表格、图表及公式请核对原文",
            "结构化 OCR 公式转写需核对，核对前不纳入检索",
            "多模态模型 公式转写需核对，核对前不纳入检索",
            "本次要求 Office 图片使用高精度扫描：" + DocumentStructureClient.PROFILE,
            "本次要求 EPUB 插图使用本地 OCR：" + EpubImageOcr.PROFILE);
    private static final Set<String> NON_REVIEWABLE_FORMULA = Set.of("empty", "page_furniture", "superseded_by_formula");
    private static final Set<String> NON_REVIEWABLE_TEXT = Set.of(
            "accepted", "legacy", "recognized", "empty", "non_text", "page_furniture", "superseded_by_formula");
    private static final Set<String> ORIGINAL_IMAGE_QUALITIES = Set.of(
            "non_text", "empty", "vision_unavailable", "vision_uncertain", "pending", "failed");

    private DocumentCleaningStatus() { }

    static boolean mayClearPartial(QualityReport report, int completedPages) {
        return report.partial() && !report.truncated() && report.totalPages() > 0
                && report.processedPages() == report.totalPages() && completedPages == report.totalPages()
                && report.rejectedPages() == 0 && report.warnings() != null
                && report.warnings().stream().allMatch(notice -> isHistoricalNotice(notice)
                    || notice != null && OFFICE_MEDIA_NOTICE.matcher(notice).matches());
    }

    private static boolean isHistoricalNotice(String notice) {
        return notice != null && (INFORMATIONAL_NOTICES.contains(notice) || LOCAL_REVIEW_NOTICES.contains(notice) || HISTORICAL_PAGE_NOTICE.matcher(notice).matches()
                || REUSED_PAGE_NOTICE.matcher(notice).matches() || REPEATED_FURNITURE_NOTICE.matcher(notice).matches());
    }

    static QualityReport currentReport(Extraction extraction, Predicate<String> hasAsset) {
        var report = extraction.report();
        if (!report.partial() || !"ok".equals(extraction.status()) || StringUtils.hasText(extraction.error())
                || !mayClearPartial(report, extraction.completedPages())) return report;
        var local = DocumentMediaProcessor.localScanProgress(extraction);
        if (local.requested() && local.completed() < local.regions()) return report;
        if (report.warnings().stream().anyMatch(LOCAL_REVIEW_NOTICES::contains)
                && (!local.requested() || local.regions()==0)) return report;

        var blocks = extraction.pages().stream().flatMap(page -> page.blocks().stream()).toList();
        boolean pending = blocks.stream().anyMatch(block ->
                formulaNeedsReview(block) || otherNeedsReview(block, hasAsset)
                        || missingRetainedImage(block, hasAsset));
        if (pending) return report;

        var officeNotices = report.warnings().stream().filter(notice -> !isHistoricalNotice(notice)).toList();
        if (!officeNotices.isEmpty()) {
            // Regional notices are historical only after the corresponding Office pass settled all of its originals.
            if (!local.requested() || local.regions() == 0) return report;
            var retained = blocks.stream().filter(DocumentMediaProcessor::officeScanRegion)
                    .filter(block -> hasAsset.test(block.src())).map(Block::id).collect(Collectors.toSet());
            for (String notice : officeNotices) {
                var region = OFFICE_MEDIA_NOTICE.matcher(notice);
                if (!region.matches() || !retained.contains(region.group(1))) return report;
            }
        }

        return new QualityReport(report.totalPages(), report.processedPages(), report.ocrPages(), report.rejectedPages(),
                report.meanConfidence(), report.warnings(), report.truncated(), false);
    }

    static boolean formulaNeedsReview(Block block) {
        return !DocumentBlockReview.isResolved(block) && "formula".equals(block.type())
                && ("needs_review".equals(block.latexStatus())
                || !block.indexed() && !NON_REVIEWABLE_FORMULA.contains(String.valueOf(block.quality())));
    }

    private static boolean missingRetainedImage(Block block, Predicate<String> hasAsset) {
        return DocumentBlockReview.isFigure(block) && (block.indexed() || DocumentBlockReview.ORIGINAL.equals(block.quality()))
                && block.src() != null && block.src().startsWith("assets/") && !hasAsset.test(block.src());
    }

    static boolean otherNeedsReview(Block block, Predicate<String> hasAsset) {
        if (DocumentMediaProcessor.localScanNeedsReview(block)) return true;
        if (DocumentBlockReview.isResolved(block) || "formula".equals(block.type()) || "page_break".equals(block.type())
                || block.indexed()) return false;
        if ("needs_review".equals(block.latexStatus()) || "uncertain_formula".equals(block.quality())) return true;
        String source = block.src();
        if (DocumentBlockReview.isFigure(block) && source != null) {
            boolean available = hasAsset.test(source);
            if (source.startsWith("assets/") && !available) return true;
            if (available && ORIGINAL_IMAGE_QUALITIES.contains(String.valueOf(block.quality()))
                    && !StringUtils.hasText(block.rawText()) && !StringUtils.hasText(block.cleanText())
                    && !StringUtils.hasText(block.latex())
                    && (block.presentation() == null || !StringUtils.hasText(block.presentation().questionText()))) return false;
        }
        return !NON_REVIEWABLE_TEXT.contains(String.valueOf(block.quality()));
    }
}
