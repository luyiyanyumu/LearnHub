package org.dyh.learnhub.service;

import org.dyh.learnhub.ai.ModelUsageRun;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import jakarta.annotation.PreDestroy;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.util.HtmlUtils;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PrimitiveIterator;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/** Bounded page ingestion. Configured structured scans cover every page, independently of native text layers. */
@Service
public class DocumentIngestionService {
    private static final Logger log = LoggerFactory.getLogger(DocumentIngestionService.class);
    public static final String PIPELINE_VERSION = "document-ingestion-v3-layout";
    public static final String LEGACY_STRUCTURED_PIPELINE_VERSION = "document-ingestion-v4-structure";
    public static final String LEGACY_HQ_PIPELINE_VERSION = "document-ingestion-v5-scan-hq";
    public static final String STRUCTURED_PIPELINE_VERSION = "document-ingestion-v5-scan-hq2";
    public static final String VISION_PIPELINE_VERSION = "document-ingestion-v6-vision";
    public static final String DEEPSEEK_OCR_PIPELINE_VERSION = "document-ingestion-v7-deepseek-ocr";
    public static final String DEEPSEEK_OCR_METHOD = "deepseek_ocr";
    private static final String DEEPSEEK_OCR_TRUNCATED = "deepseek_ocr_truncated";
    private static final String DEEPSEEK_HALF_REPAIR_NOTICE = " 页 DeepSeek OCR 上下半页补扫";
    static final int MAX_OCR_PAGES = 20;
    static final double MIN_CONFIDENCE = 0.65;
    private static final long MAX_RASTER_FILE_BYTES = 64L * 1024 * 1024;
    private static final long MAX_PAGE_PIXELS = 12_000_000;
    private static final long MAX_TOTAL_PIXELS = 80_000_000;
    private static final int MAX_OCR_SIDE = 10_000;
    private static final int MAX_OCR_IMAGE_BYTES = 12 * 1024 * 1024;
    private static final int MAX_WARNINGS = 200;
    private static final int PDF_DPI = 300;
    private static final int STRUCTURED_PDF_DPI = 300;
    private static final long STRUCTURED_TIMEOUT_MS = 600_000;
    private static final int DEEPSEEK_PDF_BATCH_PAGES = 60;
    static final int DEEPSEEK_MAX_AUTO_RETRIES = 3;
    private static final int DEEPSEEK_MAX_SPLIT_DEPTH = 6;
    private static final int DEEPSEEK_MIN_STRIP_PIXELS = 24;
    private static final double DEEPSEEK_MIN_STRIP_POINTS = 8;
    private static final Set<String> IMAGES = Set.of("png", "jpg", "jpeg", "tif", "tiff", "bmp", "gif", "webp");
    private static final Set<String> DEEPSEEK_OFFICE = Set.of("doc", "docx", "ppt", "pptx");
    private static final String BASIC_OCR_NOTICE = "OCR 仅支持基础段落和简单分栏；标题层级、复杂表格、图表及公式请核对原文";
    private static final String ADAPTIVE_DPI_NOTICE = "页 OCR 自适应渲染至 ";
    private static final Pattern PAGE_NOTICE = Pattern.compile("^第 (\\d{1,9}) 页.*");
    private static final String LEGACY_STRUCTURE_CAPACITY = "累计抽取结构达到 ";
    private static final String LEGACY_CAPACITY_BOUNDARY_SUFFIX = "-legacy-capacity-boundary";
    private static final Set<String> NON_INDEXED_QUALITIES = Set.of("non_text", "empty", "page_furniture", "superseded_by_formula");
    private final PdfLayoutExtractor layout;
    private final DocumentOcrClient ocr;
    private final DocumentStructureClient structure;
    private final DocumentVisionClient vision;
    private final DocumentDeepSeekOcrClient deepSeekOcr;
    private OcrModelRouting ocrRouting;
    private final long timeoutMillis;
    private final long deepSeekPdfRequestBytes;
    private final Semaphore slots = new Semaphore(2);
    private final ExecutorService workers = Executors.newFixedThreadPool(2, task -> {
        Thread thread = new Thread(task, "document-ingestion"); thread.setDaemon(true); return thread;
    });
    private final Semaphore structuredSlot = new Semaphore(1);
    private final ExecutorService structuredWorker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "document-structured-ingestion"); thread.setDaemon(true); return thread;
    });
    private final Semaphore cloudSlot = new Semaphore(1);
    private final ExecutorService cloudWorker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "document-cloud-ingestion"); thread.setDaemon(true); return thread;
    });

    public static boolean isCurrentPipeline(String version) {
        return PIPELINE_VERSION.equals(version) || isCurrentStructuredPipeline(version);
    }

    public static boolean isCurrentStructuredPipeline(String version) {
        return STRUCTURED_PIPELINE_VERSION.equals(version) || VISION_PIPELINE_VERSION.equals(version)
                || DEEPSEEK_OCR_PIPELINE_VERSION.equals(version);
    }

    public static boolean isStructuredPipeline(String version) {
        return isCurrentStructuredPipeline(version) || LEGACY_STRUCTURED_PIPELINE_VERSION.equals(version)
                || LEGACY_HQ_PIPELINE_VERSION.equals(version);
    }

    public boolean prefersStructured(String ext) {
        return supports(ext) && structure != null && structure.configured();
    }

    public static boolean compatiblePipeline(String version, boolean structured) {
        return (structured ? STRUCTURED_PIPELINE_VERSION : PIPELINE_VERSION).equals(version);
    }

    static long maxSourceBytes(String extension) {
        return extension != null && IMAGES.contains(extension.toLowerCase(Locale.ROOT)) ? MAX_RASTER_FILE_BYTES : Long.MAX_VALUE;
    }

    static String sourceTooLargeMessage(long maxBytes) {
        return "源文件超过 " + (maxBytes / (1024 * 1024)) + " MiB 正文抽取上限，原件已保留，可拆分后抽取。";
    }

    @Autowired
    public DocumentIngestionService(PdfLayoutExtractor layout, DocumentOcrClient ocr, DocumentStructureClient structure,
                                     DocumentVisionClient vision, DocumentDeepSeekOcrClient deepSeekOcr) {
        this(layout, ocr, structure, vision, deepSeekOcr, DocumentDeepSeekOcrClient.MAX_FILE_BYTES);
    }

    public DocumentIngestionService(PdfLayoutExtractor layout, DocumentOcrClient ocr, DocumentStructureClient structure,
                                     DocumentVisionClient vision) {
        this(layout, ocr, structure, vision, null);
    }

    public DocumentIngestionService(PdfLayoutExtractor layout, DocumentOcrClient ocr, DocumentStructureClient structure) {
        this(layout, ocr, structure, null);
    }

    public DocumentIngestionService(PdfLayoutExtractor layout, DocumentOcrClient ocr) {
        this(layout, ocr, null);
    }

    @Autowired void setOcrModelRouting(OcrModelRouting routing) { this.ocrRouting = routing; }

    DocumentIngestionService(PdfLayoutExtractor layout, DocumentOcrClient ocr, long timeoutMillis) {
        this(layout, ocr, null, null, null, timeoutMillis, DocumentDeepSeekOcrClient.MAX_FILE_BYTES);
    }

    DocumentIngestionService(PdfLayoutExtractor layout, DocumentOcrClient ocr, DocumentStructureClient structure,
                             DocumentVisionClient vision, DocumentDeepSeekOcrClient deepSeekOcr, long deepSeekPdfRequestBytes) {
        this(layout, ocr, structure, vision, deepSeekOcr, 120000, deepSeekPdfRequestBytes);
    }

    private DocumentIngestionService(PdfLayoutExtractor layout, DocumentOcrClient ocr,
                                     DocumentStructureClient structure, DocumentVisionClient vision,
                                     DocumentDeepSeekOcrClient deepSeekOcr, long timeoutMillis, long deepSeekPdfRequestBytes) {
        if (deepSeekPdfRequestBytes <= 0 || deepSeekPdfRequestBytes > DocumentDeepSeekOcrClient.MAX_FILE_BYTES)
            throw new IllegalArgumentException("DeepSeek OCR PDF 请求上限无效");
        this.layout = layout;
        this.ocr = ocr;
        this.structure = structure;
        this.vision = vision;
        this.deepSeekOcr = deepSeekOcr;
        this.timeoutMillis = timeoutMillis;
        this.deepSeekPdfRequestBytes = deepSeekPdfRequestBytes;
    }

    @JsonPropertyOrder({"report", "completedPages", "limitReasons", "canResumeCharacterLimit"})
    public record Extraction(String status, String text, int chars, String error, String sourceSha256,
                             String pipelineVersion, List<Page> pages, QualityReport report, String markdown, String format) {
        public Extraction(String status, String text, int chars, String error, String sourceSha256,
                          String pipelineVersion, List<Page> pages, QualityReport report) {
            this(status, text, chars, error, sourceSha256, pipelineVersion, pages, report, text == null ? "" : text, "plain");
        }

        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        public int completedPages() { return DocumentIngestionService.completedPages(this); }

        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        public boolean canResumeCharacterLimit() { return DocumentIngestionService.canResumeCharacterLimit(this); }

        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        public List<DocumentExtractionLimits.Reason> limitReasons() { return DocumentExtractionLimits.fromWarnings(report.warnings()); }
    }
    public record Page(int page, double width, double height, String coordinateUnit, String method, List<Block> blocks, String label) {
        public Page(int page, double width, double height, String coordinateUnit, String method, List<Block> blocks) {
            this(page,width,height,coordinateUnit,method,blocks,null);
        }
    }
    /** Source presentation uses CSS pixels, independently of page geometry and image raster resolution. */
    public record Presentation(String groupId, String placement, Double widthPx, Double heightPx, String align, String sourceRef,
                               @JsonInclude(JsonInclude.Include.NON_NULL) String questionText) {
        public Presentation(String groupId, String placement, Double widthPx, Double heightPx, String align, String sourceRef) {
            this(groupId, placement, widthPx, heightPx, align, sourceRef, null);
        }
    }
    /** start/end are UTF-16 half-open offsets into Extraction.text; unindexed blocks use -1/-1. */
    public record Block(String id, String type, String rawText, String cleanText, int page, double[] rect,
                        double width, double height, Double confidence, String quality, boolean indexed,
                        int start, int end, int level, String src, String latex, String latexStatus,
                        String latexMessage, String markdown, int markdownStart, int markdownEnd, Presentation presentation) {
        public Block(String id, String type, String rawText, String cleanText, int page, double[] rect,
                     double width, double height, Double confidence, String quality, boolean indexed,
                     int start, int end, int level, String src, String latex, String latexStatus,
                     String latexMessage, String markdown, int markdownStart, int markdownEnd) {
            this(id,type,rawText,cleanText,page,rect,width,height,confidence,quality,indexed,start,end,level,src,latex,
                    latexStatus,latexMessage,markdown,markdownStart,markdownEnd,null);
        }
        public Block(String id, String type, String rawText, String cleanText, int page, double[] rect,
                     double width, double height, Double confidence, String quality, boolean indexed,
                     int start, int end, int level, String src, String latex, String latexStatus, String latexMessage) {
            this(id, type, rawText, cleanText, page, rect, width, height, confidence, quality, indexed,
                    start, end, level, src, latex, latexStatus, latexMessage, null, -1, -1);
        }
        public Block(String id, String type, String rawText, String cleanText, int page, double[] rect,
                     double width, double height, Double confidence, String quality, boolean indexed, int start, int end) {
            this(id, type, rawText, cleanText, page, rect, width, height, confidence, quality, indexed,
                    start, end, 0, null, null, null, null);
        }
    }
    public record QualityReport(int totalPages, int processedPages, int ocrPages, int rejectedPages,
                                Double meanConfidence, List<String> warnings, boolean truncated, boolean partial) { }
    public record Progress(String stage, int completedPages, int totalPages, int currentPage) { }

    interface PageObserver extends Consumer<Progress> {
        boolean pauseAtBoundary();
        default Map<Integer, Integer> deepSeekRetryAttempts() { return Map.of(); }
        default void recordDeepSeekRetry(int page, int attempts) { }
    }

    public static boolean isCompletedPage(Page page) {
        return !hasCharacterLimit(page) && !isDeepSeekTruncated(page) && ("blank".equals(page.method()) || page.blocks().stream().anyMatch(Block::indexed)
                || isVisionPicturePage(page, DocumentIngestionService::isRetainedVisionPicture)
                || page.blocks().stream().anyMatch(DocumentBlockReview::isInsertedImage)
                && isPicturePage(page, DocumentIngestionService::isRetainedVisionPicture)
                || page.blocks().stream().anyMatch(block -> "page_furniture".equals(block.quality()))
                && page.blocks().stream().allMatch(block -> "page_furniture".equals(block.quality())
                        || DocumentBlockReview.isPublishedFormulaExclusion(block)));
    }

    private static boolean isDeepSeekTruncated(Page page) {
        return page != null && DEEPSEEK_OCR_METHOD.equals(page.method()) && page.blocks().stream()
                .anyMatch(block -> DEEPSEEK_OCR_TRUNCATED.equals(block.quality()));
    }

    static boolean isLocatedVisionPicture(Block block) {
        return DocumentBlockReview.isFigure(block) && "non_text".equals(block.quality())
                && block.rect() != null && block.rect().length == 4
                && block.rect()[2] > block.rect()[0] && block.rect()[3] > block.rect()[1];
    }

    static boolean isRetainedVisionPicture(Block block) {
        return DocumentBlockReview.isInsertedImage(block)
                || isLocatedVisionPicture(block) && block.src() != null && block.src().matches("assets/[a-f0-9]{64}\\.png");
    }

    private static boolean isVisionPicturePage(Page page, java.util.function.Predicate<Block> picture) {
        return ("vision".equals(page.method()) || DEEPSEEK_OCR_METHOD.equals(page.method())) && isPicturePage(page, picture);
    }

    private static boolean isPicturePage(Page page, java.util.function.Predicate<Block> picture) {
        return page.blocks().stream().anyMatch(picture)
                && page.blocks().stream().allMatch(block -> picture.test(block) || "page_furniture".equals(block.quality())
                    || DocumentBlockReview.isPublishedFormulaExclusion(block)
                    || "markdown".equals(block.type()) && "non_text".equals(block.quality()));
    }

    private static boolean hasCharacterLimit(Page page) {
        return page.blocks().stream().anyMatch(block -> "character_limit".equals(block.quality()));
    }

    static boolean canResumeCharacterLimit(Extraction extraction) {
        var limits=extraction.report().warnings().stream().filter(DocumentExtractionLimits::isDocumentCapacity).toList();
        int legacyBoundary = legacyDeepSeekCapacityBoundary(extraction);
        return isCurrentPipeline(extraction.pipelineVersion())
                && !limits.isEmpty()
                && (legacyBoundary > 0 || extraction.pages().stream().anyMatch(DocumentIngestionService::hasCharacterLimit))
                && limits.stream().allMatch(warning -> DocumentExtractionLimits.isTextCapacity(warning)
                        || legacyBoundary > 0 && isLegacyStructureCapacity(warning));
    }

    private static boolean isLegacyStructureCapacity(String warning) {
        return warning != null && warning.startsWith(LEGACY_STRUCTURE_CAPACITY);
    }

    static int legacyDeepSeekCapacityBoundary(Extraction extraction) {
        if (!DEEPSEEK_OCR_PIPELINE_VERSION.equals(extraction.pipelineVersion()) || !extraction.report().truncated()
                || extraction.report().warnings().stream().noneMatch(DocumentIngestionService::isLegacyStructureCapacity)) return 0;
        var pdfPages = extraction.pages().stream().filter(page -> page.page() > 0 && page.page() <= extraction.report().totalPages()
                && "pt".equals(page.coordinateUnit()) && DEEPSEEK_OCR_METHOD.equals(page.method())).toList();
        // Old DeepSeek scans saved the accepted prefix of the last page, then stopped in physical order.
        // Once marked, the boundary remains identifiable even if a later batch has processed beyond it.
        return pdfPages.stream().filter(DocumentIngestionService::hasLegacyCapacityMarker).mapToInt(Page::page).max()
                .orElseGet(() -> pdfPages.stream().mapToInt(Page::page).max().orElse(0));
    }

    private static boolean hasLegacyCapacityMarker(Page page) {
        return page.blocks().stream().anyMatch(block -> legacyCapacityMarkerId(page.page()).equals(block.id())
                && "character_limit".equals(block.quality()));
    }

    private static String legacyCapacityMarkerId(int page) {
        return "p" + page + LEGACY_CAPACITY_BOUNDARY_SUFFIX;
    }

    private static Page markLegacyCapacityBoundary(Page page) {
        if (hasLegacyCapacityMarker(page)) return page;
        var blocks = new ArrayList<>(page.blocks());
        blocks.add(new Block(legacyCapacityMarkerId(page.page()), "markdown", "", "", page.page(), null,
                page.width(), page.height(), null, "character_limit", false, -1, -1));
        return new Page(page.page(), page.width(), page.height(), page.coordinateUnit(), page.method(), List.copyOf(blocks), page.label());
    }

    public static int completedPages(Extraction extraction) {
        int hiddenBoundary = legacyDeepSeekCapacityBoundary(extraction);
        return (int) extraction.pages().stream()
                .filter(page -> page.page() > 0 && page.page() <= extraction.report().totalPages() && page.page() != hiddenBoundary)
                .filter(DocumentIngestionService::isCompletedPage).mapToInt(Page::page).distinct().count();
    }

    public boolean supports(String ext) {
        String format = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
        return format.equals("pdf") || IMAGES.contains(format);
    }

    public static boolean supportsDeepSeekOcr(String ext) {
        String format = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
        return "pdf".equals(format) || "jfif".equals(format) || IMAGES.contains(format) || DEEPSEEK_OFFICE.contains(format);
    }

    static boolean isDeepSeekOffice(String ext) {
        return ext != null && DEEPSEEK_OFFICE.contains(ext.toLowerCase(Locale.ROOT));
    }

    public Extraction extract(Path path, String ext) {
        return extract(path, ext, prefersStructured(ext), null, null);
    }

    public Extraction extractStructured(Path path, String ext) {
        return extract(path, ext, true, null, null);
    }

    public Extraction extractWithVision(Path path, String ext, Extraction previous, Consumer<Progress> onProgress) {
        return extract(path, ext, Engine.VISION, previous, onProgress);
    }

    public Extraction extractWithDeepSeekOcr(Path path, String ext, Extraction previous, Consumer<Progress> onProgress) {
        return extract(path, ext, Engine.DEEPSEEK_OCR, previous, onProgress);
    }

    /** Resume only from verified results for this exact file. A run never exceeds its normal processing budgets. */
    public Extraction extract(Path path, String ext, boolean structured, Extraction previous, Consumer<Progress> onProgress) {
        return extract(path, ext, structured ? Engine.STRUCTURE : Engine.TEXT, previous, onProgress);
    }

    private Extraction extract(Path path, String ext, Engine engine, Extraction previous, Consumer<Progress> onProgress) {
        boolean structured = engine != Engine.TEXT;
        long budget = structured ? STRUCTURED_TIMEOUT_MS : timeoutMillis;
        State state = new State(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budget), engine, onProgress);
        if (state.deepSeekOcr() ? !supportsDeepSeekOcr(ext) : !supports(ext))
            return state.snapshot("unsupported", "该类型不支持所选数据清洗方式");
        if (engine == Engine.VISION) {
            var capabilities = vision == null ? Map.of() : vision.capabilities();
            if (!Boolean.TRUE.equals(capabilities.get("available"))) {
                Object reason = capabilities.get("reason");
                return state.snapshot("failed", reason instanceof String message && !message.isBlank()
                        ? message : "多模态识别模型未配置");
            }
        } else if (state.deepSeekOcr()) {
            if (deepSeekOcr == null) return state.snapshot("failed", "DeepSeek 官方 OCR 未配置");
        } else if (structured && (structure == null || !structure.configured())) {
            state.warn("结构化 OCR 服务未配置", false);
            return state.snapshot("failed", "结构化 OCR 服务未配置");
        }
        boolean cloud = engine == Engine.VISION || engine == Engine.DEEPSEEK_OCR;
        Semaphore permit = cloud ? cloudSlot : structured ? structuredSlot : slots;
        ExecutorService executor = cloud ? cloudWorker : structured ? structuredWorker : workers;
        String timeLimit = budget >= 1000 ? (budget / 1000) + " 秒" : budget + " 毫秒";
        String budgetNotice = "已达到 " + timeLimit + "任务预算；再次继续抽取可处理剩余页";
        if (!permit.tryAcquire()) {
            state.warn(cloud ? "已有资料正在云端识别，请稍后重试"
                    : structured ? "已有资料正在结构化抽取，请稍后重试" : "已有两个文档正在抽取，请稍后重抽正文", false);
            return state.snapshot("failed", "文档抽取服务繁忙");
        }
        Future<Extraction> future;
        try {
            future = executor.submit(ModelUsageRun.wrapCallable("资料正文抽取", () -> {
                try (var routedBatch = ocrRouting == null ? null : ocrRouting.pinBatch()) {
                    check(state);
                    state.pauseBoundary();
                    if (routedBatch != null) {
                        switch (engine) {
                            case TEXT -> ocr.configured();
                            case STRUCTURE -> structure.configured();
                            case DEEPSEEK_OCR -> deepSeekOcr.capabilities();
                            case VISION -> { }
                        }
                    }
                    state.progress("preparing", 0);
                    boolean pdf = "pdf".equalsIgnoreCase(ext);
                    if (!Files.isRegularFile(path)) throw new IllegalStateException("源文件缺失");
                    long maxBytes = state.deepSeekOcr() ? DocumentDeepSeekOcrClient.MAX_FILE_BYTES : maxSourceBytes(ext);
                    if (!(state.deepSeekOcr() && pdf) && Files.size(path) > maxBytes)
                        throw new IllegalStateException(sourceTooLargeMessage(maxBytes));
                    state.sourceSha256 = sourceHash(path, state);
                    Extraction baseline = previous != null && state.sourceSha256.equals(previous.sourceSha256())
                            && engine.pipeline.equals(previous.pipelineVersion()) ? previous : null;
                    if (state.deepSeekOcr()) deepSeekDocument(path, ext.toLowerCase(Locale.ROOT), state, baseline);
                    else if (pdf) pdf(path, state, baseline);
                    else image(path, state, baseline);
                    return state.snapshot(null, state.vision() && state.totalPages > 0 && state.completedPages == 0
                            && state.visionFailure != null ? state.visionFailure : null);
                } catch (ExtractionPaused paused) {
                    return state.snapshot(null, null);
                } catch (BudgetExceeded exceeded) {
                    state.warn(budgetNotice, true);
                    return state.snapshot(null, "文档抽取时间预算已耗尽");
                } catch (Exception failed) {
                    state.warn("文档抽取失败：" + safeMessage(failed), false);
                    return state.snapshot(null, safeMessage(failed));
                } finally { permit.release(); }
            }));
        } catch (RuntimeException unavailable) {
            permit.release(); state.warn("文档抽取服务已停止", false);
            return state.snapshot("failed", "文档抽取服务已停止");
        }
        try {
            return future.get(budget, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timedOut) {
            state.stopped = true; future.cancel(true);
            state.warn(budgetNotice, true);
            return state.snapshot(null, "文档抽取时间预算已耗尽");
        } catch (InterruptedException interrupted) {
            state.stopped = true; future.cancel(true); Thread.currentThread().interrupt();
            state.warn("文档抽取被中断，正文仅包含已完成的合格块", true);
            return state.snapshot(null, "文档抽取已中断");
        } catch (Exception failed) {
            state.stopped = true; future.cancel(true); state.warn("文档抽取执行失败", false);
            return state.snapshot(null, "文档抽取执行失败");
        }
    }

    private void pdf(Path path, State state, Extraction previous) throws Exception {
        try (PDDocument document = Loader.loadPDF(path.toFile())) {
            state.initialize(document.getNumberOfPages(), "pt", previous);
            String[] pageLabels=null;
            try {
                var labels=document.getDocumentCatalog().getPageLabels();
                if(labels!=null) pageLabels=labels.getLabelsByPageIndices();
            } catch(Exception invalidLabels) { state.warnOnce("PDF 页标签无法读取，保留文件物理页序号"); }
            PDFRenderer renderer = new PDFRenderer(document);
            var candidates = state.candidates();
            while (candidates.hasNext()) {
                check(state);
                state.pauseBoundary();
                int number = candidates.nextInt();
                state.progress("extracting", number);
                PDPage source = document.getPage(number - 1);
                var box = source.getCropBox();
                boolean sideways = Math.floorMod(source.getRotation(), 180) != 0;
                double width = sideways ? box.getHeight() : box.getWidth();
                double height = sideways ? box.getWidth() : box.getHeight();
                List<Block> blocks = List.of();
                String method = "text";
                try {
                    boolean blank = !source.hasContents() && source.getAnnotations().isEmpty();
                    boolean needsOcr = state.structured();
                    if (!state.structured()) {
                        PdfLayoutExtractor.PageLayout page = layout.extractPage(document, number);
                        check(state);
                        blocks = nativeBlocks(page, width, height);
                        blank = blank && blocks.isEmpty();
                        int nativeCharacters = page.blocks().stream().mapToInt(block -> meaningful(block.text())).sum();
                        needsOcr = nativeCharacters == 0 || (nativeCharacters < 120 && largeRaster(source));
                    }
                    if (blank) method = "blank";
                    else if (needsOcr) {
                        // A short header must never masquerade as the complete text of a scan.
                        blocks = requiredOcr(blocks);
                        if (state.ocrLimitReached()) return;
                        if (ocrAllowed(state)) {
                            int preferredDpi = state.structured() ? STRUCTURED_PDF_DPI : PDF_DPI;
                            int dpi = pdfOcrDpi(width, height, preferredDpi, state.maxPagePixels());
                            long pixels = pdfOcrPixels(width, height, dpi);
                            if (pixels > state.maxPagePixels()) {
                                state.warn("PDF 自适应降采样后仍超过单页像素或边长上限；请调整 PDF 页面尺寸", true);
                                throw new IllegalStateException("PDF 页面过大，无法安全渲染");
                            }
                            if (!reservePixels(state, pixels)) return;
                            renderer.setSubsamplingAllowed(dpi < preferredDpi);
                            BufferedImage bitmap = renderer.renderImageWithDPI(number - 1, dpi, ImageType.RGB);
                            try {
                                check(state);
                                if (dpi < preferredDpi) state.warnOnce("第 " + number + " " + ADAPTIVE_DPI_NOTICE + dpi
                                        + " DPI，定位保留原页坐标");
                                method = state.vision() ? "vision" : "ocr";
                                blocks = recognize(bitmap, number, width, height, state);
                                if (state.vision() && blocks.isEmpty()) method = "blank";
                            } finally { bitmap.flush(); }
                        } else state.warn("第 " + number + " 页文本层不足或包含大面积扫描图，尚未完整识别", false);
                    }
                } catch (BudgetExceeded exhausted) { throw exhausted; }
                catch (Exception failed) {
                    state.pageFailure("第 " + number + " 页", failed);
                }
                String label=pageLabels!=null && number<=pageLabels.length?pageLabels[number-1]:null;
                if (!state.completeAttempt(new Page(number, width, height, "pt", method, blocks,label))) return;
            }
        }
    }

    private void deepSeekDocument(Path path, String ext, State state, Extraction previous) throws Exception {
        if ("pdf".equals(ext)) {
            deepSeekPdf(path, state, previous);
            return;
        }
        if (previous != null)
            throw new IllegalArgumentException("DeepSeek 官方 OCR 仅对 PDF 支持按页继续");
        state.pauseBoundary();
        state.progress("extracting", 0);
        var recognized = deepSeekOcr.recognize(path, ext, remaining(state));
        if (isDeepSeekOffice(ext)) {
            state.initialize(recognized.pages().size(), "normalized", null);
            for (var page : recognized.pages())
                if (!addDeepSeekPage(state, page, page.index() + 1, 1000, 1000, "normalized", null)) break;
            return;
        }
        try (ImageInputStream input = ImageIO.createImageInputStream(path.toFile())) {
            var readers = input == null ? java.util.Collections.<ImageReader>emptyIterator() : ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                state.warn("本地无法读取图像尺寸，已保留 DeepSeek 识别结果与归一化坐标", false);
                state.initialize(recognized.pages().size(), "normalized", null);
                for (var page : recognized.pages())
                    if (!addDeepSeekPage(state, page, page.index() + 1, 1000, 1000, "normalized", null)) break;
                return;
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, false, true);
                int total = reader.getNumImages(true);
                if (total <= 0) throw new IllegalStateException("图像没有可读取的页面");
                if (recognized.pages().stream().anyMatch(page -> page.index() >= total))
                    throw new IllegalStateException("DeepSeek OCR 返回的页数与原图不一致");
                state.initialize(total, "px", null);
                if (recognized.pages().size() != total)
                    state.warn("DeepSeek OCR 返回的图像帧数少于原件，剩余帧待核对", false);
                for (var page : recognized.pages())
                    if (!addDeepSeekPage(state, page, page.index() + 1, reader.getWidth(page.index()),
                            reader.getHeight(page.index()), "px", null)) break;
            } finally { reader.dispose(); }
        }
    }

    private void deepSeekPdf(Path path, State state, Extraction previous) throws Exception {
        try (PDDocument document = Loader.loadPDF(path.toFile(), IOUtils.createTempFileOnlyStreamCache())) {
            int total = document.getNumberOfPages();
            if (total < 1) throw new IllegalArgumentException("PDF 没有可识别的页面");
            state.initialize(total, "pt", previous);
            List<Integer> numbers = new ArrayList<>();
            Map<Integer, Integer> savedRetries = previous != null && state.onProgress instanceof PageObserver observer
                    ? observer.deepSeekRetryAttempts() : Map.of();
            state.candidates().forEachRemaining((int number) -> {
                if (isDeepSeekTruncated(state.originalPages.get(number))) state.deepSeekHalfRepairs.add(number);
                else if (savedRetries.containsKey(number) && state.canRetryDeepSeekPage(number)) {
                    state.restoreDeepSeekRetry(number, savedRetries.get(number));
                }
                else numbers.add(number);
            });
            if (numbers.isEmpty() && state.deepSeekHalfRepairs.isEmpty() && state.deepSeekRetries.isEmpty()) return;
            numbers.sort(Integer::compareTo);
            String[] pageLabels = null;
            try {
                var labels = document.getDocumentCatalog().getPageLabels();
                if (labels != null) pageLabels = labels.getLabelsByPageIndices();
            } catch (Exception invalidLabels) { state.warnOnce("PDF 页标签无法读取，保留文件物理页序号"); }

            long fileBytes = Files.size(path);
            if (numbers.size() == total && total <= DEEPSEEK_PDF_BATCH_PAGES && fileBytes <= deepSeekPdfRequestBytes) {
                state.pauseBoundary();
                state.progress("extracting", numbers.getFirst());
                try {
                    if (!acceptDeepSeekPdfBatch(document, numbers, pageLabels, deepSeekOcr.recognize(path, "pdf", remaining(state)),
                            state, "extracting")) return;
                } catch (DocumentDeepSeekOcrClient.FileTooLarge refused) {
                    if (!splitDeepSeekPdfBatch(document, numbers, pageLabels, state)) return;
                }
            } else {
                // An estimate avoids writing oversized drafts for uniformly large scans. Measure before each transfer.
                int batchPages = (int) Math.max(1, Math.min(DEEPSEEK_PDF_BATCH_PAGES,
                        total * deepSeekPdfRequestBytes / Math.max(fileBytes, 1)));
                for (int start = 0; start < numbers.size(); start += batchPages) {
                    var batch = numbers.subList(start, Math.min(start + batchPages, numbers.size()));
                    if (!submitDeepSeekPdfBatch(document, batch, pageLabels, state)) return;
                }
            }
            // Keep retries inside this extraction. Unknown HTTP outcomes still stop without replay.
            for (var pending = state.pendingDeepSeekRetries(); !pending.isEmpty(); pending = state.pendingDeepSeekRetries()) {
                for (int number : pending)
                    if (!submitDeepSeekPdfBatch(document, List.of(number), pageLabels, state, true)) return;
            }
            repairDeepSeekPdfPages(document, pageLabels, state);
        }
    }

    private boolean submitDeepSeekPdfBatch(PDDocument document, List<Integer> numbers, String[] pageLabels, State state) throws Exception {
        return submitDeepSeekPdfBatch(document, numbers, pageLabels, state, false);
    }

    private boolean submitDeepSeekPdfBatch(PDDocument document, List<Integer> numbers, String[] pageLabels, State state,
                                          boolean retry) throws Exception {
        check(state);
        state.pauseBoundary();
        String stage = retry ? "retrying" : "extracting";
        if (retry) state.beginDeepSeekRetry(numbers.getFirst());
        state.progress(stage, numbers.getFirst());
        Path subset = Files.createTempFile("learnhub-deepseek-ocr-", ".pdf");
        try {
            saveDeepSeekPdfSubset(document, numbers, subset, state);
            if (Files.size(subset) <= deepSeekPdfRequestBytes) {
                // A retry is already checkpointed as the current page attempt.
                if (!retry) state.pauseBoundary();
                try {
                    return acceptDeepSeekPdfBatch(document, numbers, pageLabels, deepSeekOcr.recognize(subset, "pdf", remaining(state)),
                            state, stage);
                } catch (DocumentDeepSeekOcrClient.FileTooLarge refused) {
                    // Only a definite size refusal permits sending another representation of these pages.
                }
            }
        } finally { Files.deleteIfExists(subset); }
        return splitDeepSeekPdfBatch(document, numbers, pageLabels, state);
    }

    private static void saveDeepSeekPdfSubset(PDDocument document, List<Integer> numbers, Path subset, State state) throws IOException {
        try (PDDocument batch = new PDDocument(IOUtils.createTempFileOnlyStreamCache())) {
            for (int number : numbers) {
                check(state);
                PDPage original = document.getPage(number - 1);
                PDPage page = batch.importPage(original);
                page.setResources(original.getResources());
            }
            batch.save(subset.toFile());
        }
    }

    private boolean splitDeepSeekPdfBatch(PDDocument document, List<Integer> numbers, String[] pageLabels, State state) throws Exception {
        int middle = numbers.size() / 2;
        if (middle == 0) return submitDeepSeekPdfPageImage(document, numbers.getFirst(), pageLabels, state);
        return submitDeepSeekPdfBatch(document, numbers.subList(0, middle), pageLabels, state)
                && submitDeepSeekPdfBatch(document, numbers.subList(middle, numbers.size()), pageLabels, state);
    }

    private boolean submitDeepSeekPdfPageImage(PDDocument document, int number, String[] pageLabels, State state) throws Exception {
        check(state);
        state.pauseBoundary();
        PDPage page = document.getPage(number - 1);
        var geometry = pdfPageGeometry(page);
        if (!page.hasContents() && page.getAnnotations().isEmpty())
            return state.completeAttempt(new Page(number, geometry.width(), geometry.height(), "pt", "blank", List.of(),
                    pdfPageLabel(pageLabels, number)));
        int dpi = pdfOcrDpi(geometry.width(), geometry.height(), STRUCTURED_PDF_DPI, DocumentVisionClient.MAX_IMAGE_PIXELS);
        long pixels = pdfOcrPixels(geometry.width(), geometry.height(), dpi);
        if (pixels > DocumentVisionClient.MAX_IMAGE_PIXELS) {
            state.warn("第 " + number + " 页单页 PDF 超出 DeepSeek OCR 上传限制，页面尺寸过大，无法安全转图", false);
            return true;
        }
        if (!reservePixels(state, pixels)) return false;

        Path image = Files.createTempFile("learnhub-deepseek-ocr-", ".png");
        try {
            try {
                PDFRenderer renderer = new PDFRenderer(document);
                renderer.setSubsamplingAllowed(true);
                BufferedImage bitmap = renderer.renderImageWithDPI(number - 1, dpi, ImageType.RGB);
                try {
                    check(state);
                    Files.write(image, ocrPng(bitmap, DocumentVisionClient.MAX_IMAGE_BYTES));
                } finally { bitmap.flush(); }
            } catch (IOException | IllegalArgumentException | IllegalStateException localFailure) {
                state.warn("第 " + number + " 页单页 PDF 超出 DeepSeek OCR 上传限制，转图失败，原页已保留", false);
                return true;
            }
            DocumentDeepSeekOcrClient.Result recognized;
            state.pauseBoundary();
            try {
                recognized = deepSeekOcr.recognize(image, "png", remaining(state));
            } catch (DocumentDeepSeekOcrClient.FileTooLarge refused) {
                state.warn("第 " + number + " 页单页 PDF 和转换后的图片均超出 DeepSeek OCR 上传限制，原页已保留", false);
                return true;
            }
            state.warnOnce("第 " + number + " 页单页 PDF 超出上传限制，" + ADAPTIVE_DPI_NOTICE + dpi + " DPI 后识别，定位保留原页坐标");
            return acceptDeepSeekPdfBatch(document, List.of(number), pageLabels, recognized, state, "extracting");
        } finally { Files.deleteIfExists(image); }
    }

    private static boolean acceptDeepSeekPdfBatch(PDDocument document, List<Integer> numbers, String[] pageLabels,
                                                  DocumentDeepSeekOcrClient.Result recognized, State state, String stage) throws IOException {
        Set<Integer> returned = new LinkedHashSet<>();
        if (recognized.pages().stream().anyMatch(page -> page.index() < 0 || page.index() >= numbers.size()
                || !returned.add(page.index())))
            throw new IllegalStateException("DeepSeek OCR 返回的页序与提交的 PDF 不一致");
        for (var page : recognized.pages()) {
            check(state);
            int number = numbers.get(page.index());
            PDPage source = document.getPage(number - 1);
            var geometry = pdfPageGeometry(source);
            String label = pdfPageLabel(pageLabels, number);
            if (!source.hasContents() && source.getAnnotations().isEmpty()) {
                if (!completeDeepSeekPdfPage(new Page(number, geometry.width(), geometry.height(), "pt", "blank", List.of(), label),
                        state, stage)) return false;
            } else if ("length".equals(page.finishReason())) {
                state.deepSeekHalfRepairs.add(number);
                var preview = DocumentDeepSeekOcrPages.parse(number, geometry.width(), geometry.height(), "pt", page.text(), true).page();
                var blocks = preview.blocks();
                if (blocks.isEmpty()) blocks = List.of(new Block("p" + number + "-b1", "markdown", "", "", number, null,
                        geometry.width(), geometry.height(), null, DEEPSEEK_OCR_TRUNCATED, false, -1, -1));
                if (!state.completeAttempt(new Page(number, geometry.width(), geometry.height(), "pt", preview.method(), blocks, label),
                        stage, true)) return false;
                state.clearDeepSeekRetry(number);
            } else if (!acceptDeepSeekPdfPage(page, number, geometry, label, state, stage)) return false;
        }
        for (int index = 0; index < numbers.size(); index++) {
            if (returned.contains(index)) continue;
            check(state);
            int number = numbers.get(index);
            PDPage source = document.getPage(number - 1);
            if (!source.hasContents() && source.getAnnotations().isEmpty()) {
                var geometry = pdfPageGeometry(source);
                if (!completeDeepSeekPdfPage(new Page(number, geometry.width(), geometry.height(), "pt", "blank", List.of(),
                        pdfPageLabel(pageLabels, number)), state, stage)) return false;
            } else if (state.canRetryDeepSeekPage(number)) {
                state.addDeepSeekRetry(number, DeepSeekRetryIssue.OMITTED);
            } else {
                state.warn("第 " + number + " 页未返回识别结果，原页已保留", false);
            }
        }
        return true;
    }

    private static boolean acceptDeepSeekPdfPage(DocumentDeepSeekOcrClient.Page result, int number, PdfPageGeometry geometry,
                                                  String label, State state, String stage) {
        var parsed = DocumentDeepSeekOcrPages.parse(number, geometry.width(), geometry.height(), "pt", result.text(), false);
        var raw = parsed.page();
        var page = new Page(number, raw.width(), raw.height(), raw.coordinateUnit(), raw.method(), raw.blocks(), label);
        if (state.canRetryDeepSeekPage(number) && !isCompletedPage(page)
                && !isVisionPicturePage(page, DocumentIngestionService::isLocatedVisionPicture)) {
            state.addDeepSeekRetry(number, DeepSeekRetryIssue.UNUSABLE);
            return state.completeAttempt(page, stage, true);
        }
        if (parsed.layoutWarning()) state.warn("第 " + number + " 页 DeepSeek OCR 的识别内容或版面坐标待核对", false);
        return completeDeepSeekPdfPage(page, state, stage);
    }

    private static boolean completeDeepSeekPdfPage(Page page, State state, String stage) {
        if (!state.completeAttempt(page, stage, false)) return false;
        state.clearDeepSeekRetry(page.page());
        return true;
    }

    private void repairDeepSeekPdfPages(PDDocument document, String[] pageLabels, State state) throws Exception {
        if (state.deepSeekHalfRepairs.isEmpty()) return;
        var renderer = new PDFRenderer(document);
        renderer.setSubsamplingAllowed(true);
        var numbers = List.copyOf(state.deepSeekHalfRepairs);
        int batchPages = DEEPSEEK_PDF_BATCH_PAGES / 2;
        for (int start = 0; start < numbers.size(); start += batchPages) {
            state.pauseBoundary();
            List<DeepSeekStrip> frontier = new ArrayList<>();
            for (int number : numbers.subList(start, Math.min(start + batchPages, numbers.size()))) {
                var repair = new DeepSeekPageRepair(number, pdfPageGeometry(document.getPage(number - 1)), pdfPageLabel(pageLabels, number));
                frontier.add(new DeepSeekStrip(repair, 0, 0, 0));
            }
            var visionFallbacks = new ArrayList<DeepSeekStrip>();
            while (!frontier.isEmpty()) frontier = repairDeepSeekFrontier(renderer, frontier, visionFallbacks, state);
            repairDeepSeekWithVision(renderer, visionFallbacks, state);
        }
    }

    private List<DeepSeekStrip> repairDeepSeekFrontier(PDFRenderer renderer, List<DeepSeekStrip> frontier,
                                                       List<DeepSeekStrip> visionFallbacks, State state) throws Exception {
        var finer = new ArrayList<DeepSeekStrip>();
        for (int start = 0; start < frontier.size(); start += DEEPSEEK_PDF_BATCH_PAGES) {
            state.pauseBoundary();
            int end = Math.min(start + DEEPSEEK_PDF_BATCH_PAGES, frontier.size());
            try (var raster = new PDDocument(IOUtils.createTempFileOnlyStreamCache())) {
                var rendered = new ArrayList<DeepSeekRasterStrip>();
                for (int index = start; index < end;) {
                    check(state);
                    var repair = frontier.get(index).repair();
                    int nextPage = index + 1;
                    while (nextPage < end && frontier.get(nextPage).repair() == repair) nextPage++;
                    if (!repair.failed) {
                        state.progress("repairing", repair.number);
                        try {
                            appendDeepSeekStrips(renderer, raster, repair, frontier.subList(index, nextPage), rendered, state);
                        } catch (IOException | IllegalArgumentException | IllegalStateException failed) {
                            repair.fail(state, "无法渲染原页，已保留原识别预览");
                        }
                    }
                    index = nextPage;
                }
                submitDeepSeekStrips(raster, rendered, finer, visionFallbacks, state);
            }
        }
        return finer;
    }

    private static void appendDeepSeekStrips(PDFRenderer renderer, PDDocument raster, DeepSeekPageRepair repair,
                                             List<DeepSeekStrip> requested, List<DeepSeekRasterStrip> rendered, State state) throws IOException {
        BufferedImage bitmap = renderDeepSeekRepairPage(renderer, repair);
        try {
            List<DeepSeekStrip> strips = requested;
            if (requested.getFirst().depth() == 0) {
                if (bitmap.getHeight() < 2) throw new IOException("PDF raster is too short to split");
                repair.rasterHeight = bitmap.getHeight();
                repair.pending = 2;
                strips = new DeepSeekStrip(repair, 0, repair.rasterHeight, 0).split();
            }
            if (bitmap.getHeight() != repair.rasterHeight) throw new IOException("PDF raster dimensions changed during repair");
            for (var strip : strips) {
                rendered.add(appendDeepSeekStrip(raster, strip, strip.crop(bitmap), state));
            }
        } finally { bitmap.flush(); }
    }

    private static BufferedImage renderDeepSeekRepairPage(PDFRenderer renderer, DeepSeekPageRepair repair) throws IOException {
        var geometry = repair.geometry;
        long maxPixels = DocumentVisionClient.MAX_IMAGE_PIXELS;
        int dpi = pdfOcrDpi(geometry.width(), geometry.height(), STRUCTURED_PDF_DPI, maxPixels);
        if (pdfOcrPixels(geometry.width(), geometry.height(), dpi) > maxPixels)
            throw new IOException("PDF record cannot fit the raster limit");
        return renderer.renderImageWithDPI(repair.number - 1, dpi, ImageType.RGB);
    }

    private static DeepSeekRasterStrip appendDeepSeekStrip(PDDocument raster, DeepSeekStrip strip, BufferedImage crop, State state) throws IOException {
        check(state);
        double width = strip.repair().geometry.width();
        double height = strip.height();
        var page = new PDPage(new PDRectangle((float) width, (float) height));
        raster.addPage(page);
        var image = LosslessFactory.createFromImage(raster, crop);
        try (var contents = new PDPageContentStream(raster, page)) {
            contents.drawImage(image, 0, 0, (float) width, (float) height);
        }
        return new DeepSeekRasterStrip(raster.getNumberOfPages(), strip, uniformRaster(crop, state));
    }

    private void submitDeepSeekStrips(PDDocument raster, List<DeepSeekRasterStrip> batch, List<DeepSeekStrip> finer,
                                      List<DeepSeekStrip> visionFallbacks, State state) throws Exception {
        var strips = batch.stream().filter(tile -> !tile.strip().repair().failed).toList();
        if (strips.isEmpty()) return;
        check(state);
        state.pauseBoundary();
        var first = strips.getFirst().strip();
        state.progress("repairing", first.repair().number);
        Path subset = Files.createTempFile("learnhub-deepseek-ocr-halves-", ".pdf");
        try {
            if (strips.size() == raster.getNumberOfPages()) raster.save(subset.toFile());
            else saveDeepSeekPdfSubset(raster, strips.stream().map(DeepSeekRasterStrip::pdfPage).toList(), subset, state);
            if (Files.size(subset) <= deepSeekPdfRequestBytes) {
                DocumentDeepSeekOcrClient.Result result = null;
                try {
                    Duration timeout = remaining(state);
                    log.info("DeepSeek OCR half-page batch upload: {} slices (split depth {})", strips.size(), first.depth());
                    result = deepSeekOcr.recognize(subset, "pdf", timeout);
                } catch (DocumentDeepSeekOcrClient.FileTooLarge refused) {
                    // A definite size refusal can be retried with fewer already rendered slices.
                } catch (IllegalStateException failed) {
                    for (var tile : strips) tile.strip().repair().fail(state, "未收到可确认的局部结果，已保留原识别预览");
                    throw failed;
                }
                if (result != null) {
                    acceptDeepSeekStrips(strips, result, finer, visionFallbacks, state);
                    return;
                }
            }
        } finally { Files.deleteIfExists(subset); }
        int middle = strips.size() / 2;
        if (middle == 0) {
            first.repair().fail(state, "仍超出上传限制，已保留原识别预览");
            return;
        }
        submitDeepSeekStrips(raster, strips.subList(0, middle), finer, visionFallbacks, state);
        submitDeepSeekStrips(raster, strips.subList(middle, strips.size()), finer, visionFallbacks, state);
    }

    private void acceptDeepSeekStrips(List<DeepSeekRasterStrip> strips, DocumentDeepSeekOcrClient.Result result,
                                       List<DeepSeekStrip> finer, List<DeepSeekStrip> visionFallbacks, State state) {
        var recognized = result.pages();
        if (recognized.size() != strips.size() || IntStream.range(0, recognized.size()).anyMatch(i -> recognized.get(i).index() != i)) {
            for (var tile : strips) tile.strip().repair().fail(state, "返回的页序或数量与批次不一致，已保留原识别预览");
            return;
        }
        for (int i = 0; i < strips.size(); i++) {
            check(state);
            var tile = strips.get(i);
            var repair = tile.strip().repair();
            if (repair.failed) continue;
            var page = recognized.get(i);
            switch (page.finishReason()) {
                case "stop" -> {
                    if (tile.blank()) repair.accept(tile.strip(), List.of(), false, state);
                    else {
                        var strip = tile.strip();
                        var parsed = DocumentDeepSeekOcrPages.parse(repair.number, repair.geometry.width(), strip.height(), "pt", page.text(), false);
                        if (usableDeepSeekStrip(parsed.page().blocks())) {
                            repair.layoutWarning |= parsed.layoutWarning();
                            repair.accept(strip, parsed.page().blocks(), false, state);
                        } else queueDeepSeekVisionFallback(strip, visionFallbacks, state, "未通过版面校验，已保留原识别预览");
                    }
                }
                case "length" -> {
                    if (tile.strip().canSplit()) {
                        repair.pending++;
                        finer.addAll(tile.strip().split());
                    } else queueDeepSeekVisionFallback(tile.strip(), visionFallbacks, state, "结果仍被截断，已到局部细分上限，已保留原识别预览");
                }
                default -> repair.fail(state, "返回的识别状态无法确认，已保留原识别预览");
            }
        }
    }

    private static boolean usableDeepSeekStrip(List<Block> blocks) {
        return blocks.stream().anyMatch(block -> block.indexed() || isLocatedVisionPicture(block)
                || "formula".equals(block.type()) && block.latex() != null && !block.latex().isBlank());
    }

    private void queueDeepSeekVisionFallback(DeepSeekStrip strip, List<DeepSeekStrip> fallbacks, State state, String unavailableReason) {
        if (state.deepSeekVisionAvailable == null) {
            boolean available = false;
            if (vision != null) {
                try { available = Boolean.TRUE.equals(vision.capabilities().get("available")); }
                catch (RuntimeException unavailable) { /* A fallback configuration error cannot invalidate the DeepSeek preview. */ }
            }
            state.deepSeekVisionAvailable = available;
        }
        if (state.deepSeekVisionAvailable) fallbacks.add(strip);
        else strip.repair().fail(state, unavailableReason);
    }

    private void repairDeepSeekWithVision(PDFRenderer renderer, List<DeepSeekStrip> strips, State state) {
        strips.sort(Comparator.comparingInt((DeepSeekStrip strip) -> strip.repair().number).thenComparingInt(DeepSeekStrip::from));
        for (int index = 0; index < strips.size();) {
            check(state);
            state.pauseBoundary();
            var repair = strips.get(index).repair();
            int end = index + 1;
            while (end < strips.size() && strips.get(end).repair() == repair) end++;
            if (!repair.failed) {
                try {
                    BufferedImage bitmap = renderDeepSeekRepairPage(renderer, repair);
                    try {
                        if (bitmap.getHeight() != repair.rasterHeight) throw new IOException("PDF raster dimensions changed during repair");
                        for (var strip : strips.subList(index, end)) {
                            if (repair.failed) break;
                            state.progress("fallback", repair.number);
                            var crop = strip.crop(bitmap);
                            List<Block> blocks = List.of();
                            if (!uniformRaster(crop, state)) {
                                byte[] png = ocrPng(crop, DocumentVisionClient.MAX_IMAGE_BYTES);
                                Duration timeout = remaining(state);
                                log.info("DeepSeek OCR vision fallback upload: one slice (split depth {})", strip.depth());
                                blocks = recognizeVision(crop, png, repair.number, repair.geometry.width(), strip.height(), timeout, state);
                                if (!usableDeepSeekStrip(blocks)) {
                                    repair.fail(state, "多模态补读结果未通过质量校验，已保留原识别预览");
                                    continue;
                                }
                            }
                            repair.accept(strip, blocks, true, state);
                        }
                    } finally { bitmap.flush(); }
                } catch (IOException | IllegalArgumentException | IllegalStateException failed) {
                    check(state);
                    repair.fail(state, "多模态补读失败，已保留原识别预览");
                }
            }
            index = end;
        }
    }

    // Keep integer edges in the rotated page raster throughout. Convert to PDF points only for upload and merging.
    private record DeepSeekStrip(DeepSeekPageRepair repair, int from, int to, int depth) {
        BufferedImage crop(BufferedImage page) { return page.getSubimage(0, from, page.getWidth(), to - from); }
        double y() { return toPoints(from); }
        double height() { return toPoints(to) - y(); }
        private double toPoints(int pixel) { return repair.geometry.height() * pixel / repair.rasterHeight; }
        boolean canSplit() {
            int minChildPixels = (to - from) / 2;
            return depth < DEEPSEEK_MAX_SPLIT_DEPTH && minChildPixels >= DEEPSEEK_MIN_STRIP_PIXELS
                    && toPoints(minChildPixels) >= DEEPSEEK_MIN_STRIP_POINTS;
        }
        List<DeepSeekStrip> split() {
            int middle = from + (to - from) / 2;
            return List.of(new DeepSeekStrip(repair, from, middle, depth + 1), new DeepSeekStrip(repair, middle, to, depth + 1));
        }
    }

    private record DeepSeekRasterStrip(int pdfPage, DeepSeekStrip strip, boolean blank) { }
    private record DeepSeekAcceptedStrip(DeepSeekStrip strip, List<Block> blocks, boolean vision) { }

    private static final class DeepSeekPageRepair {
        final int number;
        final PdfPageGeometry geometry;
        final String label;
        final Map<Integer, DeepSeekAcceptedStrip> accepted = new TreeMap<>();
        int rasterHeight;
        int pending;
        boolean failed;
        boolean layoutWarning;

        DeepSeekPageRepair(int number, PdfPageGeometry geometry, String label) {
            this.number = number;
            this.geometry = geometry;
            this.label = label;
        }

        void fail(State state, String reason) {
            if (failed) return;
            failed = true;
            accepted.clear();
            state.warnDeepSeekHalfFailure(number, reason);
        }

        void accept(DeepSeekStrip strip, List<Block> blocks, boolean vision, State state) {
            accepted.put(strip.from(), new DeepSeekAcceptedStrip(strip, blocks, vision));
            if (--pending != 0) return;
            var merged = new ArrayList<Block>();
            int cursor = 0;
            for (var segment : accepted.values()) {
                if (segment.strip().from() != cursor) break;
                appendBlocks(merged, segment);
                cursor = segment.strip().to();
            }
            if (cursor != rasterHeight) {
                fail(state, "局部结果未覆盖原页，已保留原识别预览");
                return;
            }
            var candidate = new Page(number, geometry.width(), geometry.height(), "pt",
                    merged.isEmpty() ? "blank" : DEEPSEEK_OCR_METHOD, List.copyOf(merged), label);
            if (!isCompletedPage(candidate) && !isVisionPicturePage(candidate, DocumentIngestionService::isLocatedVisionPicture)) {
                fail(state, "未通过正文质量校验，已保留原识别预览");
                return;
            }
            if (layoutWarning) state.warn("第 " + number + " 页 DeepSeek OCR 的识别内容或版面坐标待核对", false);
            state.completeAttempt(candidate, vision ? "fallback" : "repairing", false);
            accepted.clear();
        }

        private void appendBlocks(List<Block> merged, DeepSeekAcceptedStrip segment) {
            double y = segment.strip().y();
            for (Block block : segment.blocks()) {
                double[] rect = block.rect() == null ? null : block.rect().clone();
                if (rect != null) { rect[1] += y; rect[3] += y; }
                String id = "p" + number + "-b" + (merged.size() + 1) + (segment.vision() ? "-vision-fallback" : "");
                var presentation = block.presentation();
                if (presentation != null && ("page-image:" + block.id()).equals(presentation.sourceRef()))
                    presentation = new Presentation(presentation.groupId(), presentation.placement(), presentation.widthPx(),
                            presentation.heightPx(), presentation.align(), "page-image:" + id, presentation.questionText());
                merged.add(new Block(id, block.type(), block.rawText(), block.cleanText(),
                        number, rect, geometry.width(), geometry.height(), block.confidence(), block.quality(), block.indexed(),
                        -1, -1, block.level(), block.src(), block.latex(), block.latexStatus(), block.latexMessage(), block.markdown(),
                        -1, -1, presentation));
            }
        }
    }

    private record PdfPageGeometry(double width, double height) { }

    private static PdfPageGeometry pdfPageGeometry(PDPage page) {
        var box = page.getCropBox();
        return Math.floorMod(page.getRotation(), 180) == 0
                ? new PdfPageGeometry(box.getWidth(), box.getHeight()) : new PdfPageGeometry(box.getHeight(), box.getWidth());
    }

    private static String pdfPageLabel(String[] labels, int number) {
        return labels != null && number <= labels.length ? labels[number - 1] : null;
    }

    private static Duration remaining(State state) {
        check(state);
        return Duration.ofNanos(Math.max(1, state.deadline - System.nanoTime()));
    }

    private static boolean addDeepSeekPage(State state, DocumentDeepSeekOcrClient.Page result, int number,
                                           double width, double height, String unit, String label) {
        check(state);
        var parsed = DocumentDeepSeekOcrPages.parse(number, width, height, unit, result.text(), "length".equals(result.finishReason()));
        if (parsed.layoutWarning()) state.warn("第 " + number + " 页 DeepSeek OCR 的识别内容或版面坐标待核对", false);
        var page = parsed.page();
        return state.completeAttempt(new Page(number, width, height, unit, page.method(), page.blocks(), label));
    }

    /** Use the highest whole DPI within both sidecar limits, keeping the page's aspect ratio. */
    private static int pdfOcrDpi(double width, double height, int preferredDpi, long maxPixels) {
        if (!Double.isFinite(width) || !Double.isFinite(height) || width <= 0 || height <= 0)
            throw new IllegalStateException("PDF 页尺寸无效，无法进行 OCR");
        if (pdfOcrPixels(width, height, preferredDpi) <= maxPixels) return preferredDpi;
        int low = 1, high = preferredDpi - 1;
        while (low < high) {
            int dpi = (low + high + 1) / 2;
            if (pdfOcrPixels(width, height, dpi) <= maxPixels) low = dpi;
            else high = dpi - 1;
        }
        return low;
    }

    private static long pdfOcrPixels(double width, double height, int dpi) {
        float scale = dpi / 72f;
        // PDFBox multiplies the float crop dimensions by this scale and rounds down.
        // Ceiling reserves at least as many pixels, including for rotated and tiny pages.
        double columns = Math.max(1, Math.ceil((float) width * scale));
        double rows = Math.max(1, Math.ceil((float) height * scale));
        if (columns > MAX_OCR_SIDE || rows > MAX_OCR_SIDE) return MAX_PAGE_PIXELS + 1;
        return (long) columns * (long) rows;
    }

    private void image(Path path, State state, Extraction previous) throws Exception {
        try (ImageInputStream input = ImageIO.createImageInputStream(path.toFile())) {
            if (input == null) throw new IllegalStateException("无法读取图像");
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IllegalStateException("当前运行环境没有该图像格式的解码器");
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, false, true);
                int total = reader.getNumImages(true);
                if (total <= 0) throw new IllegalStateException("图像没有可读取的页面");
                state.initialize(total, "px", previous);
                var candidates = state.candidates();
                while (candidates.hasNext()) {
                    check(state);
                    state.pauseBoundary();
                    if (state.ocrLimitReached()) return;
                    int number = candidates.nextInt();
                    state.progress("extracting", number);
                    int width = reader.getWidth(number - 1), height = reader.getHeight(number - 1);
                    if (!ocrAllowed(state)) {
                        // Keep geometry for the existing image/vision fallback even without local OCR.
                        state.completeAttempt(new Page(number, width, height, "px", "text", List.of()));
                        return;
                    }
                    List<Block> blocks;
                    String method = "text";
                    try {
                        long originalPixels = (long) width * height;
                        if (originalPixels > MAX_PAGE_PIXELS) {
                            reservePixels(state, originalPixels); // Validate before asking the decoder to allocate pixels.
                        }
                        var parameters = reader.getDefaultReadParam();
                        int sample = state.vision() ? visionSubsampling(width, height, originalPixels) : 1;
                        long renderedPixels = (long) ((width + sample - 1) / sample) * ((height + sample - 1) / sample);
                        if (!reservePixels(state, renderedPixels)) return;
                        if (sample > 1) parameters.setSourceSubsampling(sample, sample, 0, 0);
                        BufferedImage bitmap = reader.read(number - 1, parameters);
                        try {
                            check(state);
                            method = state.vision() ? "vision" : "ocr";
                            blocks = recognize(bitmap, number, width, height, state);
                            if (state.vision() && blocks.isEmpty()) method = "blank";
                        }
                        finally { bitmap.flush(); }
                    } catch (BudgetExceeded exhausted) { throw exhausted; }
                    catch (Exception failed) {
                        blocks = List.of(); state.pageFailure("第 " + number + " 张图像", failed);
                    }
                    if (!state.completeAttempt(new Page(number, width, height, "px", method, blocks))) return;
                }
            } finally { reader.dispose(); }
        }
    }

    private boolean ocrAllowed(State state) {
        if (!state.structured() && !ocr.configured()) {
            state.warn("请在「设置 → 模型 → OCR 模型」为本地文字 OCR 选择档案后识别扫描页和图片", false);
            return false;
        }
        return true;
    }

    private static int visionSubsampling(int width, int height, long pixels) {
        int scaleForPixels = (int) Math.ceil(Math.sqrt((double) pixels / DocumentVisionClient.MAX_IMAGE_PIXELS));
        int scaleForSides = (Math.max(width, height) + MAX_OCR_SIDE - 1) / MAX_OCR_SIDE;
        return Math.max(scaleForPixels, scaleForSides);
    }

    private List<Block> recognize(BufferedImage bitmap, int page, double width, double height, State state) throws Exception {
        check(state);
        state.ocrAttempts++;
        byte[] png = ocrPng(bitmap, state.vision() ? DocumentVisionClient.MAX_IMAGE_BYTES : MAX_OCR_IMAGE_BYTES);
        check(state);
        Duration remaining = Duration.ofNanos(Math.max(1, state.deadline - System.nanoTime()));
        if (state.vision()) {
            return recognizeVision(bitmap, png, page, width, height, remaining, state);
        }
        if (state.structured()) {
            var structureResult = structure.recognize(png, remaining);
            if (structureResult.width() != bitmap.getWidth() || structureResult.height() != bitmap.getHeight())
                throw new IllegalStateException("结构化 OCR 返回的图像尺寸与请求不一致");
            return structuredBlocks(structureResult, page, width, height, false, state);
        }
        DocumentOcrClient.Result result = ocr.recognize(png, remaining);
        check(state);
        if (result.width() != bitmap.getWidth() || result.height() != bitmap.getHeight())
            throw new IllegalStateException("OCR 返回的图像尺寸与请求不一致");
        state.warnOnce(BASIC_OCR_NOTICE);
        for (String warning : result.warnings()) {
            String notice = "第 " + page + " 页 OCR：" + warning;
            if (warning.startsWith("ocr_text_only:")) state.warnOnce(notice);
            else state.warn(notice, false);
        }
        List<Block> blocks = new ArrayList<>();
        int index = 0;
        for (DocumentOcrClient.Block block : result.blocks()) {
            String cleaned = DocumentTextService.tidy(block.text());
            String quality = quality(cleaned, block.confidence());
            double[] rect = block.rect().clone();
            for (int i = 0; i < 4; i++) rect[i] *= i % 2 == 0 ? width / result.width() : height / result.height();
            blocks.add(new Block("p" + page + "-b" + (++index), block.type(), block.text(), cleaned, page, rect,
                    width, height, block.confidence(), quality, quality.equals("accepted"), -1, -1));
            if (!quality.equals("accepted")) state.warn("第 " + page + " 页部分 OCR 块因 " + quality + " 未进入索引", false);
        }
        return blocks;
    }

    private List<Block> recognizeVision(BufferedImage bitmap, byte[] png, int page, double width, double height,
                                        Duration timeout, State state) {
        var visualResult = vision.recognizePage(png, timeout);
        if (visualResult.blocks().isEmpty() && !uniformRaster(bitmap, state))
            throw new IllegalStateException("多模态模型将页面标记为空白，但图像仍有内容，需核对本页");
        return structuredBlocks(visualResult, page, width, height, true, state);
    }

    /** Do not mark a page complete as blank solely because the model says so. */
    private static boolean uniformRaster(BufferedImage bitmap, State state) {
        int width = bitmap.getWidth();
        int first = bitmap.getRGB(0, 0);
        int[] row = new int[width];
        for (int y = 0; y < bitmap.getHeight(); y++) {
            check(state);
            bitmap.getRGB(0, y, width, 1, row, 0, width);
            for (int pixel : row) if (pixel != first) return false;
        }
        return true;
    }

    private static byte[] ocrPng(BufferedImage bitmap, int maxBytes) throws java.io.IOException {
        var bytes = new ByteArrayOutputStream();
        if (!ImageIO.write(bitmap, "png", bytes)) throw new IllegalStateException("无法编码 OCR 图片");
        if (bytes.size() <= maxBytes) return bytes.toByteArray();
        // A high-entropy RGB page can exceed the PNG transport limit even when its pixel count fits.
        var grayscale = new BufferedImage(bitmap.getWidth(), bitmap.getHeight(), BufferedImage.TYPE_BYTE_GRAY);
        try {
            var graphics = grayscale.createGraphics();
            try {
                graphics.setColor(Color.WHITE);
                graphics.fillRect(0, 0, bitmap.getWidth(), bitmap.getHeight());
                graphics.drawImage(bitmap, 0, 0, null);
            } finally { graphics.dispose(); }
            bytes.reset();
            if (!ImageIO.write(grayscale, "png", bytes)) throw new IllegalStateException("无法编码 OCR 图片");
            if (bytes.size() > maxBytes)
                throw new IllegalStateException("识别图片超过 " + maxBytes / (1024 * 1024) + " MiB 传输上限，请调整原件");
            return bytes.toByteArray();
        } finally { grayscale.flush(); }
    }

    private List<Block> structuredBlocks(DocumentStructureClient.Result result, int page, double width,
                                         double height, boolean visionOutput, State state) {
        check(state);
        String engineName = visionOutput ? "多模态模型" : "结构化 OCR";
        for (String warning : result.warnings()) {
            switch (warning) {
                case "pp_ocr_lines_recovered" -> state.warnOnce("第 " + page + " 页已补回版面解析遗漏的 OCR 行");
                case "pp_formula_needs_review" -> { /* Report actual formulas after classifying code. */ }
                case "pp_table_uncertain" -> state.warn("第 " + page + " 页表格结构待核对，已保留可用文字与坐标", false);
                default -> state.warn("第 " + page + " 页结构化 OCR 有待核对的区域", false);
            }
        }
        List<Block> blocks = new ArrayList<>();
        int index = 0;
        for (DocumentStructureClient.Block source : result.blocks()) {
            check(state);
            String type = source.type();
            String id = "p" + page + "-b" + (++index);
            double[] rect = source.rect().clone();
            for (int i = 0; i < rect.length; i++)
                rect[i] *= i % 2 == 0 ? width / result.width() : height / result.height();
            if ("formula".equals(type)) {
                String candidate = safeFormulaCandidate(source.latex());
                state.warnOnce(engineName + " 公式转写需核对，核对前不纳入检索");
                blocks.add(new Block(id, type, "", "", page, rect, width, height, null, "non_text", false,
                        -1, -1, 0, null, candidate, "needs_review", candidate == null
                        ? "公式转写不可用，请对照原图补充" : engineName + " 转写待核对",
                        null, -1, -1, new Presentation(null, "block", null, null, null, "structure-formula")));
                continue;
            }
            if ("figure".equals(type)) {
                blocks.add(new Block(id, type, "", "", page, rect, width, height, null, "non_text", false, -1, -1));
                continue;
            }
            boolean code = "code".equals(type);
            String raw = source.text();
            String clean = code ? raw : DocumentTextService.tidy(raw);
            String qualityText = clean;
            String markdown = code ? DocumentMarkdownWriter.fenced(raw, source.language()) : null;
            if ("table".equals(type)) {
                raw = source.rows().stream().map(row -> String.join("\t", row))
                        .collect(java.util.stream.Collectors.joining("\n"));
                if (source.caption() != null) raw = source.caption() + "\n" + raw;
                qualityText = DocumentTextService.tidy(raw);
                clean = tableHtml(source, visionOutput);
            } else if ("markdown".equals(type)) {
                markdown = DocumentMarkdownWriter.safeMarkdown(raw.replace("\r\n", "\n").replace('\r', '\n'));
                clean = DocumentMarkdownWriter.projectForIndex(markdown);
                qualityText = clean;
            }
            String quality = quality(qualityText, source.confidence(), code);
            if ("markdown".equals(type) && "empty".equals(quality)
                    && raw.strip().matches("(?:-(?:[ \t]*-){2,}|\\*(?:[ \t]*\\*){2,}|_(?:[ \t]*_){2,})"))
                quality = "non_text";
            blocks.add(new Block(id, type, raw, clean, page, rect, width, height, source.confidence(),
                    quality, "accepted".equals(quality), -1, -1, source.level(), null, null, null, null,
                    markdown, -1, -1));
            if (!Set.of("accepted", "non_text").contains(quality))
                state.warn("第 " + page + " 页有" + engineName + "块未通过文字质量校验", false);
        }
        return blocks;
    }

    private static String safeFormulaCandidate(String latex) {
        if (latex == null || latex.isBlank()) return null;
        String candidate = latex.strip();
        try {
            FormulaRecognitionService.validateLatex(candidate);
            return candidate;
        } catch (IllegalStateException invalid) {
            return null;
        }
    }

    private static String tableHtml(DocumentStructureClient.Block table, boolean preserveLines) {
        List<List<String>> rows = table.rows();
        int columns = rows.getFirst().size();
        int headerRows = table.headerRows();
        var merges = new DocumentStructureClient.TableMerge[rows.size()][columns];
        for (var merge : table.merges()) {
            for (int row = merge.row(); row < merge.row() + merge.rowspan(); row++) {
                for (int col = merge.col(); col < merge.col() + merge.colspan(); col++) merges[row][col] = merge;
            }
        }
        StringBuilder html = new StringBuilder("<table>");
        if (table.caption() != null)
            html.append("<caption>").append(tableInline(table.caption(), preserveLines)).append("</caption>");
        if (headerRows > 0) html.append("<thead>");
        for (int row = 0; row < rows.size(); row++) {
            if (headerRows > 0 && row == headerRows) html.append("</thead><tbody>");
            String tag = row < headerRows ? "th" : "td";
            html.append("<tr>");
            for (int col = 0; col < columns; col++) {
                var merge = merges[row][col];
                if (merge != null && (merge.row() != row || merge.col() != col)) continue;
                html.append('<').append(tag);
                if (merge != null) {
                    if (merge.rowspan() > 1) html.append(" rowspan=\"").append(merge.rowspan()).append('"');
                    if (merge.colspan() > 1) html.append(" colspan=\"").append(merge.colspan()).append('"');
                }
                html.append('>').append(tableInline(rows.get(row).get(col), preserveLines))
                        .append("</").append(tag).append('>');
            }
            html.append("</tr>");
        }
        if (headerRows > 0) html.append(headerRows == rows.size() ? "</thead>" : "</tbody>");
        return html.append("</table>").toString();
    }

    private static String tableInline(String value, boolean preserveLines) {
        String clean = DocumentTextService.tidy(value);
        return preserveLines ? DocumentMarkdownWriter.visionTableInline(clean) : HtmlUtils.htmlEscape(clean.replace('\n', ' '));
    }

    private List<Block> nativeBlocks(PdfLayoutExtractor.PageLayout page, double width, double height) {
        List<Block> blocks = new ArrayList<>();
        int index = 0;
        for (PdfLayoutExtractor.Block block : page.blocks()) {
            String raw = block.text() == null ? "" : block.text();
            String clean = DocumentTextService.tidy(raw);
            if ("formula".equals(block.type()) && block.latex() != null && !block.latex().isBlank()
                    && Set.of("restored", "recognized").contains(String.valueOf(block.latexStatus())))
                clean = "$$\n" + block.latex().strip() + "\n$$";
            String quality = "figure".equals(block.type()) ? "non_text" : quality(clean, null);
            if ("formula".equals(block.type()) && "partial".equals(block.latexStatus())) quality = "uncertain_formula";
            blocks.add(new Block("p" + page.page() + "-b" + (++index), block.type(), raw, clean, page.page(),
                    boundedRect(block.rect(), width, height), width, height, null,
                    quality, quality.equals("accepted"), -1, -1, block.level(), block.src(), block.latex(),
                    block.latexStatus(), block.latexMessage(),block.markdown(),-1,-1,
                    "figure".equals(block.type())?new Presentation(null,"block",null,null,null,"pdf-figure:"+block.src()):null));
        }
        return blocks;
    }

    static String quality(String text, Double confidence) {
        return quality(text, confidence, false);
    }

    static String quality(String text, Double confidence, boolean code) {
        if (text == null || text.isBlank()) return "empty";
        if (confidence != null && confidence < MIN_CONFIDENCE) return "low_confidence";
        long invalid = text.codePoints().filter(cp -> cp == 0xfffd || Character.getType(cp) == Character.PRIVATE_USE
                || (Character.isISOControl(cp) && !Character.isWhitespace(cp))).count();
        if (invalid > 0) return "garbled";
        if (!code && meaningful(text) == 0) return "empty";
        return "accepted";
    }

    private static int meaningful(String text) {
        return text == null ? 0 : (int) text.codePoints().filter(Character::isLetterOrDigit).count();
    }

    private static double[] boundedRect(double[] rect, double width, double height) {
        if (rect == null || rect.length != 4) return null;
        double[] result = rect.clone();
        for (int i = 0; i < 4; i++) {
            if (!Double.isFinite(result[i])) return null;
            result[i] = Math.max(0, Math.min(i % 2 == 0 ? width : height, result[i]));
        }
        return result[2] > result[0] && result[3] > result[1] ? result : null;
    }

    private static boolean largeRaster(PDPage page) {
        var box = page.getCropBox();
        double width = box.getWidth(), height = box.getHeight();
        // Area is unchanged by page rotation; this scanner reports the unrotated crop coordinate system.
        for (double[] rect : new PdfFigureScanner(page).scan()) {
            double clippedWidth = Math.max(0, Math.min(width, rect[2]) - Math.max(0, rect[0]));
            double clippedHeight = Math.max(0, Math.min(height, rect[3]) - Math.max(0, rect[1]));
            if (clippedWidth * clippedHeight >= width * height * 0.40) return true;
        }
        return false;
    }

    private static List<Block> requiredOcr(List<Block> blocks) {
        return blocks.stream().map(block -> new Block(block.id(), block.type(), block.rawText(), block.cleanText(),
                block.page(), block.rect(), block.width(), block.height(), block.confidence(),
                "non_text".equals(block.quality()) ? "non_text" : "ocr_required", false, -1, -1,
                block.level(), block.src(), block.latex(), block.latexStatus(), block.latexMessage(),block.markdown(),-1,-1,block.presentation())).toList();
    }

    private static boolean reservePixels(State state, long pixels) {
        if (pixels <= 0 || pixels > MAX_PAGE_PIXELS) {
            state.warn("图像超过单页 1200 万像素上限，相关页未识别", true);
            throw new IllegalStateException("图像像素预算超限");
        }
        if (state.pixels + pixels > MAX_TOTAL_PIXELS) {
            state.warn("已达到单次 8000 万像素预算；再次继续抽取可处理剩余页", true);
            return false;
        }
        state.pixels += pixels;
        return true;
    }

    private static void check(State state) {
        if (state.stopped || Thread.currentThread().isInterrupted() || System.nanoTime() >= state.deadline) throw new BudgetExceeded();
    }

    private static String sourceHash(Path path, State state) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(path)) {
            byte[] bytes = new byte[65536]; int read;
            while ((read = input.read(bytes)) >= 0) { if (state != null) check(state); digest.update(bytes, 0, read); }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /** Wrap existing Office/plain-text extraction without changing its parser or requiring OCR. */
    public static Extraction fromLegacy(Path path, DocumentTextService.Extracted extracted) {
        String text = extracted.text() == null ? "" : extracted.text();
        String hash = "";
        List<String> warnings = new ArrayList<>();
        try { hash = sourceHash(path, null); } catch (Exception failed) { warnings.add("源文件哈希读取失败"); }
        if (extracted.error() != null && !extracted.error().isBlank()) warnings.add(extracted.error());
        boolean accepted = "ok".equals(extracted.status()) && !text.isEmpty();
        String quality = accepted ? "legacy" : "empty";
        boolean truncated = extracted.chars() > text.length();
        if (truncated) warnings.add("正文达到存储上限，源文件仅有部分内容进入索引");
        Block block = new Block("p1-b1", "paragraph", text, text, 1, null, 0, 0, null, quality, accepted,
                accepted ? 0 : -1, accepted ? text.length() : -1);
        String finalText = text;
        String status = extracted.status();
        return new Extraction(status, finalText, finalText.length(), accepted ? null : extracted.error(), hash,
                PIPELINE_VERSION, List.of(new Page(1, 0, 0, "none", "text", List.of(block))),
                new QualityReport(1, 1, 0, accepted ? 0 : 1, null, List.copyOf(warnings), truncated,
                        truncated || !warnings.isEmpty()));
    }

    private static String safeMessage(Exception failed) {
        if (failed instanceof IllegalArgumentException || failed instanceof IllegalStateException)
            return failed.getMessage() == null ? "处理失败" : failed.getMessage().replaceAll("[\r\n]", " ").substring(0, Math.min(250, failed.getMessage().length()));
        return "文件格式异常或解析器无法处理";
    }

    @PreDestroy public void close() {
        workers.shutdownNow();
        structuredWorker.shutdownNow();
        cloudWorker.shutdownNow();
    }
    private static final class BudgetExceeded extends RuntimeException { }
    private static final class ExtractionPaused extends RuntimeException { }

    private enum Engine {
        TEXT(PIPELINE_VERSION), STRUCTURE(STRUCTURED_PIPELINE_VERSION), VISION(VISION_PIPELINE_VERSION),
        DEEPSEEK_OCR(DEEPSEEK_OCR_PIPELINE_VERSION);

        final String pipeline;
        Engine(String pipeline) { this.pipeline = pipeline; }
    }

    private enum DeepSeekRetryIssue {
        OMITTED("服务未返回该页的识别结果"),
        UNUSABLE("识别结果没有通过质量校验");

        final String reason;
        DeepSeekRetryIssue(String reason) { this.reason = reason; }
    }

    private record DeepSeekRetry(int attempts, DeepSeekRetryIssue issue) { }

    private static final class State {
        final long deadline;
        final Engine engine;
        final Consumer<Progress> onProgress;
        volatile boolean stopped;
        volatile String sourceSha256 = "";
        int totalPages, completedPages, ocrAttempts;
        long pixels;
        boolean partial, truncated;
        boolean unlocatedCapacity;
        Boolean deepSeekVisionAvailable;
        int legacyCapacityBoundary;
        String visionFailure;
        int previousOcrPages;
        final TreeMap<Integer, Page> originalPages = new TreeMap<>();
        final Map<Integer, Page> pages = new TreeMap<>();
        final List<String> warnings = new ArrayList<>();
        final Set<String> limitWarnings = new LinkedHashSet<>();
        final Set<Integer> deepSeekHalfRepairs = new TreeSet<>();
        final Set<Integer> deepSeekHalfFailures = new LinkedHashSet<>();
        final Map<Integer, DeepSeekRetry> deepSeekRetries = new TreeMap<>();
        List<String> previousWarnings = List.of();
        State(long deadline, Engine engine, Consumer<Progress> onProgress) {
            this.deadline = deadline;
            this.engine = engine;
            this.onProgress = onProgress;
        }
        boolean structured() { return engine != Engine.TEXT; }
        boolean vision() { return engine == Engine.VISION; }
        boolean deepSeekOcr() { return engine == Engine.DEEPSEEK_OCR; }
        long maxPagePixels() { return vision() ? DocumentVisionClient.MAX_IMAGE_PIXELS : MAX_PAGE_PIXELS; }
        void pageFailure(String location, Exception failed) {
            String reason = safeMessage(failed);
            if (vision() && visionFailure == null) visionFailure = reason;
            warn(location + "未进入索引：" + reason, false);
        }
        void initialize(int total, String unit, Extraction previous) {
            synchronized (this) {
                check(this);
                totalPages = total;
                if (previous != null && previous.report().totalPages() == total) {
                    previousWarnings = previous.report().warnings();
                    previousOcrPages = previous.report().ocrPages();
                    legacyCapacityBoundary = legacyDeepSeekCapacityBoundary(previous);
                    unlocatedCapacity = previousWarnings.stream().anyMatch(DocumentExtractionLimits::isDocumentCapacity)
                            && !previous.canResumeCharacterLimit();
                    for (Page saved : previous.pages()) {
                        if (saved.page() < 1 || saved.page() > total || !unit.equals(saved.coordinateUnit())) continue;
                        Page page = saved.page() == legacyCapacityBoundary ? markLegacyCapacityBoundary(saved) : saved;
                        if (originalPages.putIfAbsent(page.page(), page) != null) continue;
                        replacePage(page);
                    }
                }
            }
            progress("extracting", 0);
        }
        PrimitiveIterator.OfInt candidates() {
            // A marked boundary page has an omitted tail; repair it before advancing to unprocessed pages.
            // Raw/block truncation has no reliable page boundary, so it cannot be guessed from the last page.
            if (unlocatedCapacity) return IntStream.empty().iterator();
            return IntStream.concat(originalPages.values().stream().filter(DocumentIngestionService::hasCharacterLimit).mapToInt(Page::page),IntStream.concat(
                    IntStream.rangeClosed(1, totalPages).filter(number -> !originalPages.containsKey(number)),
                    originalPages.values().stream().filter(page -> !hasCharacterLimit(page) && !isCompletedPage(page)).mapToInt(Page::page))).iterator();
        }
        void progress(String stage, int currentPage) {
            if (onProgress == null || stopped) return;
            Progress update;
            synchronized (this) { update = new Progress(stage, completedPages, totalPages, currentPage); }
            onProgress.accept(update);
        }
        void pauseBoundary() {
            if (onProgress instanceof PageObserver observer && observer.pauseAtBoundary()) throw new ExtractionPaused();
        }
        boolean canRetryDeepSeekPage(int number) {
            var previous = originalPages.get(number);
            return previous == null || !hasCharacterLimit(previous);
        }
        synchronized void restoreDeepSeekRetry(int number, int attempts) {
            var issue = originalPages.containsKey(number) ? DeepSeekRetryIssue.UNUSABLE : DeepSeekRetryIssue.OMITTED;
            deepSeekRetries.put(number, new DeepSeekRetry(attempts, issue));
        }
        synchronized List<Integer> pendingDeepSeekRetries() {
            return deepSeekRetries.entrySet().stream()
                    .filter(entry -> entry.getValue().attempts() < DEEPSEEK_MAX_AUTO_RETRIES)
                    .map(Map.Entry::getKey).toList();
        }
        synchronized void addDeepSeekRetry(int number, DeepSeekRetryIssue issue) {
            check(this);
            var prior = deepSeekRetries.get(number);
            deepSeekRetries.put(number, new DeepSeekRetry(prior == null ? 0 : prior.attempts(), issue));
            if (prior == null && onProgress instanceof PageObserver observer) observer.recordDeepSeekRetry(number, 0);
        }
        synchronized void beginDeepSeekRetry(int number) {
            check(this);
            var retry = deepSeekRetries.get(number);
            int attempt = retry.attempts() + 1;
            deepSeekRetries.put(number, new DeepSeekRetry(attempt, retry.issue()));
            if (onProgress instanceof PageObserver observer) observer.recordDeepSeekRetry(number, attempt);
        }
        synchronized void clearDeepSeekRetry(int number) {
            if (deepSeekRetries.remove(number) != null && onProgress instanceof PageObserver observer)
                observer.recordDeepSeekRetry(number, -1);
        }
        boolean ocrLimitReached() {
            if (ocrAttempts < MAX_OCR_PAGES) return false;
            String label = vision() ? "多模态识别" : "OCR";
            warn("已达到单次 " + MAX_OCR_PAGES + " 页 " + label + " 上限；再次继续抽取可处理剩余页", true);
            return true;
        }
        boolean completeAttempt(Page page) {
            return completeAttempt(page, "extracting", false);
        }
        boolean completeAttempt(Page page, String stage, boolean provisional) {
            check(this);
            boolean withinBudget = addPage(page, provisional);
            progress(stage, page.page());
            return withinBudget;
        }
        synchronized void warn(String warning, boolean truncated) {
            if (truncated) limitWarnings.add(warning);
            else warnOnce(warning);
            partial = true; this.truncated |= truncated;
        }
        synchronized void warnDeepSeekHalfFailure(int number, String reason) {
            deepSeekHalfFailures.add(number);
            warn("第 " + number + DEEPSEEK_HALF_REPAIR_NOTICE + reason, false);
        }
        synchronized void warnOnce(String warning) { if (warnings.size() < MAX_WARNINGS && !warnings.contains(warning)) warnings.add(warning); }
        private synchronized boolean addPage(Page page, boolean provisional) {
            if (stopped) return false;
            Page original = pages.get(page.page());
            if (original != null && isCompletedPage(original)) return true;
            List<Block> adjusted = new ArrayList<>();
            for (Block block : page.blocks()) {
                boolean index = block.indexed(); String quality = block.quality();
                if (!provisional && !index && !NON_INDEXED_QUALITIES.contains(quality))
                    warn("第 " + page.page() + " 页存在未通过质量门槛的块：" + quality, false);
                adjusted.add(new Block(block.id(), block.type(), block.rawText(), block.cleanText(), block.page(),
                        block.rect(), block.width(), block.height(), block.confidence(), quality, index, -1, -1,
                        block.level(), block.src(), block.latex(), block.latexStatus(), block.latexMessage(),block.markdown(),-1,-1,block.presentation()));
            }
            Page candidate = new Page(page.page(), page.width(), page.height(), page.coordinateUnit(), page.method(), List.copyOf(adjusted), page.label());
            boolean awaitingPictureCrops = isVisionPicturePage(candidate, DocumentIngestionService::isLocatedVisionPicture);
            if (original == null || isCompletedPage(candidate) || awaitingPictureCrops || original.blocks().isEmpty() && !adjusted.isEmpty())
                replacePage(candidate);
            if (!provisional && !isCompletedPage(candidate) && !awaitingPictureCrops)
                warn("第 " + page.page() + " 页没有通过质量校验的正文", false);
            return true;
        }
        private void replacePage(Page page) {
            Page original = pages.put(page.page(), page);
            if (original != null && isCompletedPage(original)) completedPages--;
            if (isCompletedPage(page)) completedPages++;
        }

        private boolean retainedPage(int number) {
            return originalPages.containsKey(number) && originalPages.get(number) == pages.get(number);
        }

        private DocumentPageCleanup.Result cleanPages() {
            var cleaned = DocumentPageCleanup.clean(List.copyOf(pages.values()));
            if (originalPages.isEmpty()) return cleaned;
            StringBuilder text = new StringBuilder();
            List<Page> merged = new ArrayList<>();
            int removed = 0;
            for (Page candidate : cleaned.pages()) {
                Page page = retainedPage(candidate.page()) ? originalPages.get(candidate.page()) : candidate;
                List<Block> blocks = new ArrayList<>();
                for (Block block : page.blocks()) {
                    int start = -1, end = -1;
                    if (block.indexed()) {
                        if (!text.isEmpty()) text.append("\n\n");
                        start = text.length(); text.append(block.cleanText()); end = text.length();
                    }
                    if ("page_furniture".equals(block.quality())) removed++;
                    blocks.add(new Block(block.id(), block.type(), block.rawText(), block.cleanText(), block.page(),
                            block.rect(), block.width(), block.height(), block.confidence(), block.quality(), block.indexed(), start, end,
                            block.level(), block.src(), block.latex(), block.latexStatus(), block.latexMessage(), block.markdown(),
                            -1, -1, block.presentation()));
                }
                merged.add(new Page(page.page(), page.width(), page.height(), page.coordinateUnit(), page.method(), List.copyOf(blocks), page.label()));
            }
            return new DocumentPageCleanup.Result(text.toString(), List.copyOf(merged), removed);
        }

        synchronized Extraction snapshot(String override, String error) {
            var cleaned = cleanPages();
            String acceptedText = cleaned.text();
            List<Block> all = cleaned.pages().stream().flatMap(page -> page.blocks().stream()).toList();
            Double mean = all.stream().filter(block -> block.confidence() != null).mapToDouble(Block::confidence).average().stream().boxed().findFirst().orElse(null);
            int rejected = (int) cleaned.pages().stream().filter(page -> !isCompletedPage(page)
                    && !isVisionPicturePage(page, DocumentIngestionService::isLocatedVisionPicture)).count();
            int ocrPages = Math.max(previousOcrPages, (int) pages.values().stream()
                    .filter(page -> "ocr".equals(page.method()) || DEEPSEEK_OCR_METHOD.equals(page.method())).count());
            boolean retainedIssues = pages.values().stream().filter(page -> retainedPage(page.page()))
                    .flatMap(page -> page.blocks().stream()).anyMatch(block -> !block.indexed()
                            && block.quality() != null && !NON_INDEXED_QUALITIES.contains(block.quality()));
            boolean hasCapacityBoundary = cleaned.pages().stream().anyMatch(DocumentIngestionService::hasCharacterLimit);
            boolean retainedStorageLimit = hasCapacityBoundary;
            var notices = new LinkedHashSet<>(limitWarnings);
            deepSeekRetries.forEach((number, retry) -> notices.add("第 " + number + " 页 DeepSeek OCR 自动重试"
                    + (retry.attempts() == DEEPSEEK_MAX_AUTO_RETRIES
                            ? " " + retry.attempts() + " 次后仍未通过：" : "待继续：") + retry.issue().reason));
            var retainedNotices = new ArrayList<String>();
            for (String warning : previousWarnings) {
                var pageNotice = PAGE_NOTICE.matcher(warning);
                boolean retainedNotice = pageNotice.matches() && retainedPage(Integer.parseInt(pageNotice.group(1)))
                        && (!warning.contains(DEEPSEEK_HALF_REPAIR_NOTICE) || !deepSeekHalfFailures.contains(Integer.parseInt(pageNotice.group(1))));
                boolean storageNotice = DocumentExtractionLimits.isDocumentCapacity(warning)
                        && (unlocatedCapacity || (isLegacyStructureCapacity(warning)
                                ? legacyCapacityBoundary > 0 && retainedPage(legacyCapacityBoundary) : hasCapacityBoundary));
                if (!retainedNotice && !storageNotice && !(BASIC_OCR_NOTICE.equals(warning) && previousOcrPages > 0)) continue;
                if (retainedNotice && !warning.contains("ocr_text_only:") && !warning.contains("已补回版面解析遗漏")
                        && !warning.contains(ADAPTIVE_DPI_NOTICE)) retainedIssues = true;
                retainedStorageLimit |= storageNotice;
                if (storageNotice) notices.add(warning);
                else retainedNotices.add(warning);
            }
            boolean incomplete = partial || retainedIssues || retainedStorageLimit || pages.size() < totalPages || rejected > 0;
            String status = override != null ? override : !acceptedText.isEmpty() ? "ok" : error != null ? "failed" : "empty";
            notices.addAll(warnings);
            notices.addAll(retainedNotices);
            String resultError = acceptedText.isEmpty() ? error != null ? error : notices.isEmpty() ? "没有可提取的正文" : notices.getFirst() : null;
            if (cleaned.removed() > 0) notices.add("已排除 " + cleaned.removed() + " 个跨页重复的页眉/页脚候选，原始块保留在报告中");
            return new Extraction(status, acceptedText, acceptedText.length(), resultError, sourceSha256,
                    engine.pipeline,
                    DocumentCodeContinuations.group(cleaned.pages(), sourceSha256),
                    new QualityReport(totalPages, pages.size(), ocrPages, rejected, mean,
                            notices.stream().limit(MAX_WARNINGS).toList(), truncated || retainedStorageLimit, incomplete));
        }
    }
}
