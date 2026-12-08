package org.dyh.learnhub.service;

import org.dyh.learnhub.service.DocumentIngestionService.Block;
import org.dyh.learnhub.service.DocumentIngestionService.Extraction;
import org.dyh.learnhub.service.DocumentIngestionService.Page;
import org.dyh.learnhub.service.DocumentIngestionService.Presentation;
import org.dyh.learnhub.service.DocumentIngestionService.QualityReport;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DocumentCleaningStatusTest {
    private static final String ASSET = "assets/" + "a".repeat(64) + ".png";
    private static final String LAYOUT_NOTICE = "第 1 页 DeepSeek OCR 的识别内容或版面坐标待核对";

    @Test void fullCoverageWithOnlyHistoricalNoticesAndVerifiedOriginalImagesIsComplete() {
        var report = report(List.of(LAYOUT_NOTICE, "已复用同一原件中第 1 页已发布的识别结果",
                "第 1 页部分 OCR 块因 low_confidence 未进入索引",
                "第 1 页有结构化 OCR 块未通过文字质量校验",
                "第 1 页有多模态模型块未通过文字质量校验"));
        var extraction = extraction(report,
                block("figure", "", "failed", false, ASSET, null),
                block("para", "Synthetic discarded fragment", DocumentBlockReview.EXCLUDED, false, null, null));

        var current = DocumentCleaningStatus.currentReport(extraction, ASSET::equals);

        assertTrue(report.partial());
        assertFalse(current.partial());
        assertEquals(report.warnings(), current.warnings());
        assertSame(report, DocumentCleaningStatus.currentReport(extraction, source -> false),
                "An unavailable original image remains unresolved");
    }

    @Test void currentTextFormulaAndImageProblemsKeepTheReportPartial() {
        var report = report(List.of(LAYOUT_NOTICE));
        for (var block : List.of(
                block("para", "Synthetic low confidence text", "low_confidence", false, null, null),
                block("formula", "", "non_text", false, null, "needs_review"),
                block("figure", "Synthetic label to verify", "vision_uncertain", false, ASSET, null),
                block("figure", "", "failed", false, null, null))) {
            assertSame(report, DocumentCleaningStatus.currentReport(extraction(report, block), ASSET::equals), block.type());
        }
        var retainedImage = block("figure", "", DocumentBlockReview.ORIGINAL, false, ASSET, null);
        assertSame(report, DocumentCleaningStatus.currentReport(extraction(report, retainedImage), source -> false));
    }

    @Test void resolvedLowConfidenceBlocksLeaveTheirQualityNoticesInACompleteReport() {
        var notices = List.of(
                "第 1 页存在未通过质量门槛的块：low_confidence",
                "第 2 页存在未通过质量门槛的块：low_confidence",
                "第 3 页存在未通过质量门槛的块：low_confidence");
        var report = new QualityReport(3, 3, 3, 0, null, notices, false, true);

        for (int resolved = 0; resolved <= 3; resolved++) {
            var pages = new ArrayList<Page>();
            for (int number = 1; number <= 3; number++) {
                var body = block(number, "para", "Synthetic accepted text", "accepted", true, null, null);
                var candidate = block(number, "para", "Synthetic fragment", "low_confidence", false, null, null);
                if (number <= resolved) candidate = DocumentBlockReview.exclude(candidate, null);
                pages.add(new Page(number, 100, 150, "pt", "ocr", List.of(body, candidate)));
            }
            var extraction = new Extraction("ok", "", 0, null, "a".repeat(64),
                    DocumentIngestionService.PIPELINE_VERSION, List.copyOf(pages), report);

            var current = DocumentCleaningStatus.currentReport(extraction, source -> false);

            assertEquals(resolved < 3, current.partial());
            assertEquals(notices, current.warnings());
        }
    }

    @Test void gapsTruncationAndUnresolvedMediaNoticesAreNotTreatedAsHistory() {
        assertFalse(DocumentCleaningStatus.mayClearPartial(new QualityReport(2, 1, 0, 0, null, List.of(), false, true), 1));
        assertFalse(DocumentCleaningStatus.mayClearPartial(new QualityReport(1, 1, 0, 1, null, List.of(), false, true), 1));
        assertFalse(DocumentCleaningStatus.mayClearPartial(new QualityReport(1, 1, 0, 0, null, List.of(), true, true), 1));

        var missingPage = new QualityReport(2, 2, 0, 0, null, List.of(LAYOUT_NOTICE), false, true);
        assertSame(missingPage, DocumentCleaningStatus.currentReport(extraction(missingPage), ASSET::equals));
        var timedOut = report(List.of("图片处理超时或未完成，剩余区域待处理；再次处理可复用缓存继续"));
        assertSame(timedOut, DocumentCleaningStatus.currentReport(extraction(timedOut), ASSET::equals));
        var localScan = report(List.of("本次要求 Office 图片使用高精度扫描：" + DocumentStructureClient.PROFILE));
        var originalImage = block("figure", "", "non_text", false, ASSET, null);
        assertSame(localScan, DocumentCleaningStatus.currentReport(extraction(localScan, originalImage), ASSET::equals));
    }

    @Test void officeRegionWarningsAreHistoricalOnlyForCompletedScansWithTheirOriginalImage() {
        var source = block("figure", "", "vision_uncertain", false, ASSET, null);
        String parent = source.id();
        String localNotice = "本次要求 Office 图片使用高精度扫描：" + DocumentStructureClient.PROFILE;
        String mediaNotice = "区域 " + parent + "：视觉识别未完成，原图保留";
        var report = report(List.of(localNotice, mediaNotice));
        var marker = localMarker(parent, "needs_review");
        assertTrue(DocumentCleaningStatus.otherNeedsReview(marker, ASSET::equals));
        assertSame(report, DocumentCleaningStatus.currentReport(extraction(report, source, marker), ASSET::equals));
        assertSame(report, DocumentCleaningStatus.currentReport(extraction(report, source, localMarker(parent, "request_failed")), ASSET::equals));
        assertSame(report, DocumentCleaningStatus.currentReport(extraction(report, source), ASSET::equals));

        var kept = DocumentBlockReview.keepImage(marker, ASSET);
        assertFalse(DocumentCleaningStatus.currentReport(extraction(report, source, kept), ASSET::equals).partial());
        assertSame(report, DocumentCleaningStatus.currentReport(extraction(report, source, kept), ignored -> false));
        var unrelated = report(List.of(localNotice, mediaNotice, "区域 absent：图片区域仍待处理"));
        assertSame(unrelated, DocumentCleaningStatus.currentReport(extraction(unrelated, source, kept), ASSET::equals));
        var accessFailure = report(List.of(localNotice, mediaNotice, "源文件无法读取"));
        assertSame(accessFailure, DocumentCleaningStatus.currentReport(extraction(accessFailure, source, kept), ASSET::equals));
    }

    private static Block localMarker(String parent, String outcome) {
        return new Block(parent + "-local-scan", "para", "Known image text", "Known image text", 1,
                null, 100, 150, .99, "accepted", true, 0, 16, 0, ASSET, null, null,
                "；结果：" + outcome + "；尝试次数：1", null, -1, -1,
                new Presentation(null, "annotation", null, null, null, "local-scan:" + DocumentStructureClient.PROFILE + ":" + ASSET));
    }

    private static QualityReport report(List<String> warnings) {
        return new QualityReport(1, 1, 1, 0, null, warnings, false, true);
    }

    private static Extraction extraction(QualityReport report, Block... additional) {
        var body = block("para", "Synthetic accepted text", "accepted", true, null, null);
        var blocks = new ArrayList<>(List.of(body));
        blocks.addAll(List.of(additional));
        var page = new Page(1, 100, 150, "pt", "deepseek_ocr", List.copyOf(blocks));
        return new Extraction("ok", body.cleanText(), body.cleanText().length(), null, "a".repeat(64),
                DocumentIngestionService.DEEPSEEK_OCR_PIPELINE_VERSION, List.of(page), report);
    }

    private static Block block(String type, String text, String quality, boolean indexed, String source, String latexStatus) {
        return block(1, type, text, quality, indexed, source, latexStatus);
    }

    private static Block block(int page, String type, String text, String quality, boolean indexed, String source, String latexStatus) {
        return new Block(type + '-' + quality, type, text, text, page, null, 100, 150, null, quality,
                indexed, indexed ? 0 : -1, indexed ? text.length() : -1, 0, source, null, latexStatus, null);
    }
}
