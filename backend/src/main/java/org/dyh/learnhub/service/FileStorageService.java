package org.dyh.learnhub.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.dyh.learnhub.common.KnowledgeChangedEvent;
import org.dyh.learnhub.common.FileTextExtractedEvent;
import org.dyh.learnhub.entity.FileInfo;
import org.dyh.learnhub.mapper.CategoryMapper;
import org.dyh.learnhub.mapper.FileInfoMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.Color;
import java.awt.Graphics2D;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.HexFormat;
import java.security.MessageDigest;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.dyh.learnhub.service.DocumentCleaningStatus.formulaNeedsReview;

/**
 * 资料的存储与正文抽取。
 *
 * <p>职责：磁盘落盘、元数据入库和正文抽取。上传原件后可手动清洗，
 * 已抽取的正文供检索使用。内容变更通过
 * {@link KnowledgeChangedEvent} 通知增量索引与 wiki 更新。
 *
 * <p>⚠️ 本文件曾被一次脚本误写成 1 个字符（PowerShell 把行数组当成了字符串），
 * 之后按编译产物 `javap` 反查的方法清单逐一对齐重建 —— 改动涉及"批量重写整个文件"时，
 * 必须改用 edit 工具或先备份，不能再用行数组拼接那种写法。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FileStorageService {

    private final FileInfoMapper fileInfoMapper;
    private final CategoryMapper categoryMapper;
    private final DocumentTextService documentTextService;
    private final PdfLayoutExtractor pdfLayoutExtractor;
    private final WordLayoutExtractor wordLayoutExtractor;
    private final TextMathLayout textMathLayout;
    private final ApplicationEventPublisher events;
    private final LearningActivityService learningActivity;
    /** 改名时要同步 kb_chunk 里的冗余标题（检索结果展示用） */
    private final org.dyh.learnhub.mapper.KbChunkMapper kbChunkMapper;
    private final FolderService folderService;
    private DocumentExtractionStore extractionStore = new DocumentExtractionStore();
    private DocumentMediaProcessor mediaProcessor;
    private DocumentDecorativeFigureClient decorativeFigureClient;
    private DocumentBlockRecognition blockRecognition;
    private final java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.locks.ReentrantLock> extractionLocks = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Pattern DEEPSEEK_FAILED_REPAIR = Pattern.compile("^第 (\\d{1,9}) 页 DeepSeek OCR 上下半页补扫");
    private static final Pattern NUMBERED_SCAN_NOTICE = Pattern.compile("^第 (\\d{1,9}) 页");
    private static final String PUBLISHED_FORMULA_REVIEW = "已确认替代原公式:";
    private static final String EMBEDDED_FORMULA_REVIEW = "已在代码块中核对原公式:";
    private static final Pattern LITERAL_CODE_FORMULA = Pattern.compile("(?=.*[=+*/()^-])[A-Za-z0-9_().,+*/=^-]{3,160}");
    private static final Duration DECORATIVE_PASS_BUDGET = Duration.ofSeconds(75);
    private static final Duration DECORATIVE_FIRST_REQUEST_BUDGET = Duration.ofSeconds(50);
    private static final Duration AUTO_OCR_NOISE_BUDGET = Duration.ofSeconds(90);
    private static final Duration SAVED_OCR_NOISE_BUDGET = Duration.ofSeconds(210);

    @org.springframework.beans.factory.annotation.Autowired
    public void setExtractionStore(DocumentExtractionStore extractionStore) { this.extractionStore = extractionStore; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMediaProcessor(DocumentMediaProcessor mediaProcessor) { this.mediaProcessor = mediaProcessor; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDecorativeFigureClient(DocumentDecorativeFigureClient client) { this.decorativeFigureClient = client; }

    @org.springframework.beans.factory.annotation.Autowired
    void setBlockRecognition(DocumentBlockRecognition recognition) { this.blockRecognition = recognition; }

    /** 文件存放目录：后端工作目录下的 uploads/ */
    private Path storageDir() {
        Path dir = Paths.get(System.getProperty("user.dir"), "uploads");
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建上传目录: " + dir, e);
        }
        return dir;
    }

    /** 资料列表：支持分类 / 关键词过滤 */
    public List<Map<String, Object>> list(Long categoryId, String kw) {
        return list(categoryId, kw, null);
    }

    public List<Map<String, Object>> list(Long categoryId, String kw, Long folderId) {
        return fileInfoMapper.selectList(listWrapper(categoryId, kw, folderId)).stream().map(this::toMap).collect(Collectors.toList());
    }

    /**
     * **分页**的资料列表（界面用）。与 {@link #list} 并存而不是替换它：
     * 那个方法还被智能体的 `list_files` 工具用着（它要全量再自己截断），改签名会连带炸掉那条链路。
     *
     * <p>为什么必须分页：界面是 `el-table` 一次渲染全部行，1,000 份资料就是 7,000+ 个单元格 DOM，
     * 没有虚拟滚动 —— 首屏卡顿、滚动掉帧。分页把渲染量压到一个页大小。
     *
     * @param current 页码，从 1 开始
     * @param size    每页条数。上限 **100** —— 与 `MybatisPlusConfig` 里
     *                `PaginationInnerInterceptor.setMaxLimit(100L)` 保持一致（那里是兜底，
     *                这里显式夹一次，免得以后有人调大那边时这里悄悄变成全量）
     */
    public Map<String, Object> page(Long categoryId, String kw, Integer current, Integer size) {
        return page(categoryId, kw, current, size, null);
    }

    public Map<String, Object> page(Long categoryId, String kw, Integer current, Integer size, Long folderId) {
        long pageNo = current == null || current < 1 ? 1 : current;
        long pageSize = size == null || size < 1 ? 20 : Math.min(size, PAGE_SIZE_MAX);
        Page<FileInfo> p = fileInfoMapper.selectPage(new Page<>(pageNo, pageSize), listWrapper(categoryId, kw, folderId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("list", p.getRecords().stream().map(this::toPageRow).toList());
        out.put("total", p.getTotal());
        out.put("page", p.getCurrent());
        out.put("size", p.getSize());
        return out;
    }

    private Map<String, Object> toPageRow(FileInfo info) {
        Map<String, Object> row = toMap(info);
        if (info.getId() != null && info.getId() > 0 && StringUtils.hasText(info.getStoreName()))
            extractionStore.readPendingScanSummary(info.getId(), storageDir().resolve(info.getStoreName())).ifPresent(summary -> {
                row.put("pendingUpgrade", true);
                row.put("scanProgress", summary);
            });
        if ("ok".equals(info.getTextStatus()) && info.getId() != null && info.getId() > 0
                && StringUtils.hasText(info.getStoreName()) && StringUtils.hasText(info.getTextContent())) {
            Path source = storageDir().resolve(info.getStoreName());
            extractionStore.readCoverage(info.getId(), source, info.getSize() == null ? 0 : info.getSize(), info.getTextContent())
                    .ifPresent(coverage -> row.put("extractionCoverage", coverage));
        }
        return row;
    }

    /** 列表与分页共用的过滤条件（两处必须一致，否则"翻页后条数对不上"这类 bug 极难查） */
    private LambdaQueryWrapper<FileInfo> listWrapper(Long categoryId, String kw, Long folderId) {
        LambdaQueryWrapper<FileInfo> wrapper = Wrappers.<FileInfo>lambdaQuery()
                .orderByDesc(FileInfo::getCreatedAt).orderByDesc(FileInfo::getId);
        folderService.validateFilter("file", folderId);
        if (folderId != null) {
            if (folderId == 0) wrapper.isNull(FileInfo::getFolderId);
            else wrapper.eq(FileInfo::getFolderId, folderId);
        }
        if (categoryId != null && categoryId > 0) {
            wrapper.eq(FileInfo::getCategoryId, categoryId);
        }
        if (StringUtils.hasText(kw)) {
            wrapper.like(FileInfo::getOriginName, kw.trim());
        }
        return wrapper;
    }

    /** `origin_name` 的列上限（VARCHAR(255)）—— 超了 MySQL 会直接报 Data too long */
    private static final int NAME_COLUMN_LIMIT = 255;

    /** 每页条数上限：与 `MybatisPlusConfig` 的 `setMaxLimit(100L)` 对齐 */
    private static final int PAGE_SIZE_MAX = 100;

    /**
     * 文件名落库前的规范化：**去控制字符** + **截到列上限**（保留扩展名）。
     *
     * <p>两个都必须做，且都由实测暴露：
     * <ul>
     *   <li><b>控制字符</b>：`StringUtils.cleanPath` 只处理路径分隔符，不碰 `\n`。而文件名里的换行
     *       在前端表格里会被 CSS（`white-space: normal`）折叠成一个空格 —— 界面显示的名字与真实名字
     *       不一致，用户按界面看到的名字去文件系统里找会找不到。</li>
     *   <li><b>超长</b>：上传路径此前对长度没有任何限制，而列是 VARCHAR(255)。文件名超过 255
     *       会让 INSERT 直接失败（严格模式下报 Data too long → 500），用户看到的是"上传失败"却不知为何。</li>
     * </ul>
     * 截断时保留扩展名：扩展名参与"用哪个解析器抽正文"的判断，丢了它就抽不出正文。
     */
    static String normalizeOriginName(String raw) {
        String s = sanitizeControls(raw);
        if (s.isEmpty()) {
            return "unnamed";
        }
        if (s.length() <= NAME_COLUMN_LIMIT) {
            return s;
        }
        String ext = extOf(s);
        if (ext.isEmpty()) {
            return s.substring(0, NAME_COLUMN_LIMIT);
        }
        int keep = NAME_COLUMN_LIMIT - ext.length() - 1;
        return keep <= 0 ? s.substring(0, NAME_COLUMN_LIMIT) : s.substring(0, keep) + "." + ext;
    }

    /** 去掉控制字符（`\n` `\r` `\t` `\0` 与 DEL）并把连续空白压成一个空格（上传与改名共用同一条规则） */
    static String sanitizeControls(String raw) {
        String s = raw == null ? "" : raw;
        // 替换成空格而不是删除，避免两个词粘成一个
        s = s.replaceAll("\\p{Cntrl}", " ").replaceAll("\\s+", " ").trim();
        // 上面是"替换成空格"，所以 `x\u0000y.pdf` 会变成 `x y .pdf` ——
        // 扩展名前的空格一定是这个替换留下的副产物（真实文件名不会这么写），去掉它
        return s.replaceAll("\\s+(\\.\\w{1,20})$", "$1");
    }

    /** 保存上传原件和元数据，等待手动清洗。 */
    @Transactional
    public FileInfo upload(MultipartFile file, Long categoryId) {
        return upload(file, categoryId, null);
    }

    @Transactional
    public FileInfo upload(MultipartFile file, Long categoryId, Long folderId) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("请选择要上传的文件");
        }
        return uploadContent(file.getOriginalFilename(), file::getInputStream, categoryId, folderId, false);
    }

    /**
     * 用**字节数组**入库（智能体的「把论文存进资料库」与 MCP 桥接走这条路）。
     *
     * <p>为什么不复用 MultipartFile：那份接口要求调用方造一个假的上传对象
     * （Spring 的 MockMultipartFile 在 test 作用域里，生产代码拿不到）。
     * 智能体的程序化入库会抽取正文，与流式上传共用落盘和变更通知。
     */
    @Transactional
    public FileInfo uploadBytes(String originName, byte[] bytes, Long categoryId) {
        return uploadBytes(originName, bytes, categoryId, null);
    }

    @Transactional
    public FileInfo uploadBytes(String originName, byte[] bytes, Long categoryId, Long folderId) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("文件内容为空");
        }
        return uploadContent(originName, () -> new ByteArrayInputStream(bytes), categoryId, folderId, true);
    }

    @FunctionalInterface
    private interface UploadSource {
        InputStream open() throws IOException;
    }

    private FileInfo uploadContent(String originName, UploadSource source, Long categoryId, Long folderId,
                                   boolean extractImmediately) {
        Long targetFolder = folderService.requireTarget("file", folderId);
        // cleanPath 只管路径分隔符；normalizeOriginName 再去控制字符并截到列上限。
        // 这里是**所有导入路径的唯一汇聚点**（网页上传 / 智能体存论文 / MCP / 生成 Word），
        // 所以放在这一处就够了，不必在每个调用方各写一遍。
        String name = normalizeOriginName(
                StringUtils.cleanPath(StringUtils.hasText(originName) ? originName.trim() : "unnamed"));
        String ext = extOf(name);
        String storeName = UUID.randomUUID().toString().replace("-", "") + (ext.isEmpty() ? "" : "." + ext);

        Path target = storageDir().resolve(storeName);
        long size;
        try (InputStream input = source.open()) {
            size = Files.copy(input, target);
        } catch (IOException e) {
            if (!(e instanceof FileAlreadyExistsException)) {
                try {
                    Files.deleteIfExists(target);
                } catch (IOException cleanupError) {
                    e.addSuppressed(cleanupError);
                }
            }
            throw new IllegalStateException("文件保存失败: " + e.getMessage(), e);
        }

        FileInfo info = new FileInfo();
        info.setOriginName(name);
        info.setStoreName(storeName);
        info.setSize(size);
        info.setExt(ext);
        info.setCategoryId(categoryId);
        info.setFolderId(targetFolder);
        info.setTextStatus(extractImmediately ? "pending" : "not_processed");
        info.setTextChars(0);
        fileInfoMapper.insert(info);
        learningActivity.record("file", info.getId());
        if (extractImmediately) {
            extractInto(info, target);
        }
        publishChanged(categoryId);
        log.info("文件入库成功: {} ({} bytes) -> {}，正文 {}", name, size, storeName, info.getTextStatus());
        return info;
    }

    /** 内容变更通知：增量索引 / wiki 自动更新靠它（发的是**分类 id**，因为它们决定图谱归属） */
    private void publishChanged(Long... categoryIds) {
        Set<Long> ids = new LinkedHashSet<>();
        for (Long id : categoryIds) {
            if (id != null && id > 0) {
                ids.add(id);
            }
        }
        events.publishEvent(new KnowledgeChangedEvent(ids, "file"));
    }

    /** 启动时补抽：升级前上传、或当时抽取失败/仍在 pending 的资料 */
    public void backfillPendingText() {
        List<FileInfo> todo = fileInfoMapper.selectList(Wrappers.<FileInfo>lambdaQuery()
                .and(w -> w.isNull(FileInfo::getTextStatus)
                        .or().in(FileInfo::getTextStatus, List.of("pending", "failed")))
                .last("LIMIT 200"));
        if (todo.isEmpty()) {
            return;
        }
        int done = 0;
        for (FileInfo item : todo) {
            var lock = extractionLocks.computeIfAbsent(item.getId(), unused -> new java.util.concurrent.locks.ReentrantLock());
            if (!lock.tryLock()) continue;
            try {
                FileInfo info = fileInfoMapper.selectById(item.getId());
                if (info == null || info.getTextStatus() != null && !Set.of("pending", "failed").contains(info.getTextStatus())) continue;
                Path path = storageDir().resolve(info.getStoreName());
                if (!Files.exists(path)) continue;
                extractInto(info, path, false);
                done++;
            } finally { lock.unlock(); }
        }
        log.info("启动补抽正文：{} 条", done);
        if (done > 0) {
            publishChanged(todo.stream().map(FileInfo::getCategoryId).toArray(Long[]::new));
        }
    }

    /**
     * 抽取正文并写回元数据。
     *
     * <p>无论成功失败都写回状态：{@code ok / empty / unsupported / skipped / failed} + 原因。
     * 这样界面上能解释"为什么正文是空的"，而不是留一片空白让用户以为坏了。
     */
    private String extractInto(FileInfo info, Path path) {
        return extractInto(info, path, true);
    }

    private String extractInto(FileInfo info, Path path, boolean trainEligible) {
        return extractInto(info, path, trainEligible, true);
    }

    private String extractInto(FileInfo info, Path path, boolean trainEligible, boolean processMedia) {
        return extractInto(info,path,trainEligible,processMedia,false);
    }

    private String extractInto(FileInfo info, Path path, boolean trainEligible, boolean processMedia, boolean forceLocalScan) {
        return extractInto(info,path,trainEligible,processMedia,forceLocalScan,new DocumentMediaProcessor.LocalScanSession());
    }

    private String extractInto(FileInfo info,Path path,boolean trainEligible,boolean processMedia,boolean forceLocalScan,
                               DocumentMediaProcessor.LocalScanSession localSession) {
        long maxSourceBytes = DocumentIngestionService.maxSourceBytes(info.getExt());
        if (info.getSize() != null && info.getSize() > maxSourceBytes) {
            var skipped = new DocumentTextService.Extracted(DocumentTextService.STATUS_SKIPPED, null,
                    DocumentIngestionService.sourceTooLargeMessage(maxSourceBytes), 0);
            return persistExtraction(info, path, null, skipped, trainEligible);
        }
        DocumentIngestionService.Extraction detailed = documentTextService.extractDetailed(path, info.getExt(), info.getSize());
        boolean structured = detailed != null && DocumentIngestionService.isStructuredPipeline(detailed.pipelineVersion());
        if (detailed != null) detailed = structured ? retainStructuredFormulaReviews(info, detailed) : withConfirmedFormulaCache(info, detailed);
        if (detailed != null && mediaProcessor != null)
            detailed = forceLocalScan && processMedia && !structured
                    ? mediaProcessor.process(info.getId(), path, info.getExt(), detailed, false,true,true,localSession)
                    : mediaProcessor.process(info.getId(), path, info.getExt(), detailed, false,processMedia && !structured);
        if (detailed != null && !processMedia) detailed=restoreRetainedVisualText(info,detailed);
        if (detailed != null) {
            detailed = renderWithOriginalImages(info, path, detailed);
            detailed = reviewOcrNoise(info, path, detailed, AUTO_OCR_NOISE_BUDGET).extraction();
        }
        // Preserve compatibility with lightweight callers/mocks that only implement the old text extractor.
        DocumentTextService.Extracted r = detailed == null ? documentTextService.extract(path, info.getExt(), info.getSize())
                : new DocumentTextService.Extracted(detailed.status(), detailed.text(), detailed.error(), detailed.chars());
        String status = persistExtraction(info, path, detailed, r, trainEligible);
        if (trainEligible && "epub".equalsIgnoreCase(info.getExt()) && Set.of("ok", "empty").contains(status)
                && detailed != null && mediaProcessor != null && mediaProcessor.epubImageOcrConfigured()
                && detailed.pages().stream().flatMap(page -> page.blocks().stream())
                    .anyMatch(block -> "figure".equals(block.type()) && block.src() != null)) {
            events.publishEvent(new EpubIllustrationsImported(info.getId()));
        }
        return status;
    }

    record EpubIllustrationsImported(Long fileId) { }

    private DocumentIngestionService.Extraction renderWithOriginalImages(FileInfo info, Path source,
                                                                          DocumentIngestionService.Extraction extraction) {
        var rendered = DocumentMarkdownWriter.render(extraction);
        if (!"pdf".equalsIgnoreCase(info.getExt()) && !RASTER_IMAGE_EXTENSIONS.contains(String.valueOf(info.getExt()).toLowerCase(Locale.ROOT))
                || !StringUtils.hasText(rendered.sourceSha256())) return rendered;
        if (rendered.pages().stream().flatMap(page -> page.blocks().stream())
                .noneMatch(block -> "low_confidence".equals(block.quality()))) return rendered;
        try {
            var blankStrips = DocumentScanArtifactReview.detect(source, info.getExt(), rendered);
            var checked = DocumentDecorativeReview.discardScanArtifacts(rendered, blankStrips);
            var assets = verifiedAssetNames(info.getId(), source, checked);
            var retained = DocumentDecorativeReview.retainInOriginalImages(checked, info.getExt(),
                    figure -> assets.contains(figure.src())).extraction();
            return retainWordCloudDigits(info, source, retained, assets);
        } catch (IllegalStateException incompatibleOffsets) {
            log.debug("资料 {} 的图片定位无法与 Markdown 对齐，保留待核对内容", info.getId());
            return rendered;
        }
    }

    private DocumentIngestionService.Extraction retainWordCloudDigits(FileInfo info, Path source,
                                                                      DocumentIngestionService.Extraction extraction,
                                                                      Set<String> assets) {
        java.util.function.Predicate<DocumentIngestionService.Block> verified = figure -> assets.contains(figure.src());
        var candidates = DocumentDecorativeReview.singleDigitCandidates(extraction, info.getExt(), verified).stream()
                .filter(item -> item.page() <= 2 || describedAsWordCloud(item.figure()))
                .sorted(java.util.Comparator.comparing((DocumentDecorativeReview.Candidate item) -> !describedAsWordCloud(item.figure()))
                        .thenComparingInt(DocumentDecorativeReview.Candidate::page)).toList();
        if (candidates.isEmpty()) return extraction;

        record FigureAsset(int page, String asset) { }
        var recorded = new LinkedHashMap<FigureAsset, String>();
        currentExtraction(info).filter(old -> extraction.sourceSha256().equals(old.sourceSha256())).ifPresent(old -> {
            for (var page : old.pages()) for (var block : page.blocks()) {
                var decision = DocumentDecorativeReview.previousDecision(block);
                if (decision != null && "word_cloud".equals(DocumentDecorativeReview.decorativeKind(decision.response())))
                    recorded.putIfAbsent(new FigureAsset(page.page(), decision.asset()), decision.response());
            }
        });
        var evidence = new ArrayList<DocumentDecorativeReview.Evidence>();
        boolean canClassify = decorativeFigureClient != null && decorativeFigureClient.configured();
        int requests = 0;
        long deadline = System.nanoTime() + DECORATIVE_PASS_BUDGET.toNanos();
        for (var item : candidates) {
            if (Thread.currentThread().isInterrupted()) return extraction;
            String src = item.figure().src();
            String verdict = recorded.get(new FigureAsset(item.page(), src));
            long remaining = deadline - System.nanoTime();
            if (verdict == null && canClassify && requests < 2 && remaining > 0) {
                requests++;
                try {
                    verdict = classifyDecorativeFigure(info.getId(), source, extraction, src,
                            Duration.ofNanos(Math.min(remaining, DECORATIVE_FIRST_REQUEST_BUDGET.toNanos())));
                    canClassify = verdict != null;
                } catch (IOException | IllegalArgumentException missing) {
                    continue;
                }
            }
            if ("word_cloud".equals(DocumentDecorativeReview.decorativeKind(verdict)))
                evidence.add(new DocumentDecorativeReview.Evidence(item.page(), item.figure().id(), verdict));
        }
        return evidence.isEmpty() ? extraction
                : DocumentDecorativeReview.applySingleDigits(extraction, info.getExt(), verified, evidence).extraction();
    }

    private static boolean describedAsWordCloud(DocumentIngestionService.Block figure) {
        if (!figure.indexed() || !"recognized".equals(figure.quality()) || figure.cleanText() == null) return false;
        String description = figure.cleanText().toLowerCase(Locale.ROOT);
        return description.contains("词云") || description.contains("word cloud");
    }

    private Set<String> verifiedAssetNames(Long id, Path source, DocumentIngestionService.Extraction extraction) {
        return extractionStore.assets(id, source, extraction).stream().map(DocumentExtractionStore.Asset::name)
                .collect(Collectors.toSet());
    }

    private String classifyDecorativeFigure(Long id, Path source, DocumentIngestionService.Extraction extraction,
                                            String src, Duration timeout) throws IOException {
        String hash = src.substring("assets/".length(), src.length() - ".png".length());
        return decorativeFigureClient.classify(extractionStore.asset(id, source, extraction, hash), timeout);
    }

    /** Cache-only layout migration also retains previously accepted local OCR tied to identical image bytes. */
    private DocumentIngestionService.Extraction restoreRetainedVisualText(FileInfo info,DocumentIngestionService.Extraction next) {
        var previous=currentExtraction(info);
        if(previous.isEmpty() || !java.util.Objects.equals(previous.get().sourceSha256(),next.sourceSha256())) return next;
        Map<String,DocumentIngestionService.Block> retained=new LinkedHashMap<>();
        for(var page:previous.get().pages()) for(var block:page.blocks())
            if(block.indexed() && ("recognized".equals(block.quality())
                    || block.presentation()!=null && StringUtils.hasText(block.presentation().questionText())) && block.src()!=null
                    && block.src().matches("assets/[a-f0-9]{64}\\.png") && !block.id().contains("-vision-formula-"))
                retained.putIfAbsent(block.src(),block);
        if(retained.isEmpty()) return next;
        List<DocumentIngestionService.Page> pages=new ArrayList<>();
        boolean restored=false;
        for(var page:next.pages()) {
            List<DocumentIngestionService.Block> blocks=new ArrayList<>();
            for(var block:page.blocks()) {
                var old=retained.get(block.src());
                boolean imageQuestion = old!=null && old.presentation()!=null && StringUtils.hasText(old.presentation().questionText());
                if(!block.indexed() && old!=null && Set.of("figure","image","formula").contains(block.type())
                        && !(imageQuestion && "formula".equals(block.type()))) {
                    var presentation=block.presentation();
                    if (imageQuestion) {
                        var oldPresentation=old.presentation();
                        if (presentation==null) presentation=oldPresentation;
                        else if (!StringUtils.hasText(presentation.questionText())) {
                            presentation=new DocumentIngestionService.Presentation(presentation.groupId(),presentation.placement(),
                                    presentation.widthPx(),presentation.heightPx(),presentation.align(),presentation.sourceRef(),
                                    oldPresentation.questionText());
                        }
                    }
                    blocks.add(new DocumentIngestionService.Block(block.id(),old.type(),block.rawText(),old.cleanText(),block.page(),
                            block.rect(),block.width(),block.height(),old.confidence(),old.quality(),true,-1,-1,block.level(),block.src(),
                            old.latex(),old.latexStatus(),old.latexMessage(),null,-1,-1,presentation));
                    restored=true;
                } else blocks.add(block);
            }
            pages.add(new DocumentIngestionService.Page(page.page(),page.width(),page.height(),page.coordinateUnit(),page.method(),List.copyOf(blocks),page.label()));
        }
        if(!restored) return next;
        return new DocumentIngestionService.Extraction("ok",next.text(),next.chars(),null,next.sourceSha256(),next.pipelineVersion(),
                List.copyOf(pages),next.report());
    }

    private String persistExtraction(FileInfo info, Path path, DocumentIngestionService.Extraction detailed,
                                     DocumentTextService.Extracted r, boolean trainEligible) {
        return persistExtraction(info,path,detailed,r,trainEligible,false);
    }

    private String persistExtraction(FileInfo info, Path path, DocumentIngestionService.Extraction detailed,
                                     DocumentTextService.Extracted r, boolean trainEligible, boolean replaceGeneratedProse) {
        return persistExtraction(info, path, detailed, r, trainEligible, replaceGeneratedProse, Set.of());
    }

    private String persistExtraction(FileInfo info, Path path, DocumentIngestionService.Extraction detailed,
                                     DocumentTextService.Extracted r, boolean trainEligible, boolean replaceGeneratedProse,
                                     Set<BlockRecognitionRef> verifiedTableSources) {
        return persistExtraction(info, path, detailed, r, trainEligible, replaceGeneratedProse, verifiedTableSources, Set.of());
    }

    private String persistExtraction(FileInfo info, Path path, DocumentIngestionService.Extraction detailed,
                                     DocumentTextService.Extracted r, boolean trainEligible, boolean replaceGeneratedProse,
                                     Set<BlockRecognitionRef> verifiedTableSources, Set<BlockRecognitionRef> confirmedBatchSources) {
        boolean hadReliableVersion = "ok".equals(info.getTextStatus()) && StringUtils.hasText(info.getTextContent());
        if (hadReliableVersion && detailed != null && "ok".equals(r.status())
                && losesReliableEvidence(info, detailed, replaceGeneratedProse, currentExtraction(info), verifiedTableSources, confirmedBatchSources)) {
            FileInfo failure=new FileInfo(); failure.setId(info.getId());
            failure.setTextError("本次处理未覆盖上次可靠原文，已保留上次正文和定位；请检查抽取报告或重试");
            fileInfoMapper.updateById(failure);
            return "preserved";
        }
        if (detailed != null && detailed.sourceSha256() != null && !detailed.sourceSha256().isBlank()) {
            try { extractionStore.save(info.getId(), path, detailed); }
            catch (IOException error) {
                log.warn("抽取定位报告保存失败：资料 {}", info.getId());
                r = new DocumentTextService.Extracted(DocumentTextService.STATUS_FAILED, null,
                        "抽取定位报告保存失败，请重新抽取；原文件已保留", 0);
            }
        }
        if (hadReliableVersion && !"ok".equals(r.status())) {
            FileInfo failure = new FileInfo(); failure.setId(info.getId());
            failure.setTextError("本次处理未产生可靠正文，已保留上次可用版本：" + String.valueOf(r.error()));
            fileInfoMapper.updateById(failure);
            return "preserved";
        }
        info.setTextStatus(r.status());
        info.setTextContent(r.text());
        info.setTextChars(r.chars());
        info.setTextError(r.error());
        info.setExtractedAt(LocalDateTime.now());
        // Background conversion must not overwrite a concurrent rename/category/summary edit.
        FileInfo patch = new FileInfo(); patch.setId(info.getId()); patch.setTextStatus(info.getTextStatus());
        patch.setTextContent(info.getTextContent()); patch.setTextChars(info.getTextChars());
        patch.setTextError(info.getTextError()); patch.setExtractedAt(info.getExtractedAt());
        fileInfoMapper.updateById(patch);
        if (trainEligible && "ok".equals(r.status()) && StringUtils.hasText(r.text())) {
            events.publishEvent(new FileTextExtractedEvent(info.getId(), info.getOriginName(), r.text()));
        }
        return r.status();
    }

    /** Partial parser/model failures must not silently remove previously verified source evidence. */
    private boolean losesReliableEvidence(FileInfo info,DocumentIngestionService.Extraction next) {
        return losesReliableEvidence(info,next,false);
    }

    private boolean losesReliableEvidence(FileInfo info,DocumentIngestionService.Extraction next,boolean replaceGeneratedProse) {
        return losesReliableEvidence(info, next, replaceGeneratedProse, currentExtraction(info));
    }

    private boolean losesReliableEvidence(FileInfo info, DocumentIngestionService.Extraction next, boolean replaceGeneratedProse,
                                          java.util.Optional<DocumentIngestionService.Extraction> previous) {
        return losesReliableEvidence(info, next, replaceGeneratedProse, previous, Set.of());
    }

    private boolean losesReliableEvidence(FileInfo info, DocumentIngestionService.Extraction next, boolean replaceGeneratedProse,
            java.util.Optional<DocumentIngestionService.Extraction> previous, Set<BlockRecognitionRef> verifiedTableSources) {
        return losesReliableEvidence(info, next, replaceGeneratedProse, previous, verifiedTableSources, Set.of());
    }

    private boolean losesReliableEvidence(FileInfo info, DocumentIngestionService.Extraction next, boolean replaceGeneratedProse,
            java.util.Optional<DocumentIngestionService.Extraction> previous, Set<BlockRecognitionRef> verifiedTableSources,
            Set<BlockRecognitionRef> confirmedBatchSources) {
        boolean currentScan=DocumentIngestionService.isCurrentStructuredPipeline(next.pipelineVersion());
        boolean forceReplacement=replaceGeneratedProse && currentScan;
        boolean replacementVerified=forceReplacement && previous.isPresent() && completeReplacementCoverage(previous.get(),next);
        var nextPages = previous.isEmpty() ? Map.<Integer, DocumentIngestionService.Page>of()
                : next.pages().stream().collect(Collectors.toMap(DocumentIngestionService.Page::page, page -> page, (first, duplicate) -> first));
        // Full-page coverage is not proof that a previously accepted equation or image description survived.
        if (currentScan && previous.isPresent()) {
            for (var oldPage:previous.get().pages()) {
                var newPage = nextPages.get(oldPage.page());
                String after = null;
                Set<String> newFormulaEvidence = null;
                for (var old:oldPage.blocks()) {
                    if (!old.indexed() || !Set.of("formula","figure","image").contains(String.valueOf(old.type()))) continue;
                    if (confirmedBatchCorrection(confirmedBatchSources, previous.get(), next, old, newPage)) continue;
                    if (replacementVerified && !"formula".equals(old.type())) continue;
                    if (supersededAutomaticImageText(previous.get(),next,oldPage,newPage,old)) continue;
                    if ("formula".equals(old.type())) {
                        if (newFormulaEvidence == null) newFormulaEvidence = indexedFormulaEvidence(newPage);
                        if (preservesPublishedFormula(previous.get(), next, oldPage, newPage, old, newFormulaEvidence)) continue;
                    } else {
                        String before = normalizeEvidence(old.cleanText());
                        if (before.isBlank()) continue;
                        if (after == null) after = indexedEvidence(newPage);
                        if (after.contains(before)) continue;
                    }
                    return true;
                }
            }
        }
        // Only explicit forced regeneration can retire old automatic prose. Formula checks above are unconditional.
        if (forceReplacement) return !replacementVerified;
        if (!next.report().partial() && !next.report().truncated()) return false;
        if (previous.isEmpty()) {
            if (!next.report().truncated() && next.report().processedPages()>=next.report().totalPages()) return false;
            if (sameLegacyPdfCoverage(info,next)) return false;
            String before=DocumentExtractionStore.visibleText(info.getTextContent()).replaceAll("\\s+","");
            String after=DocumentExtractionStore.visibleText(next.text()).replaceAll("\\s+","");
            return !before.isBlank() && !after.contains(before);
        }
        for (var oldPage:previous.get().pages()) {
            var newPage = nextPages.get(oldPage.page());
            String after = null;
            for (var block:oldPage.blocks()) {
                if (!block.indexed()) continue;
                if (newPage==null) return true;
                if (confirmedBatchCorrection(confirmedBatchSources, previous.get(), next, block, newPage)) continue;
                if (verifiedTableSources.contains(new BlockRecognitionRef(oldPage.page(), block.id()))
                        && isTableRepairSource(block)) continue;
                if (supersededAutomaticImageText(previous.get(),next,oldPage,newPage,block)) continue;
                if (confirmedSameVersionCorrection(previous.get(),next,block,newPage)) continue;
                if ("formula".equals(block.type()) && excludedPublishedFormula(previous.get(), next, oldPage, newPage, block)) continue;
                if ("formula".equals(block.type()) && java.util.Objects.equals(oldPage.coordinateUnit(),newPage.coordinateUnit())
                        && newPage.blocks().stream().anyMatch(value -> value.indexed() && "formula".equals(value.type())
                        && "已人工核对".equals(value.latexMessage()) && overlappingFormulaRegion(block,value))) continue;
                if (previous.get().pipelineVersion().equals(next.pipelineVersion())
                        && newPage.blocks().stream().anyMatch(value -> value.id().equals(block.id()) && "superseded_by_formula".equals(value.quality()))
                        && newPage.blocks().stream().anyMatch(value -> value.indexed() && "formula".equals(value.type()))) continue;
                String before=normalizeEvidence(block.cleanText());
                if (before.isBlank()) continue;
                if (after == null) after = indexedEvidence(newPage);
                if (!after.contains(before)) {
                    if (coveredByCompletedScan(previous.get(), next, oldPage, newPage, block)) continue;
                    log.warn("资料布局覆盖校验未通过：id={} page={} block={} type={} quality={} priorChars={} pageChars={}",
                            info.getId(),oldPage.page(),block.id(),block.type(),block.quality(),before.length(),after.length());
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean confirmedBatchCorrection(Set<BlockRecognitionRef> confirmed, DocumentIngestionService.Extraction previous,
            DocumentIngestionService.Extraction next, DocumentIngestionService.Block before, DocumentIngestionService.Page afterPage) {
        return afterPage != null && confirmed.contains(new BlockRecognitionRef(before.page(), before.id()))
                && previous.sourceSha256().equals(next.sourceSha256()) && previous.pipelineVersion().equals(next.pipelineVersion())
                && afterPage.blocks().stream().anyMatch(block -> block.indexed() && before.id().equals(block.id())
                        && before.page() == block.page() && Arrays.equals(before.rect(), block.rect())
                        && java.util.Objects.equals(before.rawText(), block.rawText())
                        && java.util.Objects.equals(before.src(), block.src())
                        && DocumentBlockReview.CONFIRMED.equals(block.latexMessage()));
    }

    private static String formulaEvidence(DocumentIngestionService.Block block) {
        return StringUtils.hasText(block.latex()) ? block.latex() : java.util.Objects.toString(block.cleanText(), "");
    }

    private static Set<String> indexedFormulaEvidence(DocumentIngestionService.Page page) {
        if (page == null) return Set.of();
        return page.blocks().stream().filter(block -> block.indexed() && "formula".equals(block.type()))
                .map(block -> normalizeEvidence(formulaEvidence(block))).filter(formula -> !formula.isBlank())
                .collect(Collectors.toSet());
    }

    private static boolean preservesPublishedFormula(DocumentIngestionService.Extraction previous,
                                                      DocumentIngestionService.Extraction next,
                                                      DocumentIngestionService.Page oldPage,
                                                      DocumentIngestionService.Page newPage,
                                                      DocumentIngestionService.Block old, Set<String> newFormulaEvidence) {
        if (newPage == null) return false;
        String latex = normalizeEvidence(formulaEvidence(old));
        // A confirmed correction at the same physical region can supersede the old transcription.
        return newFormulaEvidence.contains(latex) || confirmedSameVersionCorrection(previous, next, old, newPage)
                || excludedPublishedFormula(previous, next, oldPage, newPage, old)
                || confirmedEmbeddedFormula(previous, next, oldPage, newPage, old)
                || java.util.Objects.equals(oldPage.coordinateUnit(), newPage.coordinateUnit())
                && newPage.blocks().stream().anyMatch(block -> block.indexed()
                && ("formula".equals(block.type()) && DocumentBlockReview.CONFIRMED.equals(block.latexMessage())
                && overlappingFormulaRegion(old, block)
                || ("formula".equals(block.type())
                || ("markdown".equals(block.type()) || "code".equals(block.type())) && StringUtils.hasText(block.markdown()))
                && block.latexMessage() != null && block.latexMessage().contains(PUBLISHED_FORMULA_REVIEW)
                && StringUtils.hasText(previous.sourceSha256())
                && previous.sourceSha256().equals(next.sourceSha256())
                && matchesPublishedFormulaReview(previous, oldPage, newPage, old, block)));
    }

    private static boolean matchesPublishedFormulaReview(DocumentIngestionService.Extraction published,
            DocumentIngestionService.Page oldPage, DocumentIngestionService.Page page,
            DocumentIngestionService.Block old, DocumentIngestionService.Block resolved) {
        String proof = publishedFormulaReview(published, oldPage, old);
        boolean original = sameFormulaRegion(old, resolved);
        String manual = hasExactRecognitionArea(oldPage, resolved.rect()) && hasExactRecognitionArea(page, resolved.rect())
                ? publishedCropProof(proof, resolved.rect()) : null;
        return resolved.latexMessage().lines().anyMatch(value -> original && value.equals(proof) || value.equals(manual));
    }

    private static String publishedCropProof(String proof, double[] rect) {
        return proof + "/crop/" + sha256Hex(Arrays.toString(rect));
    }

    private static String publishedFormulaReview(DocumentIngestionService.Extraction published, DocumentIngestionService.Page page,
                                                 DocumentIngestionService.Block formula) {
        return PUBLISHED_FORMULA_REVIEW + sha256Hex(published.sourceSha256() + "\n" + blockRecognitionFingerprint(page, formula));
    }

    private static boolean excludedPublishedFormula(DocumentIngestionService.Extraction published,
            DocumentIngestionService.Extraction candidate, DocumentIngestionService.Page oldPage,
            DocumentIngestionService.Page newPage, DocumentIngestionService.Block old) {
        if (!alignedPublishedFormula(published, candidate, oldPage, newPage, old)) return false;
        return newPage.blocks().stream().filter(DocumentBlockReview::isPublishedFormulaExclusion)
                .anyMatch(block -> block.page() == old.page() && Arrays.equals(block.rect(), old.rect())
                        && publishedFormulaExclusionId(published, oldPage, old).equals(block.id()));
    }

    private static String publishedFormulaExclusionId(DocumentIngestionService.Extraction published,
            DocumentIngestionService.Page page, DocumentIngestionService.Block formula) {
        return DocumentBlockReview.PUBLISHED_FORMULA_EXCLUSION + "-" + sha256Hex(publishedFormulaReview(published, page, formula));
    }

    private static String indexedEvidence(DocumentIngestionService.Page page) {
        if (page == null) return "";
        return page.blocks().stream().filter(DocumentIngestionService.Block::indexed)
                .map(block -> normalizeEvidence(block.cleanText())).collect(Collectors.joining());
    }

    private static boolean completeReplacementCoverage(DocumentIngestionService.Extraction previous,
                                                        DocumentIngestionService.Extraction next) {
        if (!"ok".equals(next.status()) || !StringUtils.hasText(next.sourceSha256())
                || !next.sourceSha256().equals(previous.sourceSha256()) || next.report().totalPages()<1
                || next.report().processedPages()!=next.report().totalPages() || next.completedPages()!=next.report().totalPages()
                || next.report().rejectedPages()!=0 || next.report().truncated()) return false;
        if (DocumentExtractionLimits.fromWarnings(next.report().warnings()).stream().anyMatch(limit -> "document_capacity".equals(limit.code()))) return false;
        var pages=next.pages().stream().collect(Collectors.toMap(DocumentIngestionService.Page::page,page -> page,(first,ignored) -> first));
        if (pages.size()!=next.report().totalPages()) return false;
        String method=extractionMethod(next).pageMethod();
        for (int number=1;number<=next.report().totalPages();number++) {
            var page=pages.get(number);
            if (page==null || !(method.equals(page.method()) || "blank".equals(page.method()))
                    || !Double.isFinite(page.width()) || !Double.isFinite(page.height()) || page.width()<=0 || page.height()<=0) return false;
        }
        for (var old:previous.pages()) {
            var page=pages.get(old.page());
            if (page==null || !java.util.Objects.equals(old.coordinateUnit(),page.coordinateUnit())
                    || !Double.isFinite(old.width()) || !Double.isFinite(old.height())
                    || Math.abs(old.width()-page.width())>.5 || Math.abs(old.height()-page.height())>.5) return false;
        }
        return true;
    }

    /** Model-generated descriptions are historical annotations, not verified transcription of the source. */
    private static boolean supersededAutomaticImageText(DocumentIngestionService.Extraction previous,
                                                        DocumentIngestionService.Extraction next,
                                                        DocumentIngestionService.Page oldPage,
                                                        DocumentIngestionService.Page newPage,
                                                        DocumentIngestionService.Block old) {
        if (!Set.of("figure","image").contains(String.valueOf(old.type())) || !"recognized".equals(old.quality())
                || old.confidence()!=null || old.latexMessage()==null
                || !(old.latexMessage().startsWith("视觉模型仅描述可见事实")
                    || old.latexMessage().startsWith("视觉识别未完成；本地 OCR"))) return false;
        return DocumentIngestionService.STRUCTURED_PIPELINE_VERSION.equals(next.pipelineVersion())
                && "ok".equals(next.status()) && previous.sourceSha256().equals(next.sourceSha256())
                && !next.report().truncated() && next.report().totalPages()>0
                && next.report().processedPages()==next.report().totalPages() && next.completedPages()==next.report().totalPages()
                && newPage!=null && "ocr".equals(newPage.method())
                && java.util.Objects.equals(oldPage.coordinateUnit(),newPage.coordinateUnit())
                && Math.abs(oldPage.width()-newPage.width())<=.5 && Math.abs(oldPage.height()-newPage.height())<=.5;
    }

    /** A complete new scan can correct native spelling while proving that the same source region is covered. */
    private static boolean coveredByCompletedScan(DocumentIngestionService.Extraction previous,
                                                   DocumentIngestionService.Extraction next,
                                                   DocumentIngestionService.Page oldPage,
                                                   DocumentIngestionService.Page newPage,
                                                   DocumentIngestionService.Block oldBlock) {
        if (!DocumentIngestionService.STRUCTURED_PIPELINE_VERSION.equals(next.pipelineVersion())
                || next.pipelineVersion().equals(previous.pipelineVersion())
                || !next.sourceSha256().equals(previous.sourceSha256()) || next.report().truncated()
                || next.report().processedPages() != next.report().totalPages()
                || next.completedPages() != next.report().totalPages()
                || !java.util.Objects.equals(oldPage.coordinateUnit(), newPage.coordinateUnit())
                || Math.abs(oldPage.width()-newPage.width()) > .5 || Math.abs(oldPage.height()-newPage.height()) > .5
                || !Set.of("para", "heading", "text", "list").contains(String.valueOf(oldBlock.type()))
                || oldBlock.rect() == null || oldBlock.rect().length != 4) return false;
        double[] old = oldBlock.rect();
        double area = Math.max(0, old[2]-old[0]) * Math.max(0, old[3]-old[1]);
        if (area <= 0 || !Double.isFinite(area)) return false;
        // Native PDF boxes include font ascent/leading; OCR boxes tightly enclose glyphs. Never expand horizontally.
        double verticalAllowance="pt".equals(oldPage.coordinateUnit())?Math.min(3,Math.max(0,old[3]-old[1])*.2):0;
        var covered=newPage.blocks().stream().filter(block -> block.indexed() && "accepted".equals(block.quality())
                && block.confidence() != null && block.confidence() >= .85 && block.rect() != null && block.rect().length == 4
                && Set.of("para", "heading", "text", "list").contains(String.valueOf(block.type())))
                .map(block -> {
                    double[] rect = block.rect();
                    return new ScanCoverageRect(Math.max(old[0],rect[0]),Math.max(old[1],rect[1]-verticalAllowance),
                            Math.min(old[2],rect[2]),Math.min(old[3],rect[3]+verticalAllowance));
                }).filter(rect -> Double.isFinite(rect.left()) && Double.isFinite(rect.top()) && Double.isFinite(rect.right())
                        && Double.isFinite(rect.bottom()) && rect.right()>rect.left() && rect.bottom()>rect.top()).toList();
        double[] edges=covered.stream().flatMapToDouble(rect -> java.util.stream.DoubleStream.of(rect.left(),rect.right())).distinct().sorted().toArray();
        double union=0;
        for (int i=1;i<edges.length;i++) {
            double left=edges[i-1],right=edges[i],height=0,bottom=Double.NEGATIVE_INFINITY;
            var strips=covered.stream().filter(rect -> rect.left()<right && rect.right()>left)
                    .sorted(java.util.Comparator.comparingDouble(ScanCoverageRect::top)).toList();
            for (var strip:strips) if (strip.bottom()>bottom) {
                height+=strip.bottom()-Math.max(strip.top(),bottom);
                bottom=strip.bottom();
            }
            union+=(right-left)*height;
            if (union/area>=.8) return true;
        }
        return false;
    }

    private record ScanCoverageRect(double left,double top,double right,double bottom) { }

    private static String normalizeEvidence(String text) {
        if(text==null) return "";
        String references=text.replaceAll("\\[\\^fn-([A-Za-z0-9_-]+)]","脚注$1")
                .replaceAll("\\[\\^en-([A-Za-z0-9_-]+)]","尾注$1")
                .replaceAll("\\[(脚注|尾注)([^]\\r\\n]+)]","$1$2");
        return DocumentExtractionStore.visibleText(references).replaceAll("\\s+","");
    }

    /** A legacy PDF body may already cover only its first 300 pages; MD can legitimately change reading order. */
    private boolean sameLegacyPdfCoverage(FileInfo info,DocumentIngestionService.Extraction next) {
        if (!"pdf".equalsIgnoreCase(info.getExt()) || next.report().totalPages()<1) return false;
        int expected=Math.min(next.report().totalPages(),DocumentTextService.MAX_PDF_PAGES);
        if (next.report().processedPages()<expected || next.report().warnings().size()>=200
                || next.report().truncated() && next.report().warnings().stream()
                        .noneMatch(warning -> warning.equals("PDF 超过 300 页，仅处理前 300 页")
                                || warning.equals("PDF 超过 500 页，仅处理前 500 页"))
                || next.report().warnings().stream().anyMatch(warning -> warning.matches("第\\s+\\d+\\s+页未进入索引：.*")
                        || warning.contains("40 万") || warning.contains("20000 块") || warning.contains("120 秒任务预算")
                        || warning.contains("文档抽取被中断") || warning.contains("20 页 OCR 上限") || warning.contains("8000 万像素预算"))) return false;
        var pages=next.pages().stream().map(DocumentIngestionService.Page::page).collect(java.util.stream.Collectors.toSet());
        if (!java.util.stream.IntStream.rangeClosed(1,expected).allMatch(pages::contains)) return false;
        Path source=storageDir().resolve(info.getStoreName());
        try {
            if (!java.util.Objects.equals(info.getTextContent(),DocumentTextService.legacyPdfText(source))) return false;
        } catch(IOException failed) { return false; }
        var empty=next.pages().stream().filter(page -> page.page()<=expected
                && page.blocks().stream().noneMatch(DocumentIngestionService.Block::indexed)).toList();
        if (!empty.isEmpty()) try(var pdf=org.apache.pdfbox.Loader.loadPDF(source.toFile())) {
            var stripper=new org.apache.pdfbox.text.PDFTextStripper();
            for(var page:empty) {
                stripper.setStartPage(page.page()); stripper.setEndPage(page.page());
                if (!DocumentTextService.tidy(stripper.getText(pdf)).isBlank()) return false;
            }
        } catch(IOException failed) { return false; }
        return true;
    }

    public int pendingMediaRegions(Long id) {
        return currentExtraction(require(id)).map(value -> (int)value.pages().stream().flatMap(page -> page.blocks().stream())
                .filter(block -> "pending".equals(block.quality()) && !block.id().endsWith("-local-scan")).count()
                + DocumentMediaProcessor.pendingLocalScans(value)).orElse(0);
    }

    /** 手动重新抽取正文 */
    public Map<String, Object> reextract(Long id) {
        return reextract(id, true);
    }

    public Map<String, Object> reextract(Long id, boolean processMedia) {
        return reextract(id,processMedia,false);
    }

    /** A forced migration scans Office image text afresh without forcing a paid visual-model request. */
    public Map<String, Object> reextract(Long id, boolean processMedia, boolean forceLocalScan) {
        return reextract(id,processMedia,forceLocalScan,new DocumentMediaProcessor.LocalScanSession());
    }

    public Map<String,Object> reextract(Long id,boolean processMedia,boolean forceLocalScan,DocumentMediaProcessor.LocalScanSession localSession) {
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请等待当前任务完成");
        try {
        FileInfo info = require(id);
        Path path = storageDir().resolve(info.getStoreName());
        if (!Files.exists(path)) {
            throw new IllegalStateException("文件已丢失: " + info.getStoreName());
        }
        if (processMedia && "epub".equalsIgnoreCase(info.getExt()) && mediaProcessor != null
                && mediaProcessor.epubImageOcrConfigured()) forceLocalScan = true;
        long size = info.getSize() == null ? path.toFile().length() : info.getSize();
        if (size <= DocumentIngestionService.maxSourceBytes(info.getExt()) && documentTextService.prefersStructured(info.getExt()))
            return extractInBackground(id, true, false, ignored -> { });
        // Keep the source-verified native Office body while refreshing its embedded images in place.
        // Reparsing first can replace reliable local image OCR with an older visual cache before the HQ scan is saved.
        if (forceLocalScan && processMedia && "epub".equalsIgnoreCase(info.getExt()) && isCurrentMarkdown(id))
            return processMedia(id, false, true, localSession);
        if (forceLocalScan && processMedia && size <= DocumentIngestionService.maxSourceBytes(info.getExt())
                && DocumentFormatAdapter.structured(info.getExt()) && currentExtraction(info).filter(value ->
                    DocumentIngestionService.PIPELINE_VERSION.equals(value.pipelineVersion()) && "markdown".equals(value.format())
                    && "ok".equals(value.status()) && !value.report().truncated() && value.report().totalPages() > 0
                    && value.completedPages() == value.report().totalPages()
                    && value.report().processedPages() == value.report().totalPages()).isPresent())
            return processMedia(id,false,true,localSession);
        if ("preserved".equals(extractInto(info, path, false, processMedia,forceLocalScan,localSession)))
            throw new IllegalStateException("本次抽取未通过或无法保存，已保留上次可用正文和定位");
        publishChanged(info.getCategoryId());
        return detailMap(id);
        } finally { lock.unlock(); }
    }

    public enum CleaningMethod {
        DEFAULT("ocr"), OCR("ocr"), VISION("vision"), DEEPSEEK_OCR(DocumentIngestionService.DEEPSEEK_OCR_METHOD);

        private final String pageMethod;
        CleaningMethod(String pageMethod) { this.pageMethod = pageMethod; }
        String pageMethod() { return pageMethod; }
        boolean cloud() { return this == VISION || this == DEEPSEEK_OCR; }
    }

    public interface PauseAwareProgress extends Consumer<DocumentIngestionService.Progress> {
        boolean pauseRequested();
        default Map<Integer, Integer> deepSeekRetryAttempts() { return Map.of(); }
        default void recordDeepSeekRetry(int page, int attempts) { }
    }

    public record CloudFormulaReviewScan(String version, String sourceRevision, String artifactRevision) { }

    /** Saves one bounded batch against the original revision before the job refreshes the index. */
    public Map<String, Object> extractInBackground(Long id, boolean structured, boolean resume,
                                                   Consumer<DocumentIngestionService.Progress> progress) {
        return extractInBackground(id,structured,resume,progress,false);
    }

    /** Only explicit forced regeneration may replace prior automatic prose after complete source coverage. */
    public Map<String, Object> extractInBackground(Long id, boolean structured, boolean resume,
                                                   Consumer<DocumentIngestionService.Progress> progress,boolean replaceGeneratedProse) {
        return extractInBackground(id, structured, resume, progress, replaceGeneratedProse, CleaningMethod.DEFAULT);
    }

    public Map<String, Object> extractInBackground(Long id, boolean structured, boolean resume,
                                                   Consumer<DocumentIngestionService.Progress> progress,
                                                   boolean replaceGeneratedProse, CleaningMethod method) {
        return extractInBackground(id, structured, resume, progress, replaceGeneratedProse, method,
                progress instanceof PauseAwareProgress controlled ? controlled::pauseRequested : () -> false);
    }

    public Map<String, Object> extractInBackground(Long id, boolean structured, boolean resume,
                                                   Consumer<DocumentIngestionService.Progress> progress,
                                                   boolean replaceGeneratedProse, CleaningMethod method,
                                                   BooleanSupplier pauseRequested) {
        boolean deepSeek = method == CleaningMethod.DEEPSEEK_OCR;
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请等待当前任务完成");
        try {
            FileInfo info = require(id);
            Path path = storageDir().resolve(info.getStoreName());
            if (!Files.isRegularFile(path)) throw new IllegalStateException("原文件已丢失");
            long size = info.getSize() == null ? path.toFile().length() : info.getSize();
            if (deepSeek && !DocumentIngestionService.supportsDeepSeekOcr(info.getExt()))
                throw new IllegalArgumentException("DeepSeek 官方 OCR 支持 PDF、图片、Word 和 PowerPoint");
            // DeepSeek enforces its limit per request. The PDF extractor prepares bounded uploads from the original.
            if (!deepSeek || !"pdf".equalsIgnoreCase(info.getExt())) {
                long limit = deepSeek ? DocumentDeepSeekOcrClient.MAX_FILE_BYTES : DocumentIngestionService.maxSourceBytes(info.getExt());
                if (size > limit) throw new IllegalArgumentException(DocumentIngestionService.sourceTooLargeMessage(limit));
            }
            progress.accept(new DocumentIngestionService.Progress("preparing", 0, 0, 0));

            structured |= method.cloud() || documentTextService.prefersStructured(info.getExt());
            boolean pageResumable = deepSeek ? "pdf".equalsIgnoreCase(info.getExt())
                    : documentTextService.supportsPageExtraction(info.getExt());
            var pendingScan = extractionStore.readPendingScan(id, path);
            // Once a new scan is staged, retries and force scans must retain the separate retrieval review gate.
            boolean awaitingRetrievalReview = pendingScan.isPresent()
                    || currentExtraction(info).isPresent()
                    || "ok".equals(info.getTextStatus()) && StringUtils.hasText(info.getTextContent());
            DocumentIngestionService.Extraction previous = null;
            DocumentIngestionService.Extraction publishedBaseline = null;
            boolean stagedCandidate = false;
            boolean fromPause = false;
            boolean retainPendingOnResume = false;
            if (resume) {
                if (deepSeek && !pageResumable)
                    throw new IllegalArgumentException("DeepSeek 官方 OCR 仅对 PDF 支持按页继续，请重新清洗此资料");
                if (!deepSeek && !pageResumable)
                    throw new IllegalArgumentException("按页继续抽取仅支持 PDF 和扫描图片");
                var published = currentExtraction(info).filter(value -> value.report().totalPages() > 0);
                publishedBaseline = published.orElse(null);
                CleaningMethod selected = method == CleaningMethod.DEFAULT ? CleaningMethod.OCR : method;
                var checkpoint = extractionStore.readPausedExtraction(id, path)
                        .filter(value -> extractionMethod(value.extraction()) == selected);
                if (checkpoint.isEmpty() && pendingScan.isPresent() && extractionMethod(pendingScan.get()) != selected)
                    throw new IllegalArgumentException("待审核结果属于另一种识别方式，请使用原方式继续，或选择新方式重新清洗");
                if (checkpoint.isPresent()) {
                    var saved = checkpoint.get();
                    fromPause = true;
                    retainPendingOnResume = saved.retainedPending();
                    previous = retainPendingOnResume ? overlayPausedCandidate(saved.extraction(), pendingScan.orElse(null)) : saved.extraction();
                    boolean checkpointStructured = DocumentIngestionService.isCurrentStructuredPipeline(previous.pipelineVersion());
                    if (structured && !checkpointStructured)
                        throw new IllegalStateException("当前识别引擎与暂停时不同，已保留暂停进度");
                    structured = checkpointStructured;
                    stagedCandidate = retainPendingOnResume && pendingScan.isPresent();
                } else {
                    structured |= pendingScan.isPresent() || published.filter(value -> !extractionMethod(value).cloud())
                            .map(value -> DocumentIngestionService.isStructuredPipeline(value.pipelineVersion())).orElse(false);
                    previous = pendingScan.orElse(null);
                    stagedCandidate = previous != null;
                    retainPendingOnResume = stagedCandidate;
                }
                if (previous == null && published.isPresent()
                        && (method.cloud() ? extractionMethod(published.get()) == method :
                            DocumentIngestionService.compatiblePipeline(published.get().pipelineVersion(), structured)))
                    previous = published.get();
                if (previous == null && (method.cloud() || published.isEmpty() || extractionMethod(published.get()).cloud()))
                    throw new IllegalStateException("当前识别方式没有可续跑的页级报告，请重新清洗");
                if (previous != null) {
                    reportProgress(progress, "preparing", previous);
                    if (DocumentIngestionService.completedPages(previous) == previous.report().totalPages()) {
                        return noResumeProgress(id, previous, stagedCandidate
                                ? "各页已扫描，请核对后单独审核检索入库" : "各页已扫描，请查看报告核对未通过的内容");
                    }
                }
            }

            if (pauseRequested.getAsBoolean()) return pausedExtraction(id, path, previous, null, retainPendingOnResume, progress);

            var boundaryReached = new java.util.concurrent.atomic.AtomicBoolean();
            var observer = new DocumentIngestionService.PageObserver() {
                @Override public boolean pauseAtBoundary() {
                    if (!pauseRequested.getAsBoolean()) return false;
                    boundaryReached.set(true);
                    return true;
                }
                @Override public void accept(DocumentIngestionService.Progress update) { progress.accept(update); }
                @Override public Map<Integer, Integer> deepSeekRetryAttempts() {
                    return progress instanceof PauseAwareProgress listener ? listener.deepSeekRetryAttempts() : Map.of();
                }
                @Override public void recordDeepSeekRetry(int page, int attempts) {
                    if (progress instanceof PauseAwareProgress listener) listener.recordDeepSeekRetry(page, attempts);
                }
            };

            var baseline = deepSeek ? reusePublishedAfterDeepSeekRepair(previous, publishedBaseline) : previous;
            boolean reusedAllRemaining = baseline != previous && baseline.completedPages() == baseline.report().totalPages();
            var extracted = reusedAllRemaining ? baseline : switch (method) {
                case VISION -> documentTextService.extractWithVision(path, info.getExt(), previous, observer);
                case DEEPSEEK_OCR -> documentTextService.extractWithDeepSeekOcr(path, info.getExt(), baseline, observer);
                default -> documentTextService.extractForJob(path, info.getExt(), size, structured, previous, observer);
            };
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("正文抽取已中断");
            if (boundaryReached.get() || pageResumable && beforeRemainingPages(extracted, pauseRequested))
                return pausedExtraction(id, path, previous, extracted, retainPendingOnResume, progress);
            if (previous != null && !previous.sourceSha256().equals(extracted.sourceSha256())) {
                if (StringUtils.hasText(extracted.error())) return noResumeProgress(id, previous, extracted.error());
                throw new IllegalStateException("原件已变化，无法沿用上次的定位，请重新抽取");
            }
            if (structured) {
                if (previous == null) requireStructuredPages(extracted, method);
                extracted = retainStructuredFormulaReviews(info, extracted);
            } else if (previous == null) {
                extracted = withConfirmedFormulaCache(info, extracted);
            }

            reportProgress(progress, "media", extracted);
            if (mediaProcessor != null && structured) {
                extracted = mediaProcessor.process(id, path, info.getExt(), extracted, false, false);
                extracted = restoreRetainedVisualText(info, extracted);
            } else if (mediaProcessor != null && previous != null && !fromPause) {
                var oldPages = previous.pages().stream().collect(Collectors.toMap(DocumentIngestionService.Page::page,
                        page -> page, (first, duplicate) -> first));
                Set<Integer> candidates = extracted.pages().stream().filter(page -> {
                            var old = oldPages.get(page.page());
                            return old == null || !DocumentIngestionService.isCompletedPage(old)
                                    && (DocumentIngestionService.isCompletedPage(page)
                                        || old.blocks().isEmpty() && !page.blocks().isEmpty());
                        })
                        .map(DocumentIngestionService.Page::page).collect(Collectors.toSet());
                extracted = mediaProcessor.processResumedPages(id, path, info.getExt(), extracted, candidates);
            } else if (mediaProcessor != null) {
                extracted = mediaProcessor.process(id, path, info.getExt(), extracted, false, method == CleaningMethod.DEFAULT);
            }

            if (pageResumable && beforeRemainingPages(extracted, pauseRequested))
                return pausedExtraction(id, path, previous, extracted, retainPendingOnResume, progress);
            var result = renderWithOriginalImages(info, path, extracted);
            if (pageResumable && beforeRemainingPages(result, pauseRequested))
                return pausedExtraction(id, path, previous, result, retainPendingOnResume, progress);
            if (previous != null && DocumentIngestionService.completedPages(result) <= DocumentIngestionService.completedPages(previous)
                    && result.report().processedPages() <= previous.report().processedPages()) {
                reportProgress(progress, "saving", previous);
                String reason = DocumentExtractionLimits.jobHint(result.report().warnings());
                if (reason == null && deepSeek) reason = result.report().warnings().stream()
                        .filter(warning -> warning.contains("DeepSeek OCR 自动重试") || warning.contains("DeepSeek OCR 上下半页补扫"))
                        .findFirst().orElse(null);
                if (reason == null) reason = StringUtils.hasText(result.error()) ? result.error()
                        : "本批未增加可用页，请查看抽取报告。低置信度扫描页可尝试结构化 OCR";
                return noResumeProgress(id, previous, reason);
            }
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("正文抽取已中断");
            if (!Files.isRegularFile(path)) throw new IllegalStateException("处理期间原文件已移除");
            result = reviewOcrNoise(info, path, result, AUTO_OCR_NOISE_BUDGET).extraction();
            if (pageResumable && beforeRemainingPages(result, pauseRequested))
                return pausedExtraction(id, path, previous, result, retainPendingOnResume, progress);
            reportProgress(progress, "saving", result);
            if (structured && (awaitingRetrievalReview || method.cloud())) {
                try { extractionStore.savePendingScan(id, path, result); }
                catch (IOException failed) { throw new IllegalStateException("扫描进度无法保存，已保留原有正文和定位", failed); }
                clearPausedExtraction(id, path);
                var detail = extractionJobDetail(id, result);
                detail.put("pendingUpgrade", true);
                detail.put("scanProgress", DocumentExtractionStore.summary(result));
                detail.put("resumeMessage", "新扫描结果已暂存，完成质量核对前保留上次正文和定位");
                if (!reusedAllRemaining) markCompletedFormulaReviewScan(detail, "candidate", info, result);
                return detail;
            }
            saveExtractionResult(info, path, result,replaceGeneratedProse);
            if (structured) clearPendingScan(id, path);
            clearPausedExtraction(id, path);
            var detail = extractionJobDetail(id, result);
            if (!reusedAllRemaining) markCompletedFormulaReviewScan(detail, "published", info, result);
            return detail;
        } finally { lock.unlock(); }
    }

    private void markCompletedFormulaReviewScan(Map<String, Object> detail, String version, FileInfo info,
                                                 DocumentIngestionService.Extraction result) {
        String ext = String.valueOf(info.getExt()).toLowerCase(Locale.ROOT);
        if (!"pdf".equals(ext) && !RASTER_IMAGE_EXTENSIONS.contains(ext)) return;
        var report = result.report();
        int pages = report.totalPages();
        if (!"markdown".equals(result.format()) || !Set.of("ok", "empty").contains(result.status())
                || report.truncated() || pages <= 0 || report.processedPages() != pages) return;
        if (result.completedPages() != pages && !pagesReadyForFormulaReview(result, ext, pages)) return;
        detail.put("cloudFormulaReviewScan", new CloudFormulaReviewScan(version, result.sourceSha256(), markdownRevision(result)));
    }

    private static boolean pagesReadyForFormulaReview(DocumentIngestionService.Extraction result, String ext, int total) {
        var seen = new java.util.HashSet<Integer>();
        for (var page : result.pages()) {
            if (page.page() < 1 || page.page() > total || !seen.add(page.page())) return false;
            if (DocumentIngestionService.isCompletedPage(page)) continue;
            // A formula-only page can finish scanning before it has text approved for retrieval.
            if (!hasPhysicalBlockCrop(ext, page)
                    || page.blocks().stream().noneMatch(block -> formulaNeedsReview(block)
                            && DocumentBlockReview.cloudFormulaReviewable(block) && hasExactRecognitionArea(page, block.rect()))
                    || page.blocks().stream().anyMatch(block -> !formulaNeedsReview(block)
                            && !Set.of("empty", "page_furniture").contains(String.valueOf(block.quality())))) return false;
        }
        return seen.size() == total;
    }

    /** A candidate can adopt a source-verified complete published page after its DeepSeek repair failed. */
    private static DocumentIngestionService.Extraction reusePublishedAfterDeepSeekRepair(
            DocumentIngestionService.Extraction scan, DocumentIngestionService.Extraction published) {
        if (scan == null || published == null || published.report().truncated() || !"ok".equals(published.status())
                || !scan.sourceSha256().equals(published.sourceSha256()) || scan.report().totalPages() != published.report().totalPages())
            return scan;
        Set<Integer> failed = new LinkedHashSet<>();
        for (String warning : scan.report().warnings()) {
            var match = DEEPSEEK_FAILED_REPAIR.matcher(warning);
            if (match.find()) failed.add(Integer.parseInt(match.group(1)));
        }
        if (failed.isEmpty()) return scan;
        var publishedPages = published.pages().stream().filter(page -> failed.contains(page.page()))
                .collect(Collectors.toMap(DocumentIngestionService.Page::page, page -> page, (first, duplicate) -> first));
        Set<Integer> reused = new LinkedHashSet<>();
        var pages = scan.pages().stream().map(page -> {
            var existing = publishedPages.get(page.page());
            if (existing == null || !reusablePublishedPage(page, existing)) return page;
            reused.add(page.page());
            var blocks = existing.blocks().stream().map(block -> new DocumentIngestionService.Block(
                    block.id().endsWith("-reused-published") ? block.id() : block.id() + "-reused-published",
                    block.type(), block.rawText(), block.cleanText(), block.page(),
                    block.rect(), block.width(), block.height(), block.confidence(), block.quality(), block.indexed(), -1, -1,
                    block.level(), block.src(), block.latex(), block.latexStatus(), block.latexMessage(),
                    block.markdown(), -1, -1, block.presentation())).toList();
            return new DocumentIngestionService.Page(page.page(), existing.width(), existing.height(), existing.coordinateUnit(),
                    page.method(), blocks, page.label() != null ? page.label() : existing.label());
        }).toList();
        if (reused.isEmpty()) return scan;
        var old = scan.report();
        var warnings = new ArrayList<>(old.warnings().stream().filter(warning -> {
            var match = NUMBERED_SCAN_NOTICE.matcher(warning);
            return !match.find() || !reused.contains(Integer.parseInt(match.group(1)));
        }).toList());
        boolean stillNeedsReview = !warnings.isEmpty();
        reused.forEach(page -> warnings.add("已复用同一原件中第 " + page + " 页已发布的识别结果"));
        int rejected = (int) pages.stream().filter(page -> !DocumentIngestionService.isCompletedPage(page)).count();
        var report = new DocumentIngestionService.QualityReport(old.totalPages(), old.processedPages(), old.ocrPages(),
                rejected, old.meanConfidence(), List.copyOf(warnings), old.truncated(),
                old.truncated() || pages.size() < old.totalPages() || rejected > 0 || stillNeedsReview);
        return new DocumentIngestionService.Extraction(scan.status(), scan.text(), scan.chars(), scan.error(),
                scan.sourceSha256(), scan.pipelineVersion(), pages, report);
    }

    private static boolean reusablePublishedPage(DocumentIngestionService.Page failed, DocumentIngestionService.Page existing) {
        return DocumentIngestionService.DEEPSEEK_OCR_METHOD.equals(failed.method())
                && "pt".equals(failed.coordinateUnit()) && "pt".equals(existing.coordinateUnit())
                && existing.width() > 0 && existing.height() > 0
                && Math.abs(failed.width() - existing.width()) <= .5 && Math.abs(failed.height() - existing.height()) <= .5
                && failed.blocks().stream().anyMatch(block -> "deepseek_ocr_truncated".equals(block.quality()))
                && failed.blocks().stream().noneMatch(DocumentIngestionService.Block::indexed)
                && existing.blocks().stream().anyMatch(DocumentIngestionService.Block::indexed)
                && existing.blocks().stream().allMatch(block -> StringUtils.hasText(block.id())
                        && (block.indexed() && locatedInPublishedPage(block, existing)
                        || "page_furniture".equals(block.quality()) || "superseded_by_formula".equals(block.quality())));
    }

    private static boolean locatedInPublishedPage(DocumentIngestionService.Block block, DocumentIngestionService.Page page) {
        var rect = block.rect();
        return block.page() == page.page() && rect != null && rect.length == 4
                && rect[0] >= 0 && rect[1] >= 0 && rect[2] > rect[0] && rect[3] > rect[1]
                && rect[2] <= page.width() && rect[3] <= page.height();
    }

    private static void reportProgress(Consumer<DocumentIngestionService.Progress> listener, String stage,
                                       DocumentIngestionService.Extraction extraction) {
        listener.accept(new DocumentIngestionService.Progress(stage, DocumentIngestionService.completedPages(extraction),
                extraction.report().totalPages(), 0));
    }

    private static boolean beforeRemainingPages(DocumentIngestionService.Extraction extraction, BooleanSupplier pauseRequested) {
        return pauseRequested.getAsBoolean() && extraction.report().processedPages() < extraction.report().totalPages();
    }

    private Map<String, Object> pausedExtraction(Long id, Path source, DocumentIngestionService.Extraction previous,
                                                DocumentIngestionService.Extraction attempted, boolean retainPending,
                                                Consumer<DocumentIngestionService.Progress> progress) {
        var checkpoint = previous;
        boolean retriesTracked = attempted != null
                && DocumentIngestionService.DEEPSEEK_OCR_PIPELINE_VERSION.equals(attempted.pipelineVersion())
                && progress instanceof PauseAwareProgress listener && !listener.deepSeekRetryAttempts().isEmpty();
        if (attempted != null && attempted.report().totalPages() > 0
                && (retriesTracked || DocumentIngestionService.completedPages(attempted) > 0 || attempted.pages().stream()
                    .flatMap(page -> page.blocks().stream()).anyMatch(DocumentIngestionService::isLocatedVisionPicture))
                && (previous == null || previous.sourceSha256().equals(attempted.sourceSha256())
                    && (attempted.report().processedPages() > previous.report().processedPages()
                        || DocumentIngestionService.completedPages(attempted) > DocumentIngestionService.completedPages(previous)))) {
            try { extractionStore.savePausedExtraction(id, source, attempted, retainPending); }
            catch (IOException failed) { throw new IllegalStateException("暂停进度无法保存，已保留上次清洗结果", failed); }
            checkpoint = attempted;
        }

        var detail = checkpoint == null ? detailMap(id) : extractionJobDetail(id, checkpoint);
        detail.put("paused", true);
        detail.put("resumeAfterPause", checkpoint != null);
        if (checkpoint != null) {
            detail.put("scanProgress", DocumentExtractionStore.summary(checkpoint));
            reportProgress(progress, "paused", checkpoint);
        } else {
            detail.remove("scanProgress");
            progress.accept(new DocumentIngestionService.Progress("paused", 0, 0, 0));
        }
        return detail;
    }

    /** Keep any completed or manually reviewed pages from the same staged generation when resuming its newer raw pages. */
    private static DocumentIngestionService.Extraction overlayPausedCandidate(DocumentIngestionService.Extraction checkpoint,
                                                                              DocumentIngestionService.Extraction pending) {
        if (pending == null || !checkpoint.sourceSha256().equals(pending.sourceSha256())
                || !checkpoint.pipelineVersion().equals(pending.pipelineVersion())
                || checkpoint.report().totalPages() != pending.report().totalPages()) return checkpoint;
        var pages = new java.util.TreeMap<Integer, DocumentIngestionService.Page>();
        for (var page : checkpoint.pages()) pages.put(page.page(), page);
        for (var page : pending.pages()) {
            if (DocumentIngestionService.isCompletedPage(page)) pages.put(page.page(), page);
            else pages.putIfAbsent(page.page(), page);
        }
        return DocumentMarkdownWriter.render(withStructuredPages(checkpoint, List.copyOf(pages.values())));
    }

    private void clearPausedExtraction(Long id, Path source) {
        try { extractionStore.clearPausedExtraction(id, source); }
        catch (IOException failed) { log.warn("清洗已保存，暂停进度清理失败：资料 {}", id); }
    }

    private Map<String, Object> noResumeProgress(Long id, DocumentIngestionService.Extraction previous, String reason) {
        var detail = extractionJobDetail(id, previous);
        detail.put("noProgress", true);
        detail.put("resumeMessage", reason + "。已保留上次正文和定位");
        return detail;
    }

    private void clearPendingScan(Long id, Path source) {
        try { extractionStore.clearPendingScan(id, source); }
        catch (IOException failed) { log.warn("已发布扫描结果，旧候选清理失败：资料 {}", id); }
    }

    private Map<String, Object> extractionJobDetail(Long id, DocumentIngestionService.Extraction result) {
        var detail = detailMap(id);
        detail.put("pendingFormulas", result.pages().stream().flatMap(page -> page.blocks().stream())
                .filter(block -> "needs_review".equals(block.latexStatus())).count());
        return detail;
    }

    private static void requireStructuredPages(DocumentIngestionService.Extraction extracted, CleaningMethod method) {
        boolean recognized = extracted.pages().stream().filter(page -> method.pageMethod().equals(page.method())).anyMatch(page ->
                method.cloud() ? page.blocks().stream().anyMatch(block -> block.indexed()
                        || "needs_review".equals(block.latexStatus()) && StringUtils.hasText(block.latex())
                        || DocumentIngestionService.isLocatedVisionPicture(block)
                        || method == CleaningMethod.DEEPSEEK_OCR && StringUtils.hasText(block.markdown())) : !page.blocks().isEmpty());
        boolean blankOcr = method != CleaningMethod.VISION && !extracted.pages().isEmpty()
                && extracted.pages().stream().allMatch(page -> "blank".equals(page.method()));
        if (!StringUtils.hasText(extracted.sourceSha256()) || !recognized && !blankOcr) {
            String reason = extracted.error();
            if (reason == null && !extracted.report().warnings().isEmpty()) reason = extracted.report().warnings().getFirst();
            throw new IllegalStateException(reason == null ? (method.cloud() ? "未识别到可清洗的页面" : "没有需要结构化识别的扫描页") : reason);
        }
    }

    private static CleaningMethod extractionMethod(DocumentIngestionService.Extraction extraction) {
        if (DocumentIngestionService.VISION_PIPELINE_VERSION.equals(extraction.pipelineVersion())) return CleaningMethod.VISION;
        if (DocumentIngestionService.DEEPSEEK_OCR_PIPELINE_VERSION.equals(extraction.pipelineVersion())) return CleaningMethod.DEEPSEEK_OCR;
        return CleaningMethod.OCR;
    }

    /** Explicit scan processing shares the same versioned path as configured default scans. */
    public Map<String, Object> reextractStructured(Long id) {
        return extractInBackground(id, true, false, ignored -> { });
    }

    public Map<String, Object> confirmStructuredFormula(Long id, String blockId, String sourceRevision,
                                                        String expectedLatex, String latex) {
        return confirmStructuredFormula(id, blockId, sourceRevision, expectedLatex, latex, false);
    }

    public Map<String, Object> confirmStructuredFormula(Long id, String blockId, String sourceRevision,
                                                        String expectedLatex, String latex, boolean pendingScan) {
        return confirmStructuredFormula(id,blockId,sourceRevision,expectedLatex,latex,pendingScan,null);
    }

    public Map<String, Object> confirmStructuredFormula(Long id, String blockId, String sourceRevision,
                                                        String expectedLatex, String latex, boolean pendingScan, String artifactRevision) {
        if (blockId == null || blockId.isBlank() || blockId.length() > 160 || expectedLatex == null || expectedLatex.length() > 12_000)
            throw new IllegalArgumentException("公式候选不完整，请刷新抽取报告");
        String reviewed = latex == null ? "" : latex.strip();
        FormulaRecognitionService.validateLatex(reviewed);
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请等待当前任务完成");
        try {
            FileInfo info = require(id);
            Path path = storageDir().resolve(info.getStoreName());
            var pending = extractionStore.readPendingScan(id, path).filter(value -> value.sourceSha256().equals(sourceRevision)
                    && value.pages().stream().flatMap(page -> page.blocks().stream()).anyMatch(block -> block.id().equals(blockId)
                    && "needs_review".equals(block.latexStatus()) && expectedLatex.equals(block.latex() == null ? "" : block.latex())));
            var selected = pendingScan ? pending : currentExtraction(info).filter(value -> DocumentIngestionService.isStructuredPipeline(value.pipelineVersion())
                    && value.sourceSha256().equals(sourceRevision));
            var input = selected.orElseThrow(() -> new IllegalStateException("抽取版本已变化，请刷新后核对"));
            verifyMarkdownRevision(input,sourceRevision,artifactRevision);
            boolean found = false;
            List<DocumentIngestionService.Page> pages = new ArrayList<>();
            for (var page : input.pages()) {
                List<DocumentIngestionService.Block> blocks = new ArrayList<>();
                for (var block : page.blocks()) {
                    if (block.id().equals(blockId) && "formula".equals(block.type()) && "needs_review".equals(block.latexStatus())
                            && expectedLatex.equals(block.latex() == null ? "" : block.latex())) {
                        DocumentBlockReview.requireContentBlock(block);
                        blocks.add(reviewedFormula(block, reviewed));
                        found = true;
                    } else blocks.add(block);
                }
                pages.add(new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                        page.method(), List.copyOf(blocks), page.label()));
            }
            if (!found) throw new IllegalStateException("公式候选已变化，请刷新后核对");
            var result = DocumentMarkdownWriter.render(new DocumentIngestionService.Extraction("ok", input.text(),
                    input.chars(), null, input.sourceSha256(), input.pipelineVersion(), List.copyOf(pages), input.report()));
            if (pendingScan) {
                try { extractionStore.savePendingScan(id, path, result); }
                catch (IOException failed) { throw new IllegalStateException("公式核对结果无法保存，原有正文保留", failed); }
                return detailMap(id);
            }
            saveExtractionResult(info, path, result);
            return detailMap(id);
        } finally { lock.unlock(); }
    }

    public record BlockReview(String version, String sourceRevision, String artifactRevision, int page, String blockId,
                              String action, String content, String contentType, String language, String cropRevision) {
        public BlockReview(String version, String sourceRevision, String artifactRevision, int page, String blockId,
                           String action, String content, String contentType, String language) {
            this(version, sourceRevision, artifactRevision, page, blockId, action, content, contentType, language, null);
        }
    }

    public record BlockRecognitionRequest(String version, String sourceRevision, String artifactRevision,
                                          int page, String blockId, String method) { }

    public record BlockRecognitionRef(int page, String blockId) { }

    public record BlockRecognitionTarget(BlockRecognitionRef block, String fingerprint) { }

    public record BlockRecognitionPlan(List<BlockRecognitionTarget> targets, int skipped) { }

    public record BlockCrop(byte[] png, boolean formula, boolean possibleClipping, boolean reused, double[] rect,
                            boolean manual) {
        public BlockCrop(byte[] png, boolean formula, boolean possibleClipping, boolean reused) {
            this(png, formula, possibleClipping, reused, null, false);
        }

        public String revision() {
            return formula && rect != null ? sha256Hex(Arrays.toString(rect)) : null;
        }
    }

    public record FormulaCropRequest(String version, String sourceRevision, String artifactRevision, int page, String blockId,
                                     double[] rect, String expectedCropRevision) {
        public FormulaCropRequest(String version, String sourceRevision, String artifactRevision, int page, String blockId, double[] rect) {
            this(version, sourceRevision, artifactRevision, page, blockId, rect, null);
        }
    }

    public record FormulaCropRegion(double[] rect, double width, double height, String coordinateUnit, boolean manual,
                                    boolean possibleClipping, String cropRevision) { }

    record CloudFormulaReviewEvidence(byte[] png, String latex, boolean possibleClipping) {
        CloudFormulaReviewEvidence(byte[] png, String latex) { this(png, latex, false); }
    }

    record FormulaRecognitionConfirmation(int confirmed, String artifactRevision) { }

    public static final class BlockRecognitionRevisionChanged extends IllegalStateException {
        BlockRecognitionRevisionChanged() { super("扫描或核对结果已更新，请重新加载清洗报告后操作"); }
        BlockRecognitionRevisionChanged(String message) { super(message); }
    }

    static final class IncompleteFormulaCrop extends IllegalStateException {
        IncompleteFormulaCrop() { super("裁图可能不全，请打开原文核对"); }
    }

    /** Enumerates every reviewable crop in one report, independently of the review list's pagination. */
    public BlockRecognitionPlan planBlockRecognition(Long id, String version, String sourceRevision, String artifactRevision) {
        return planReviewCrops(id, version, sourceRevision, artifactRevision, null, false);
    }

    BlockRecognitionPlan planSelectedBlockRecognition(Long id, String version, String sourceRevision, String artifactRevision,
                                                      Set<BlockRecognitionRef> selection) {
        if (selection == null || selection.isEmpty() || selection.stream().anyMatch(ref -> !validBlockRecognitionRef(ref)))
            throw new IllegalArgumentException("请选择要重新识别的内容块");
        return planReviewCrops(id, version, sourceRevision, artifactRevision, selection, false, true);
    }

    BlockRecognitionPlan planCloudFormulaReview(Long id, String version, String sourceRevision, String artifactRevision) {
        return planReviewCrops(id, version, sourceRevision, artifactRevision, null, true);
    }

    BlockRecognitionPlan planCloudFormulaReview(Long id, String version, String sourceRevision, String artifactRevision,
                                                 BlockRecognitionRef only) {
        if (only == null) return planCloudFormulaReview(id, version, sourceRevision, artifactRevision);
        if (!validBlockRecognitionRef(only)) throw new IllegalArgumentException("待核对公式标识无效");
        return planReviewCrops(id, version, sourceRevision, artifactRevision, Set.of(only), true);
    }

    /** Return identities for only the requested visible rows of the current report. */
    public Map<BlockRecognitionRef, String> blockRecognitionFingerprints(Long id, String version, String sourceRevision,
                                                                        String artifactRevision, List<BlockRecognitionRef> visible) {
        if (visible == null || visible.size() > 20 || visible.stream().anyMatch(ref -> !validBlockRecognitionRef(ref)))
            throw new IllegalArgumentException("待查看的内容块标识无效");
        var plan = planReviewCrops(id, version, sourceRevision, artifactRevision, Set.copyOf(visible), false);
        return plan.targets().stream().collect(Collectors.toUnmodifiableMap(BlockRecognitionTarget::block, BlockRecognitionTarget::fingerprint));
    }

    public void checkBlockRecognitionRevision(Long id, String version, String sourceRevision, String artifactRevision) {
        blockRecognitionReport(require(id), version, sourceRevision, artifactRevision);
    }

    private BlockRecognitionPlan planReviewCrops(Long id, String version, String sourceRevision,
                                                  String artifactRevision, Set<BlockRecognitionRef> visible, boolean formulasOnly) {
        return planReviewCrops(id, version, sourceRevision, artifactRevision, visible, formulasOnly, false);
    }

    private BlockRecognitionPlan planReviewCrops(Long id, String version, String sourceRevision, String artifactRevision,
                                                 Set<BlockRecognitionRef> visible, boolean formulasOnly, boolean requireAllRefs) {
        FileInfo info = require(id);
        var report = blockRecognitionReport(info, version, sourceRevision, artifactRevision);
        Path source = storageDir().resolve(info.getStoreName());
        String ext = String.valueOf(info.getExt()).toLowerCase(Locale.ROOT);
        var pageCounts = report.pages().stream().collect(Collectors.groupingBy(DocumentIngestionService.Page::page, Collectors.counting()));
        var restrictedPages = visible == null ? Set.<Integer>of() : visible.stream().map(BlockRecognitionRef::page).collect(Collectors.toSet());
        Set<String> availableImages = null;
        var targets = new ArrayList<BlockRecognitionTarget>();
        int skipped = 0;
        int located = 0;
        for (var page : report.pages()) {
            if (visible != null && !restrictedPages.contains(page.page())) continue;
            var ids = page.blocks().stream().filter(block -> block.id() != null && block.page() == page.page())
                    .collect(Collectors.groupingBy(DocumentIngestionService.Block::id, Collectors.counting()));
            for (var block : page.blocks()) {
                var ref = new BlockRecognitionRef(page.page(), block.id());
                if (visible != null && !visible.contains(ref)) continue;
                boolean unique = pageCounts.get(page.page()) == 1L && validBlockRecognitionRef(ref)
                        && block.page() == page.page() && ids.getOrDefault(block.id(), 0L) == 1L;
                if (requireAllRefs) {
                    if (!unique) throw new IllegalArgumentException("所选内容块无法唯一定位，请刷新清洗报告");
                    located++;
                }
                if (formulasOnly) {
                    if (!formulaNeedsReview(block)) continue;
                } else {
                    if (availableImages == null && !block.indexed() && DocumentBlockReview.isFigure(block) && block.src() != null)
                        availableImages = extractionStore.assets(id, storageDir().resolve(info.getStoreName()), report).stream()
                                .map(DocumentExtractionStore.Asset::name).collect(Collectors.toUnmodifiableSet());
                    if (!formulaNeedsReview(block) && !otherNeedsReview(block, availableImages == null ? Set.of() : availableImages))
                        continue;
                }
                if (!unique || formulasOnly && !DocumentBlockReview.cloudFormulaReviewable(block)) {
                    skipped++;
                    continue;
                }
                try {
                    DocumentBlockReview.verifyReviewable(block);
                } catch (IllegalArgumentException | IllegalStateException locked) {
                    skipped++;
                    continue;
                }
                if (!hasPhysicalBlockCrop(ext, page)) {
                    // Explicit selections and candidate lookups can refer to an exact, content-addressed EPUB image.
                    // The original unfiltered job continues to enumerate physical crops only.
                    if (!formulasOnly && visible != null && isEpubImageReview(ext, page, block)) {
                        var parent = localScanReviewParent(page, block);
                        if (parent != null && DocumentBlockReview.isFigure(parent)) {
                            targets.add(new BlockRecognitionTarget(ref, blockRecognitionFingerprint(page, block)));
                            continue;
                        }
                    }
                    skipped++;
                    continue;
                }
                double[] manual = manualFormulaArea(id, source, report, version, page, block);
                if (manual == null && !hasExactRecognitionArea(page, block.rect())) {
                    skipped++;
                    continue;
                }
                targets.add(new BlockRecognitionTarget(ref, blockRecognitionFingerprint(page, block, manual)));
            }
        }
        if (requireAllRefs && located != visible.size()) throw new IllegalArgumentException("所选内容块不在当前报告，请刷新后重试");
        return new BlockRecognitionPlan(List.copyOf(targets), requireAllRefs ? visible.size() - targets.size() : skipped);
    }

    private static boolean isEpubImageReview(String ext, DocumentIngestionService.Page page, DocumentIngestionService.Block block) {
        return "epub".equalsIgnoreCase(ext) && "chapter".equals(page.coordinateUnit())
                && DocumentMediaProcessor.epubImageNeedsReview(block);
    }

    private DocumentIngestionService.Extraction blockRecognitionReport(FileInfo info, String version, String sourceRevision,
                                                                        String artifactRevision) {
        if (!Set.of("published", "candidate").contains(String.valueOf(version))
                || sourceRevision == null || !sourceRevision.matches("[a-f0-9]{64}")
                || artifactRevision == null || !artifactRevision.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("重新识别参数无效，请刷新清洗报告");
        if (!StringUtils.hasText(info.getStoreName())) throw new BlockRecognitionRevisionChanged();
        var report = ("candidate".equals(version)
                ? extractionStore.readPendingScan(info.getId(), storageDir().resolve(info.getStoreName())) : currentExtraction(info))
                .orElseThrow(BlockRecognitionRevisionChanged::new);
        if (!sourceRevision.equals(report.sourceSha256()) || !artifactRevision.equals(markdownRevision(report)))
            throw new BlockRecognitionRevisionChanged();
        return report;
    }

    private static boolean validBlockRecognitionRef(BlockRecognitionRef ref) {
        return ref != null && ref.page() >= 1 && StringUtils.hasText(ref.blockId()) && ref.blockId().length() <= 250
                && ref.blockId().codePoints().noneMatch(Character::isISOControl);
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper BLOCK_RECOGNITION_JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private static String blockRecognitionFingerprint(DocumentIngestionService.Page page, DocumentIngestionService.Block block) {
        return blockFingerprintWithReview(page, block, block.latexMessage());
    }

    private static String blockFingerprintWithReview(DocumentIngestionService.Page page, DocumentIngestionService.Block block,
                                                     String reviewMessage) {
        // The content and physical region identify the review target. Offsets move whenever an earlier block is saved.
        try {
            String value = BLOCK_RECOGNITION_JSON.writeValueAsString(new Object[]{page.page(), page.method(), page.coordinateUnit(),
                    page.width(), page.height(), block.id(), block.type(), block.rect(), block.width(), block.height(), block.quality(),
                    block.indexed(), block.rawText(), block.cleanText(), block.src(), block.latex(), block.latexStatus(),
                    reviewMessage, block.level(), block.markdown(), block.presentation()});
            return sha256Hex(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalStateException("无法核验待核对内容块", invalid);
        }
    }

    private static String blockRecognitionFingerprint(DocumentIngestionService.Page page, DocumentIngestionService.Block block,
                                                      double[] manual) {
        String base = blockRecognitionFingerprint(page, block);
        return manual == null ? base : sha256Hex(base + "\nmanual-formula-crop\n" + Arrays.toString(manual));
    }

    private double[] manualFormulaArea(Long id, Path source, DocumentIngestionService.Extraction report, String version,
                                       DocumentIngestionService.Page page, DocumentIngestionService.Block block) {
        if (!"formula".equals(block.type())) return null;
        var saved = extractionStore.readManualFormulaCrop(id, source, version, page.page(), block.id());
        if (saved != null && report.sourceSha256().equals(saved.sourceRevision()) && hasExactRecognitionArea(page, saved.rect())
                && (blockRecognitionFingerprint(page, block).equals(saved.blockFingerprint())
                || DocumentBlockReview.CONFIRMED.equals(block.latexMessage()) && Arrays.equals(block.rect(), saved.rect())))
            return saved.rect();
        // A version decision copies the chosen rectangle into the draft, which can later become the published report.
        if (hasExactRecognitionArea(page, block.rect()) && block.latexMessage() != null
                && block.latexMessage().lines().anyMatch(line -> line.startsWith(PUBLISHED_FORMULA_REVIEW)
                && line.endsWith(publishedCropProof("", block.rect())))) return block.rect();
        return null;
    }

    private record ReviewCropLocation(DocumentIngestionService.Page page, DocumentIngestionService.Block block) { }

    private static ReviewCropLocation reviewCropLocation(DocumentIngestionService.Extraction report, BlockRecognitionRef ref) {
        var pages = report.pages().stream().filter(item -> item.page() == ref.page()).limit(2).toList();
        if (pages.size() != 1) throw new IllegalStateException("无法确认内容块的原文页，请刷新清洗报告");
        var page = pages.getFirst();
        var blocks = page.blocks().stream().filter(item -> item.page() == page.page() && ref.blockId().equals(item.id()))
                .limit(2).toList();
        if (blocks.size() != 1) throw new IllegalStateException("无法确认要识别的内容块，请刷新清洗报告");
        return new ReviewCropLocation(page, blocks.getFirst());
    }

    /** Recognize only the original pixels of a pinned review block. Saving remains a separate review action. */
    public DocumentBlockRecognition.Preview recognizeExtractionBlock(Long id, BlockRecognitionRequest request) {
        return recognizeExtractionBlock(id, request, false, null);
    }

    public DocumentBlockRecognition.Preview recognizeSingleExtractionBlock(Long id, BlockRecognitionRequest request) {
        return recognizeExtractionBlock(id, request, true, null);
    }

    DocumentBlockRecognition.Preview recognizeSelectedExtractionBlock(Long id, BlockRecognitionRequest request, String fingerprint) {
        return recognizeExtractionBlock(id, request, true, fingerprint);
    }

    private DocumentBlockRecognition.Preview recognizeExtractionBlock(Long id, BlockRecognitionRequest request, boolean interactive,
                                                                     String plannedFingerprint) {
        var ref = request == null ? null : new BlockRecognitionRef(request.page(), request.blockId());
        if (!validBlockRecognitionRef(ref))
            throw new IllegalArgumentException("重新识别参数无效，请刷新清洗报告");
        String method = DocumentBlockRecognition.validateMethod(request.method());
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请稍后重新识别");
        byte[] png;
        String cropFingerprint = null;
        DocumentIngestionService.Block block;
        try {
            FileInfo info = require(id);
            var report = blockRecognitionReport(info, request.version(), request.sourceRevision(), request.artifactRevision());
            Path source = storageDir().resolve(info.getStoreName());
            var location = reviewCropLocation(report, ref);
            block = location.block();
            boolean interactiveFormula = interactive && plannedFingerprint == null && "formula".equals(block.type())
                    && hasPhysicalBlockCrop(info.getExt(), location.page());
            if (interactiveFormula) DocumentBlockReview.requireContentBlock(block);
            else DocumentBlockReview.verifyReviewable(block);
            if (interactive && isEpubImageReview(info.getExt(), location.page(), block)) {
                var parent = localScanReviewParent(location.page(), block);
                if (parent == null || !DocumentBlockReview.isFigure(parent))
                    throw new IllegalStateException("无法核验这项图片文字的原图，请刷新清洗报告");
                // The exact parent in the selected revision authorizes this content-addressed, verified original PNG.
                try { png = new DocumentMediaAssets(id, source).existing(parent.src()).png(); }
                catch (Exception unavailable) { throw new IllegalStateException("原图缺失或校验失败，请刷新清洗报告", unavailable); }
                cropFingerprint = blockRecognitionFingerprint(location.page(), block);
            } else {
                String asset = verifiedReviewAsset(id, source, report, block);
                if (!interactiveFormula && !formulaNeedsReview(block) && !otherNeedsReview(block, asset == null ? Set.of() : Set.of(asset)))
                    throw new IllegalStateException("该内容块无需核对，请刷新清洗报告");
                var crop = reviewBlockCrop(info, source, report, request.version(), location, true);
                if (crop.possibleClipping()) throw new IncompleteFormulaCrop();
                png = crop.png();
                if (crop.formula() || plannedFingerprint != null)
                    cropFingerprint = blockRecognitionFingerprint(location.page(), block, crop.manual() ? crop.rect() : null);
            }
            if (plannedFingerprint != null && !plannedFingerprint.equals(cropFingerprint)) throw new BlockRecognitionRevisionChanged();
        } finally { lock.unlock(); }
        var preview = interactive ? blockRecognition.recognizeSingleCrop(png, block, method)
                : blockRecognition.recognize(png, block, method);
        if (cropFingerprint != null) {
            if (!lock.tryLock()) throw new BlockRecognitionRevisionChanged();
            try {
                FileInfo info = require(id);
                var report = blockRecognitionReport(info, request.version(), request.sourceRevision(), request.artifactRevision());
                var current = reviewCropLocation(report, ref);
                double[] manual = manualFormulaArea(id, storageDir().resolve(info.getStoreName()), report, request.version(),
                        current.page(), current.block());
                if (!cropFingerprint.equals(blockRecognitionFingerprint(current.page(), current.block(), manual)))
                    throw new BlockRecognitionRevisionChanged();
            } finally { lock.unlock(); }
        }
        return preview;
    }

    /** Read only the pinned formula and the exact original pixels in its bounds. */
    CloudFormulaReviewEvidence cloudFormulaReviewEvidence(Long id, String version, String sourceRevision,
                                                           String artifactRevision, BlockRecognitionTarget target) {
        if (target == null || !validBlockRecognitionRef(target.block()))
            throw new IllegalArgumentException("公式核对参数无效，请刷新清洗报告");
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请稍后再次核对");
        try {
            FileInfo info = require(id);
            var report = blockRecognitionReport(info, version, sourceRevision, artifactRevision);
            var location = reviewCropLocation(report, target.block());
            var block = location.block();
            Path source = storageDir().resolve(info.getStoreName());
            double[] manual = manualFormulaArea(id, source, report, version, location.page(), block);
            if (!blockRecognitionFingerprint(location.page(), block, manual).equals(target.fingerprint()))
                throw new BlockRecognitionRevisionChanged();
            if (!formulaNeedsReview(block) || !DocumentBlockReview.cloudFormulaReviewable(block))
                throw new IllegalStateException("当前公式缺少可核对的 LaTeX，请打开原文核对");
            var crop = reviewBlockCrop(info, source, report, version, location, true);
            return new CloudFormulaReviewEvidence(crop.png(), block.latex(), crop.possibleClipping());
        } finally { lock.unlock(); }
    }

    /** Commit independently recognized, identical formulas once against the report from which the crops came. */
    FormulaRecognitionConfirmation confirmMatchingBlockFormulas(Long id, String version, String sourceRevision,
                                                                String artifactRevision,
                                                                Map<BlockRecognitionTarget, DocumentBlockRecognition.Preview> previews) {
        var recognized = new LinkedHashMap<BlockRecognitionTarget, String>();
        previews.forEach((target, preview) -> recognized.put(target,
                preview != null && "formula".equals(preview.contentType()) ? preview.content() : null));
        return confirmReviewedFormulas(id, version, sourceRevision, artifactRevision, recognized, DocumentBlockReview::confirmMatchingFormula);
    }

    /** Commit only the unchanged LaTeX values for which a cloud comparison was conclusive. */
    FormulaRecognitionConfirmation confirmCloudReviewedFormulas(Long id, String version, String sourceRevision,
                                                                 String artifactRevision, Map<BlockRecognitionTarget, String> verifiedLatex) {
        return confirmReviewedFormulas(id, version, sourceRevision, artifactRevision, verifiedLatex,
                DocumentBlockReview::confirmCloudReviewedFormula);
    }

    private FormulaRecognitionConfirmation confirmReviewedFormulas(Long id, String version, String sourceRevision,
            String artifactRevision, Map<BlockRecognitionTarget, String> reviewed,
            BiFunction<DocumentIngestionService.Block, String, DocumentIngestionService.Block> decision) {
        if (reviewed.isEmpty()) return new FormulaRecognitionConfirmation(0, artifactRevision);
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请稍后再次核对");
        try {
            FileInfo info = require(id);
            var input = blockRecognitionReport(info, version, sourceRevision, artifactRevision);
            Path source = storageDir().resolve(info.getStoreName());
            String ext = String.valueOf(info.getExt()).toLowerCase(Locale.ROOT);
            var requested = reviewed.keySet().stream().map(BlockRecognitionTarget::block)
                    .collect(Collectors.groupingBy(ref -> ref, Collectors.counting()));
            var pageCounts = input.pages().stream().collect(Collectors.groupingBy(DocumentIngestionService.Page::page, Collectors.counting()));
            var selected = new LinkedHashSet<BlockRecognitionRef>();
            var pages = new ArrayList<DocumentIngestionService.Page>(input.pages().size());
            for (var page : input.pages()) {
                if (pageCounts.get(page.page()) != 1L || !hasPhysicalBlockCrop(ext, page)) {
                    pages.add(page);
                    continue;
                }
                var ids = page.blocks().stream().filter(block -> block.id() != null && block.page() == page.page())
                        .collect(Collectors.groupingBy(DocumentIngestionService.Block::id, Collectors.counting()));
                var blocks = new ArrayList<>(page.blocks());
                boolean changed = false;
                for (int index = 0; index < blocks.size(); index++) {
                    var block = blocks.get(index);
                    var ref = new BlockRecognitionRef(page.page(), block.id());
                    if (requested.getOrDefault(ref, 0L) != 1L || block.page() != page.page()
                            || ids.getOrDefault(block.id(), 0L) != 1L
                            || !formulaNeedsReview(block)) continue;
                    double[] manual = manualFormulaArea(id, source, input, version, page, block);
                    if (manual == null && !hasExactRecognitionArea(page, block.rect())) continue;
                    var latex = reviewed.get(new BlockRecognitionTarget(ref, blockRecognitionFingerprint(page, block, manual)));
                    if (latex == null) continue;
                    var checked = decision.apply(block, latex);
                    if (checked == null) continue;
                    blocks.set(index, manual == null ? checked : withReviewSourceRectangle(checked, manual));
                    selected.add(ref);
                    changed = true;
                }
                pages.add(changed ? new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                        page.method(), List.copyOf(blocks), page.label()) : page);
            }
            if (selected.isEmpty()) return new FormulaRecognitionConfirmation(0, artifactRevision);

            var result = DocumentMarkdownWriter.render(withStructuredPages(input, pages));
            verifyReviewProjection(input, result, selected);
            Path path = storageDir().resolve(info.getStoreName());
            if ("candidate".equals(version)) {
                try { extractionStore.savePendingScan(id, path, result); }
                catch (IOException failed) { throw new IllegalStateException("核对结果无法保存，原有正文保留", failed); }
            } else saveExtractionResult(info, path, result);
            return new FormulaRecognitionConfirmation(selected.size(), markdownRevision(result));
        } finally { lock.unlock(); }
    }

    private static void verifyReviewProjection(DocumentIngestionService.Extraction input,
                                                      DocumentIngestionService.Extraction result,
                                                      Set<BlockRecognitionRef> selected) {
        for (int index = 0; index < input.pages().size(); index++) {
            var before = input.pages().get(index);
            var after = result.pages().get(index);
            if (DocumentIngestionService.isCompletedPage(before) && !DocumentIngestionService.isCompletedPage(after))
                throw new IllegalStateException("核对会损失已有页面覆盖，未保存");
            for (int offset = 0; offset < before.blocks().size(); offset++) {
                var original = before.blocks().get(offset);
                var current = after.blocks().get(offset);
                if (!current.indexed() && (original.indexed() || selected.contains(new BlockRecognitionRef(before.page(), original.id()))))
                    throw new IllegalStateException("核对会损失可检索内容，未保存");
            }
        }
    }

    private static double[] exactRecognitionArea(DocumentIngestionService.Page page, double[] rect) {
        if (!hasExactRecognitionArea(page, rect))
            throw new IllegalArgumentException("该内容块缺少可靠的原文区域，请打开原件核对");
        return rect;
    }

    private static boolean hasExactRecognitionArea(DocumentIngestionService.Page page, double[] rect) {
        return rect != null && rect.length == 4 && java.util.Arrays.stream(rect).allMatch(Double::isFinite)
                && Double.isFinite(page.width()) && Double.isFinite(page.height())
                && rect[0] >= 0 && rect[1] >= 0 && rect[2] <= page.width() && rect[3] <= page.height()
                && rect[2] > rect[0] && rect[3] > rect[1];
    }

    /** A review updates one exact saved block in the selected version and reprojects the full artifact. */
    public Map<String, Object> reviewExtractionBlock(Long id, BlockReview review) {
        if (review == null || !Set.of("published", "candidate").contains(String.valueOf(review.version()))
                || review.sourceRevision() == null || !review.sourceRevision().matches("[a-f0-9]{64}")
                || review.artifactRevision() == null || !review.artifactRevision().matches("[a-f0-9]{64}")
                || review.page() < 1 || !StringUtils.hasText(review.blockId()) || review.blockId().length() > 250
                || !Set.of("confirm", "exclude", "keep-image", "insert-image").contains(String.valueOf(review.action()))
                || review.content() != null && review.content().length() > 32_000) {
            throw new IllegalArgumentException("核对参数无效，请刷新清洗报告");
        }
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请稍后再次核对");
        try {
            FileInfo info = require(id);
            Path path = storageDir().resolve(info.getStoreName());
            boolean candidate = "candidate".equals(review.version());
            var input = (candidate ? extractionStore.readPendingScan(id, path) : currentExtraction(info))
                    .orElseThrow(() -> new IllegalStateException("清洗结果版本已变化，请刷新"));
            verifyMarkdownRevision(input, review.sourceRevision(), review.artifactRevision());
            var pages = new ArrayList<>(input.pages());
            int pageIndex = -1;
            for (int index = 0; index < pages.size(); index++) {
                if (pages.get(index).page() == review.page()) {
                    if (pageIndex >= 0) throw new IllegalStateException("原文页码重复，请重新清洗该页");
                    pageIndex = index;
                }
            }
            if (pageIndex < 0) throw new IllegalStateException("原文页已变化，请刷新清洗报告");
            var page = pages.get(pageIndex);
            var blocks = new ArrayList<>(page.blocks());
            int blockIndex = -1;
            for (int index = 0; index < blocks.size(); index++) {
                var block = blocks.get(index);
                if (block.page() == page.page() && review.blockId().equals(block.id())) {
                    if (blockIndex >= 0) throw new IllegalStateException("内容块标识重复，请重新清洗该页");
                    blockIndex = index;
                }
            }
            if (blockIndex < 0) throw new IllegalStateException("内容块已变化，请刷新清洗报告");
            var block = blocks.get(blockIndex);
            DocumentBlockReview.verifyReviewable(block);
            boolean localScan = DocumentMediaProcessor.localScanNeedsReview(block);
            String asset = localScan ? verifiedLocalScanReviewAsset(id, path, input, page, block)
                    : verifiedReviewAsset(id, path, input, block);
            if (localScan && asset == null)
                throw new IllegalStateException("此处原图无法核验，请刷新清洗报告");
            if (!formulaNeedsReview(block) && !otherNeedsReview(block, asset == null ? Set.of() : Set.of(asset)))
                throw new IllegalStateException("该内容块无需核对，请刷新清洗报告");
            if (localScan && "insert-image".equals(review.action()))
                throw new IllegalArgumentException("原图已在正文中保留，可核对图片文字、保留原图或排除图片文字");
            if ("keep-image".equals(review.action()) && !localScan && !DocumentBlockReview.isFigure(block))
                throw new IllegalArgumentException("仅图片内容块可保留为原图");
            var updated = switch (review.action()) {
                case "exclude" -> DocumentBlockReview.exclude(block, DocumentBlockReview.isFigure(block) ? asset : block.src());
                case "keep-image" -> DocumentBlockReview.keepImage(block,
                        asset == null ? retainExactReviewCrop(info, path, page, block) : asset);
                case "insert-image" -> insertReviewImage(info, path, input, review.version(),
                        new ReviewCropLocation(page, block), review.cropRevision());
                default -> DocumentBlockReview.confirm(block, review.contentType(), review.content(), review.language(), asset);
            };
            if ("confirm".equals(review.action()) && "formula".equals(block.type())) {
                var crop = manualFormulaArea(id, path, input, review.version(), page, block);
                if (crop != null) updated = withReviewSourceRectangle(updated, crop);
            }
            blocks.set(blockIndex, updated);
            pages.set(pageIndex, new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                    page.method(), List.copyOf(blocks), page.label()));
            var rendered = DocumentMarkdownWriter.render(withStructuredPages(input, pages));
            var result = withQualityReport(rendered, extractionStore.currentReport(id, path, rendered));
            var savedBlock = result.pages().get(pageIndex).blocks().get(blockIndex);
            if ("confirm".equals(review.action()) && !savedBlock.indexed())
                throw new IllegalArgumentException("核对后的内容没有可收录文字，请检查内容或选择排除");
            if (candidate) {
                try { extractionStore.savePendingScan(id, path, result); }
                catch (IOException failed) { throw new IllegalStateException("核对结果无法保存，原有正文保留", failed); }
            } else saveExtractionResult(info, path, result);
            return Map.of("artifactRevision", markdownRevision(result), "version", review.version(),
                    "page", page.page(), "blockId", block.id(), "action", review.action(), "block", savedBlock);
        } finally { lock.unlock(); }
    }

    public record SelectedConfirmations(String version, String sourceRevision, String artifactRevision,
                                       List<BlockRecognitionRef> blocks, String recognitionJobId, boolean dryRun) { }
    public record ConfirmationSkip(int page, String blockId, String reason) { }
    public record SelectedConfirmationResult(String version, String artifactRevision, int confirmable,
                                             int confirmed, int recognized, List<ConfirmationSkip> skipped) { }

    SelectedConfirmationResult confirmSelected(Long id, SelectedConfirmations request,
            BiFunction<BlockRecognitionTarget, Boolean, DocumentBlockRecognitionJobs.Item> candidateFor) {
        if (request.blocks() == null || request.blocks().isEmpty() || request.blocks().stream().anyMatch(ref -> !validBlockRecognitionRef(ref))
                || new LinkedHashSet<>(request.blocks()).size() != request.blocks().size())
            throw new IllegalArgumentException("请选择有唯一页码和标识的待核对内容块");
        // A preflight reads a revision-pinned snapshot and never writes. The actual confirmation revalidates under the lock.
        var lock = request.dryRun() ? null : extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (lock != null && !lock.tryLock()) throw new IllegalStateException("该资料正在处理，请稍后再次核对");
        try {
            FileInfo info = require(id);
            var input = blockRecognitionReport(info, request.version(), request.sourceRevision(), request.artifactRevision());
            Path path = storageDir().resolve(info.getStoreName());
            var updates = new LinkedHashMap<BlockRecognitionRef, DocumentIngestionService.Block>();
            var skipped = new ArrayList<ConfirmationSkip>();
            int recognized = 0;
            for (var ref : request.blocks()) {
                try {
                    var location = reviewCropLocation(input, ref);
                    var page = location.page();
                    var block = location.block();
                    DocumentBlockReview.verifyReviewable(block);
                    boolean imageScan = DocumentMediaProcessor.localScanNeedsReview(block);
                    String asset = imageScan ? verifiedLocalScanReviewAsset(id, path, input, page, block) : verifiedReviewAsset(id, path, input, block);
                    if (imageScan && asset == null) throw new IllegalArgumentException("图片文字对应的原图无法核验");
                    if (!formulaNeedsReview(block) && !otherNeedsReview(block, asset == null ? Set.of() : Set.of(asset)))
                        throw new IllegalArgumentException("该内容块无需核对");
                    var manual = manualFormulaArea(id, path, input, request.version(), page, block);
                    var target = new BlockRecognitionTarget(ref, blockRecognitionFingerprint(page, block, manual));
                    var item = candidateFor.apply(target, false);
                    if (item != null && (item.preview() == null || StringUtils.hasText(item.error())))
                        throw new IllegalArgumentException(StringUtils.hasText(item.error()) ? item.error() : "没有可确认的重新识别候选");
                    var preview = item == null ? null : item.preview();
                    var updated = DocumentBlockReview.confirmSelection(block, preview, asset);
                    // An unedited formula that cannot be compared with its complete source crop needs individual review.
                    if (preview == null && "formula".equals(block.type()) && hasPhysicalBlockCrop(info.getExt(), page)
                            && reviewBlockCrop(info, path, input, request.version(), location, true).possibleClipping())
                        throw new IncompleteFormulaCrop();
                    updates.put(ref, manual == null ? updated : withReviewSourceRectangle(updated, manual));
                    if (preview != null) recognized++;
                } catch (BlockRecognitionRevisionChanged stale) {
                    throw stale;
                } catch (IllegalArgumentException | IllegalStateException unconfirmable) {
                    skipped.add(new ConfirmationSkip(ref.page(), ref.blockId(), unconfirmable.getMessage()));
                }
            }
            String revision = request.artifactRevision();
            if (!updates.isEmpty()) {
                var pages = input.pages().stream().map(page -> new DocumentIngestionService.Page(page.page(), page.width(), page.height(),
                        page.coordinateUnit(), page.method(), page.blocks().stream().map(block -> block.page() == page.page()
                                ? updates.getOrDefault(new BlockRecognitionRef(page.page(), block.id()), block) : block).toList(), page.label())).toList();
                var rendered = DocumentMarkdownWriter.render(withStructuredPages(input, pages));
                verifyReviewProjection(input, rendered, updates.keySet());
                if (!request.dryRun()) {
                    var result = withQualityReport(rendered, extractionStore.currentReport(id, path, rendered));
                    if ("candidate".equals(request.version())) {
                        try { extractionStore.savePendingScan(id, path, result); }
                        catch (IOException failed) { throw new IllegalStateException("核对结果无法保存，原有正文保留", failed); }
                    } else saveExtractionResult(info, path, result, false, Set.of(), updates.keySet());
                    revision = markdownRevision(result);
                }
            }
            if (request.dryRun()) blockRecognitionReport(require(id), request.version(), request.sourceRevision(), request.artifactRevision());
            return new SelectedConfirmationResult(request.version(), revision, updates.size(), request.dryRun() ? 0 : updates.size(),
                    recognized, List.copyOf(skipped));
        } finally { if (lock != null) lock.unlock(); }
    }

    private static DocumentIngestionService.Block withReviewSourceRectangle(DocumentIngestionService.Block block, double[] rect) {
        return new DocumentIngestionService.Block(block.id(), block.type(), block.rawText(), block.cleanText(), block.page(),
                rect, block.width(), block.height(), block.confidence(), block.quality(), block.indexed(),
                block.start(), block.end(), block.level(), block.src(), block.latex(), block.latexStatus(), block.latexMessage(),
                block.markdown(), block.markdownStart(), block.markdownEnd(), block.presentation());
    }

    public record BatchBlockReview(String version, String sourceRevision, String artifactRevision,
                                   List<BatchReviewEvidence> results) { }

    public record BatchContentSnapshot(long id, String title, String version, String sourceRevision, String artifactRevision,
                                       List<BatchContentBlock> blocks) { }

    public record BatchContentBlock(int page, String blockId, String type, String text, String language, boolean indexed) { }

    public record BatchContentChange(int page, String blockId, String action, String contentType, String content, String language) { }

    public record BatchContentRequest(String version, String sourceRevision, String artifactRevision,
                                      List<BatchContentChange> changes) { }

    public record BatchContentDifference(int page, String blockId, String action, String beforeType, String afterType,
                                         String before, String after) { }

    public record BatchContentResult(String artifactRevision, List<BatchContentDifference> changes) { }

    private record BatchContentVersion(FileInfo file, Path source, String version, DocumentIngestionService.Extraction extraction) { }

    /** Read only selected completed pages. The script receives data for the resolved version and cannot choose what gets saved. */
    public BatchContentSnapshot readBatchContent(Long id, String version, List<Integer> pages) {
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请稍后再读取");
        try {
            var selected = loadBatchContentVersion(id, version);
            var extraction = selected.extraction();
            String title = java.util.Objects.toString(selected.file().getOriginName(), "资料 #" + id);
            return new BatchContentSnapshot(id, title, selected.version(), extraction.sourceSha256(), markdownRevision(extraction),
                    DocumentBatchContent.snapshot(extraction, pages));
        } finally { lock.unlock(); }
    }

    public BatchContentResult previewBatchContent(Long id, BatchContentRequest request) {
        return processBatchContent(id, request, false);
    }

    public BatchContentResult applyBatchContent(Long id, BatchContentRequest request) {
        return processBatchContent(id, request, true);
    }

    private BatchContentVersion loadBatchContentVersion(Long id, String requested) {
        if (!Set.of("latest", "candidate", "published").contains(String.valueOf(requested)))
            throw new IllegalArgumentException("请选择最新、已发布或待审核的清洗结果");
        FileInfo info = require(id);
        Path source = storageDir().resolve(info.getStoreName());
        if (!"published".equals(requested)) {
            var candidate = extractionStore.readPendingScan(id, source);
            if (candidate.isPresent()) return new BatchContentVersion(info, source, "candidate", candidate.get());
            if ("candidate".equals(requested)) throw new IllegalStateException("待审核清洗结果已变化，请重新读取");
        }
        return new BatchContentVersion(info, source, "published", currentExtraction(info)
                .orElseThrow(() -> new IllegalStateException("资料尚无可修改的清洗结果")));
    }

    private BatchContentResult processBatchContent(Long id, BatchContentRequest request, boolean apply) {
        if (request == null || !Set.of("candidate", "published").contains(String.valueOf(request.version()))
                || request.sourceRevision() == null || !request.sourceRevision().matches("[a-f0-9]{64}")
                || request.artifactRevision() == null || !request.artifactRevision().matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("需要明确的资料版本与修订编号，请重新读取");
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请稍后再修改");
        try {
            var selected = loadBatchContentVersion(id, request.version());
            var input = selected.extraction();
            verifyMarkdownRevision(input, request.sourceRevision(), request.artifactRevision());
            var plan = DocumentBatchContent.plan(input, request.changes());
            if (plan.differences().isEmpty()) return new BatchContentResult(request.artifactRevision(), List.of());

            var projected = DocumentMarkdownWriter.render(withStructuredPages(input, plan.pages()));
            var result = withQualityReport(projected, extractionStore.currentReport(id, selected.source(), projected));
            Set<BlockRecognitionRef> confirmed = plan.differences().stream().filter(change -> "replace".equals(change.action()))
                    .map(change -> new BlockRecognitionRef(change.page(), change.blockId())).collect(Collectors.toSet());
            verifyBatchContentProjection(input, result, confirmed);
            boolean candidate = "candidate".equals(selected.version());
            if (!candidate && losesReliableEvidence(selected.file(), result, false, java.util.Optional.of(input), Set.of(), confirmed))
                throw new IllegalStateException("本次改动会影响已有可靠正文或原文定位，请重新准备");
            if (apply) {
                if (candidate) {
                    try { extractionStore.savePendingScan(id, selected.source(), result); }
                    catch (IOException failure) { throw new IllegalStateException("待审核结果无法保存", failure); }
                } else {
                    saveExtractionResult(selected.file(), selected.source(), result, false, Set.of(), confirmed);
                }
            }
            return new BatchContentResult(markdownRevision(result), plan.differences());
        } finally { lock.unlock(); }
    }

    private static void verifyBatchContentProjection(DocumentIngestionService.Extraction input,
            DocumentIngestionService.Extraction result, Set<BlockRecognitionRef> confirmed) {
        if (result.completedPages() < input.completedPages())
            throw new IllegalArgumentException("改动会减少原件的有效页覆盖");
        for (int page = 0; page < input.pages().size(); page++) {
            var before = input.pages().get(page).blocks();
            var after = result.pages().get(page).blocks();
            for (int index = 0; index < before.size(); index++) {
                var old = before.get(index);
                if ((old.indexed() || confirmed.contains(new BlockRecognitionRef(old.page(), old.id()))) && !after.get(index).indexed())
                    throw new IllegalArgumentException("改动会产生无法收录的内容，请核对第 " + old.page() + " 页");
            }
        }
    }

    public record BatchReviewEvidence(int page, String blockId, String comparisonResponse, String blindResponse) { }

    public record OcrNoiseReviewRequest(String version, String sourceRevision, String artifactRevision) { }

    private record AppliedOcrNoiseReview(DocumentIngestionService.Extraction extraction, int eligible, int checked, int excluded) { }

    /** Resolve obvious noise in one saved PDF version using only original-image evidence. */
    public Map<String, Object> reviewSavedOcrNoise(Long id, OcrNoiseReviewRequest request) {
        if (request == null || !Set.of("published", "candidate").contains(String.valueOf(request.version()))
                || request.sourceRevision() == null || !request.sourceRevision().matches("[a-f0-9]{64}")
                || request.artifactRevision() == null || !request.artifactRevision().matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("请先刷新清洗结果，再选择要核对的版本");
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请稍后再次核对");
        try {
            FileInfo info = require(id);
            Path source = storageDir().resolve(info.getStoreName());
            boolean candidate = "candidate".equals(request.version());
            var input = (candidate ? extractionStore.readPendingScan(id, source) : currentExtraction(info))
                    .orElseThrow(() -> new IllegalStateException("清洗结果版本已变化，请刷新"));
            verifyMarkdownRevision(input, request.sourceRevision(), request.artifactRevision());
            var reviewed = reviewOcrNoise(info, source, input, SAVED_OCR_NOISE_BUDGET);
            String revision = request.artifactRevision();
            if (reviewed.excluded() > 0) {
                try {
                    if (candidate) extractionStore.savePendingScan(id, source, reviewed.extraction());
                    else extractionStore.save(id, source, reviewed.extraction());
                } catch (IOException failed) {
                    throw new IllegalStateException("核对结果无法保存，原有正文保留", failed);
                }
                revision = markdownRevision(reviewed.extraction());
            }
            return Map.of("version", request.version(), "artifactRevision", revision,
                    "eligible", reviewed.eligible(), "checked", reviewed.checked(), "excluded", reviewed.excluded(),
                    "held", reviewed.eligible() - reviewed.excluded());
        } finally { lock.unlock(); }
    }

    private AppliedOcrNoiseReview reviewOcrNoise(FileInfo info, Path source, DocumentIngestionService.Extraction input,
                                                 Duration budget) {
        if (!"pdf".equalsIgnoreCase(info.getExt()) || !StringUtils.hasText(input.sourceSha256()))
            return new AppliedOcrNoiseReview(input, 0, 0, 0);
        var reviewed = DocumentOcrNoiseReview.review(source, input, decorativeFigureClient, budget);
        if (reviewed.exclusions().isEmpty()) return new AppliedOcrNoiseReview(input, reviewed.eligible(), reviewed.checked(), 0);
        var pages = new ArrayList<DocumentIngestionService.Page>(input.pages().size());
        for (var page : input.pages()) {
            var blocks = page.blocks().stream().map(block -> reviewed.exclusions().contains(
                            new DocumentOcrNoiseReview.Key(page.page(), block.id()))
                            ? DocumentBlockReview.excludeOcrNoise(block) : block).toList();
            pages.add(new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(), page.method(),
                    blocks, page.label()));
        }
        var updated = DocumentMarkdownWriter.render(withStructuredPages(input, pages));
        if (updated.completedPages() != input.completedPages() || !java.util.Objects.equals(updated.text(), input.text())) {
            log.debug("资料 {} 自动排除会改变可用页或检索正文，保留待核对项", info.getId());
            return new AppliedOcrNoiseReview(input, reviewed.eligible(), reviewed.checked(), 0);
        }
        return new AppliedOcrNoiseReview(updated, reviewed.eligible(), reviewed.checked(), reviewed.exclusions().size());
    }

    public record DecorativeFigureReview(String version, String sourceRevision, String artifactRevision,
                                         List<DecorativeFigureSelection> results) { }

    public record DecorativeFigureSelection(int page, String figureBlockId) { }

    public record OriginalFigureRetention(String version, String sourceRevision, String artifactRevision) { }

    /** Restore saved figures and fold their OCR fragments into the verified original image. */
    public Map<String, Object> retainOriginalFigures(Long id, OriginalFigureRetention request) {
        if (request == null || !Set.of("published", "candidate").contains(String.valueOf(request.version()))
                || request.sourceRevision() == null || !request.sourceRevision().matches("[a-f0-9]{64}")
                || request.artifactRevision() == null || !request.artifactRevision().matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("原图版本参数无效，请刷新清洗报告");
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请稍后再保留原图");
        try {
            FileInfo info = require(id);
            Path source = storageDir().resolve(info.getStoreName());
            boolean candidate = "candidate".equals(request.version());
            var input = (candidate ? extractionStore.readPendingScan(id, source) : currentExtraction(info))
                    .filter(value -> "markdown".equals(value.format()))
                    .orElseThrow(() -> new IllegalStateException("清洗结果版本已变化，请刷新"));
            verifyMarkdownRevision(input, request.sourceRevision(), request.artifactRevision());
            var restored = DocumentOriginalFigureRecovery.recover(id, source, info.getExt(), input,
                    verifiedAssetNames(id, source, input));
            var assets = verifiedAssetNames(id, source, restored.extraction());
            var resolved = DocumentDecorativeReview.retainInOriginalImages(restored.extraction(), info.getExt(),
                    figure -> assets.contains(figure.src()));
            var strips = DocumentScanArtifactReview.detect(source, info.getExt(), resolved.extraction());
            var cleaned = DocumentDecorativeReview.discardScanArtifacts(resolved.extraction(), strips);
            if (restored.restored() > 0 || resolved.resolved() > 0 || cleaned != resolved.extraction()) {
                try {
                    if (candidate) extractionStore.savePendingScan(id, source, cleaned);
                    else extractionStore.save(id, source, cleaned);
                } catch (IOException failed) {
                    throw new IllegalStateException("保留原图结果无法保存，请刷新清洗报告", failed);
                }
            }
            return Map.of("version", request.version(), "artifactRevision", markdownRevision(cleaned),
                    "restoredImages", restored.restored(), "foldedFragments", resolved.resolved(),
                    "scanArtifacts", cleaned == resolved.extraction() ? 0 : strips.size());
        } finally { lock.unlock(); }
    }

    /** Keep one content-addressed revision and its accepted text while resolving decorative OCR fragments. */
    public Map<String, Object> reviewDecorativeFigures(Long id, DecorativeFigureReview review) {
        if (review == null || !Set.of("published", "candidate").contains(String.valueOf(review.version()))
                || review.sourceRevision() == null || !review.sourceRevision().matches("[a-f0-9]{64}")
                || review.artifactRevision() == null || !review.artifactRevision().matches("[a-f0-9]{64}")
                || review.results() == null || review.results().isEmpty() || review.results().size() > 1200)
            throw new IllegalArgumentException("装饰原图核对参数无效，请刷新清洗报告");
        var requested = new LinkedHashSet<DecorativeFigureSelection>();
        for (var selection : review.results()) {
            if (selection == null || selection.page() < 1 || !StringUtils.hasText(selection.figureBlockId())
                    || selection.figureBlockId().length() > 250 || selection.figureBlockId().codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("装饰原图核对内容无效");
            if (!requested.add(selection)) throw new IllegalArgumentException("同一原图不能重复提交核对");
        }
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请稍后再次核对");
        try {
            FileInfo info = require(id);
            Path path = storageDir().resolve(info.getStoreName());
            boolean candidate = "candidate".equals(review.version());
            var input = (candidate ? extractionStore.readPendingScan(id, path) : currentExtraction(info))
                    .orElseThrow(() -> new IllegalStateException("清洗结果版本已变化，请刷新"));
            verifyMarkdownRevision(input, review.sourceRevision(), review.artifactRevision());
            var checked = DocumentDecorativeReview.candidates(input, info.getExt(),
                    block -> verifiedReviewAsset(id, path, input, block) != null,
                    (page, blockId) -> requested.contains(new DecorativeFigureSelection(page, blockId)));
            var verified = new LinkedHashSet<DocumentIngestionService.Block>();
            var responses = new LinkedHashMap<DecorativeFigureSelection, String>();
            for (var item : checked) verified.add(item.figure());
            if (decorativeFigureClient != null && decorativeFigureClient.configured()) {
                long deadline = System.nanoTime() + DECORATIVE_PASS_BUDGET.toNanos();
                for (var item : checked) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) break;
                    try {
                        String verdict = classifyDecorativeFigure(id, path, input, item.figure().src(),
                                Duration.ofNanos(Math.min(remaining, DECORATIVE_FIRST_REQUEST_BUDGET.toNanos())));
                        if (verdict == null) break;
                        responses.put(new DecorativeFigureSelection(item.page(), item.figure().id()), verdict);
                    } catch (IOException | IllegalArgumentException failed) {
                        verified.remove(item.figure());
                    }
                }
            }
            var results = requested.stream().map(item -> new DocumentDecorativeReview.Evidence(
                    item.page(), item.figureBlockId(), responses.get(item))).toList();
            var applied = DocumentDecorativeReview.apply(input, info.getExt(),
                    verified::contains, results);
            if (applied.resolved() > 0) {
                try {
                    if (candidate) extractionStore.savePendingScan(id, path, applied.extraction());
                    else extractionStore.save(id, path, applied.extraction());
                } catch (IOException failed) {
                    throw new IllegalStateException("装饰原图核对结果无法保存，原件已保留", failed);
                }
            }
            return Map.of("version", review.version(), "artifactRevision", markdownRevision(applied.extraction()),
                    "resolved", applied.resolved(), "items", applied.items());
        } finally { lock.unlock(); }
    }

    private record ReviewBlockKey(int page, String blockId) { }

    private static final String MULTIMODAL_REVIEWED = "已多模态核对";

    /** Apply conservative review decisions to one pinned version with one render and save. */
    public Map<String, Object> reviewExtractionBatch(Long id, BatchBlockReview review) {
        var requested = validateBatchReview(review);
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请稍后再次核对");
        try {
            FileInfo info = require(id);
            Path path = storageDir().resolve(info.getStoreName());
            boolean candidate = "candidate".equals(review.version());
            var input = (candidate ? extractionStore.readPendingScan(id, path) : currentExtraction(info))
                    .orElseThrow(() -> new IllegalStateException("清洗结果版本已变化，请刷新"));
            verifyMarkdownRevision(input, review.sourceRevision(), review.artifactRevision());

            Map<ReviewBlockKey, String> statuses = new LinkedHashMap<>();
            var pages = new ArrayList<DocumentIngestionService.Page>(input.pages().size());
            for (var page : input.pages()) {
                if (!DocumentIngestionService.isCompletedPage(page)) {
                    pages.add(page);
                    continue;
                }
                var blocks = new ArrayList<>(page.blocks());
                boolean changed = false;
                for (int index = 0; index < blocks.size(); index++) {
                    var block = blocks.get(index);
                    var key = new ReviewBlockKey(page.page(), block.id());
                    var evidence = requested.get(key);
                    if (evidence == null) continue;
                    if (statuses.putIfAbsent(key, "ineligible") != null)
                        throw new IllegalStateException("内容块标识重复，请重新清洗该页");
                    String text = StringUtils.hasText(block.cleanText()) ? block.cleanText() : block.rawText();
                    if (!batchReviewable(info, page, block, text)) continue;
                    statuses.put(key, "held");
                    var decision = DocumentBatchReviewDecision.parse(evidence.comparisonResponse(), text);
                    if (!decision.applicable() || !DocumentBatchReviewDecision.agrees(decision,
                            DocumentBatchReviewDecision.parseBlind(evidence.blindResponse()))) continue;
                    boolean correction = "correct".equals(decision.action());
                    var checked = DocumentBlockReview.confirm(block, "text", correction ? decision.content() : null, null, null);
                    blocks.set(index, batchReviewProvenance(checked));
                    statuses.put(key, correction ? "corrected" : "confirmed");
                    changed = true;
                }
                pages.add(changed ? new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                        page.method(), List.copyOf(blocks), page.label()) : page);
            }
            long confirmed = statuses.values().stream().filter("confirmed"::equals).count();
            long corrected = statuses.values().stream().filter("corrected"::equals).count();
            long held = statuses.values().stream().filter("held"::equals).count();
            String revision = review.artifactRevision();
            if (confirmed + corrected > 0) {
                var result = DocumentMarkdownWriter.render(withStructuredPages(input, pages));
                if (result.completedPages() != input.completedPages()
                        || result.pages().stream().flatMap(page -> page.blocks().stream())
                        .filter(block -> MULTIMODAL_REVIEWED.equals(block.latexMessage()) && !block.indexed()).findAny().isPresent())
                    throw new IllegalArgumentException("批量核对会影响原有覆盖或产生无法收录的内容，未保存");
                if (candidate) {
                    try { extractionStore.savePendingScan(id, path, result); }
                    catch (IOException failed) { throw new IllegalStateException("核对结果无法保存，原有正文保留", failed); }
                } else saveExtractionResult(info, path, result);
                revision = markdownRevision(result);
            }
            var items = requested.keySet().stream().map(key -> Map.of("page", key.page(), "blockId", key.blockId(),
                    "status", statuses.getOrDefault(key, "ineligible"))).toList();
            return Map.of("version", review.version(), "artifactRevision", revision, "requested", requested.size(),
                    "confirmed", confirmed, "corrected", corrected, "held", held,
                    "ineligible", requested.size() - confirmed - corrected - held, "items", items);
        } finally { lock.unlock(); }
    }

    private static Map<ReviewBlockKey, BatchReviewEvidence> validateBatchReview(BatchBlockReview review) {
        if (review == null || !Set.of("published", "candidate").contains(String.valueOf(review.version()))
                || review.sourceRevision() == null || !review.sourceRevision().matches("[a-f0-9]{64}")
                || review.artifactRevision() == null || !review.artifactRevision().matches("[a-f0-9]{64}")
                || review.results() == null || review.results().isEmpty() || review.results().size() > 1200)
            throw new IllegalArgumentException("批量核对参数无效，请刷新清洗报告");
        var requested = new LinkedHashMap<ReviewBlockKey, BatchReviewEvidence>();
        for (var evidence : review.results()) {
            if (evidence == null || evidence.page() < 1 || !StringUtils.hasText(evidence.blockId()) || evidence.blockId().length() > 250
                    || evidence.comparisonResponse() != null && evidence.comparisonResponse().length() > 4096
                    || evidence.blindResponse() != null && evidence.blindResponse().length() > 4096)
                throw new IllegalArgumentException("批量核对内容无效");
            if (requested.putIfAbsent(new ReviewBlockKey(evidence.page(), evidence.blockId()), evidence) != null)
                throw new IllegalArgumentException("同一个内容块不能重复提交核对");
        }
        return requested;
    }

    private static boolean batchReviewable(FileInfo info, DocumentIngestionService.Page page, DocumentIngestionService.Block block,
                                           String candidate) {
        if (block.page() != page.page() || block.indexed() || !"low_confidence".equals(block.quality())
                || block.latexStatus() != null || block.latex() != null || DocumentBlockReview.hasManualDecision(block)
                || !DocumentBatchReviewDecision.eligible(block.type(), candidate)) return false;
        String ext = String.valueOf(info.getExt()).toLowerCase(Locale.ROOT);
        boolean physicalFile = "pdf".equals(ext) && "pt".equals(page.coordinateUnit())
                || RASTER_IMAGE_EXTENSIONS.contains(ext) && "px".equals(page.coordinateUnit());
        double[] rect = block.rect();
        return physicalFile && rect != null && rect.length == 4 && java.util.Arrays.stream(rect).allMatch(Double::isFinite)
                && Double.isFinite(page.width()) && Double.isFinite(page.height())
                && rect[0] >= 0 && rect[1] >= 0 && rect[2] <= page.width() && rect[3] <= page.height()
                && rect[2] > rect[0] && rect[3] > rect[1];
    }

    private static DocumentIngestionService.Block batchReviewProvenance(DocumentIngestionService.Block block) {
        return new DocumentIngestionService.Block(block.id(), block.type(), block.rawText(), block.cleanText(), block.page(),
                block.rect(), block.width(), block.height(), block.confidence(), block.quality(), block.indexed(),
                block.start(), block.end(), block.level(), block.src(), block.latex(), block.latexStatus(),
                MULTIMODAL_REVIEWED, block.markdown(), block.markdownStart(), block.markdownEnd(), block.presentation());
    }

    private String verifiedReviewAsset(Long id, Path path, DocumentIngestionService.Extraction input,
                                        DocumentIngestionService.Block block) {
        return DocumentBlockReview.isFigure(block) ? verifiedBlockAsset(id, path, input, block) : null;
    }

    private String verifiedLocalScanReviewAsset(Long id, Path path, DocumentIngestionService.Extraction input,
            DocumentIngestionService.Page page, DocumentIngestionService.Block marker) {
        var parent = localScanReviewParent(page, marker);
        return parent == null ? null : verifiedBlockAsset(id, path, input, parent);
    }

    private static DocumentIngestionService.Block localScanReviewParent(DocumentIngestionService.Page page,
                                                                        DocumentIngestionService.Block marker) {
        String parentId = DocumentMediaProcessor.localScanParent(marker);
        var parents = page.blocks().stream().filter(block -> parentId.equals(block.id())).limit(2).toList();
        if (parents.size() != 1) return null;
        var parent = parents.getFirst();
        return parent.page() == marker.page() && DocumentMediaProcessor.officeScanRegion(parent)
                && marker.src().equals(parent.src()) ? parent : null;
    }

    private String verifiedBlockAsset(Long id, Path path, DocumentIngestionService.Extraction input,
                                      DocumentIngestionService.Block block) {
        if (block.src() == null || !block.src().matches("assets/[a-f0-9]{64}\\.png")) return null;
        try {
            extractionStore.verifyAsset(id, path, input, block.src().substring(7, 71));
            return block.src();
        } catch (IOException | IllegalArgumentException missing) { return null; }
    }

    private DocumentIngestionService.Block insertReviewImage(FileInfo info, Path source,
            DocumentIngestionService.Extraction report, String version, ReviewCropLocation location, String cropRevision) {
        var block = location.block();
        var ext = String.valueOf(info.getExt()).toLowerCase(Locale.ROOT);
        if (!hasPhysicalBlockCrop(ext, location.page())) {
            String verified = verifiedBlockAsset(info.getId(), source, report, block);
            if (verified == null) throw new IllegalArgumentException("当前内容块没有可插入的原文裁图");
            return DocumentBlockReview.insertImage(block, verified, true);
        }
        var crop = reviewBlockCrop(info, source, report, version, location, true);
        if (crop.possibleClipping()) throw new IncompleteFormulaCrop();
        if (crop.formula() && (crop.revision() == null || !crop.revision().equals(cropRevision)))
            throw new BlockRecognitionRevisionChanged();
        try {
            String src = new DocumentMediaAssets(info.getId(), source).save(crop.png()).src();
            var image = DocumentBlockReview.insertImage(block, src, false);
            return crop.rect() == null ? image : withReviewSourceRectangle(image, crop.rect());
        } catch (Exception failed) {
            throw new IllegalStateException("原文裁图保存失败，请打开原文核对", failed);
        }
    }

    private static String retainExactReviewCrop(FileInfo info, Path path, DocumentIngestionService.Page page,
                                                 DocumentIngestionService.Block block) {
        double[] rect = block.rect();
        if (rect == null || rect.length != 4 || !java.util.Arrays.stream(rect).allMatch(Double::isFinite)
                || !Double.isFinite(page.width()) || !Double.isFinite(page.height())
                || rect[0] < 0 || rect[1] < 0 || rect[2] > page.width() || rect[3] > page.height()
                || rect[2] <= rect[0] || rect[3] <= rect[1])
            throw new IllegalArgumentException("缺少可靠的图片位置，请打开原件核对后修正或排除");
        try {
            byte[] png;
            String ext = String.valueOf(info.getExt()).toLowerCase(Locale.ROOT);
            if ("pdf".equals(ext) && "pt".equals(page.coordinateUnit())) {
                try (PDDocument document = Loader.loadPDF(path.toFile())) {
                    png = DocumentMediaAssets.pdfPng(document, page.page(), rect);
                }
            } else if (RASTER_IMAGE_EXTENSIONS.contains(ext) && "px".equals(page.coordinateUnit())) {
                png = DocumentMediaAssets.rasterPng(path, page.page() - 1, rect);
            } else throw new IllegalArgumentException("当前原件无法按此坐标保留图片，可打开原件核对后修正或排除");
            return new DocumentMediaAssets(info.getId(), path).save(png).src();
        } catch (IllegalArgumentException invalid) {
            throw invalid;
        } catch (Exception failed) {
            throw new IllegalStateException("原图裁剪或保存失败，请打开原件核对", failed);
        }
    }

    public record FormulaCodeCorrection(int page, String blockId, String expectedLatex, String code, String language,
                                        List<String> adjacentBlockIds) {
        public FormulaCodeCorrection(int page, String blockId, String expectedLatex, String code, String language) {
            this(page, blockId, expectedLatex, code, language, null);
        }
    }

    private record FormulaBlockKey(int page, String blockId) { }
    private static final String REVIEWED_AS_CODE = "已按原文更正为代码";
    private static final String MERGED_INTO_CODE = "已合并到原文核对后的代码块";

    /** Replace verified OCR misclassifications in one saved version, without recognizing the original again. */
    public Map<String, Object> correctFormulaCode(Long id, String version, String sourceRevision, String artifactRevision,
                                                  List<FormulaCodeCorrection> corrections) {
        if (!("published".equals(version) || "candidate".equals(version))
                || sourceRevision == null || !sourceRevision.matches("[a-f0-9]{64}")
                || artifactRevision == null || !artifactRevision.matches("[a-f0-9]{64}")
                || corrections == null || corrections.isEmpty() || corrections.size() > 100) {
            throw new IllegalArgumentException("请指定清洗版本与需要修正的公式");
        }
        Map<Integer, List<FormulaCodeCorrection>> remaining = new LinkedHashMap<>();
        Set<FormulaBlockKey> affected = new LinkedHashSet<>();
        for (var correction : corrections) {
            if (correction == null || correction.page() < 1 || !StringUtils.hasText(correction.blockId())
                    || correction.blockId().length() > 160 || correction.expectedLatex() == null
                    || correction.expectedLatex().length() > 12_000 || !StringUtils.hasText(correction.code())
                    || correction.code().length() > 12_000 || correction.code().indexOf(0) >= 0
                    || correction.language() != null && !correction.language().matches("[A-Za-z0-9_+-]{0,32}")) {
                throw new IllegalArgumentException("代码修正的页码、公式候选或代码格式无效");
            }
            if (!affected.add(new FormulaBlockKey(correction.page(), correction.blockId())))
                throw new IllegalArgumentException("同一个内容块不能重复修正");
            if (correction.adjacentBlockIds() != null) {
                if (correction.adjacentBlockIds().size() > 16)
                    throw new IllegalArgumentException("同一行代码的相邻文字块过多");
                for (String adjacent : correction.adjacentBlockIds()) {
                    if (!StringUtils.hasText(adjacent) || adjacent.length() > 160
                            || !affected.add(new FormulaBlockKey(correction.page(), adjacent)))
                        throw new IllegalArgumentException("相邻文字块无效或重复");
                }
            }
            remaining.computeIfAbsent(correction.page(), unused -> new ArrayList<>()).add(correction);
        }

        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请等待当前任务完成");
        try {
            FileInfo info = require(id);
            Path path = storageDir().resolve(info.getStoreName());
            var input = requireMarkdown(selectMarkdown(info, version));
            verifyMarkdownRevision(input, sourceRevision, artifactRevision);
            List<DocumentIngestionService.Page> pages = new ArrayList<>();
            for (var page : input.pages()) {
                var pageCorrections = remaining.remove(page.page());
                pages.add(pageCorrections == null ? page : repairCodePage(page, pageCorrections));
            }
            if (!remaining.isEmpty()) throw new IllegalStateException("公式候选已变化，请重新加载后修正");
            var result = DocumentMarkdownWriter.render(withStructuredPages(input, pages));
            if ("candidate".equals(version)) {
                try { extractionStore.savePendingScan(id, path, result); }
                catch (IOException failed) { throw new IllegalStateException("代码修正无法保存，原有正文保留", failed); }
            } else saveExtractionResult(info, path, result);
            return Map.of("corrected", corrections.size(), "version", version, "artifactRevision", markdownRevision(result));
        } finally { lock.unlock(); }
    }

    private static DocumentIngestionService.Page repairCodePage(DocumentIngestionService.Page page,
                                                                 List<FormulaCodeCorrection> corrections) {
        var originals = page.blocks().stream().collect(Collectors.toMap(DocumentIngestionService.Block::id, block -> block));
        Map<String, DocumentIngestionService.Block> changes = new LinkedHashMap<>();
        for (var correction : corrections) {
            var block = originals.get(correction.blockId());
            if (block == null || block.page() != page.page() || !"formula".equals(block.type())
                    || !("needs_review".equals(block.latexStatus()) || "recognized".equals(block.latexStatus()))
                    || !correction.expectedLatex().equals(block.latex() == null ? "" : block.latex())) {
                throw new IllegalStateException("公式候选已变化，请重新加载后修正");
            }
            double[] rect = block.rect();
            DocumentBlockReview.requireContentBlock(block);
            if (correction.adjacentBlockIds() != null) for (String adjacent : correction.adjacentBlockIds()) {
                var fragment = originals.get(adjacent);
                if (fragment == null || fragment.page() != page.page() || !fragment.indexed()
                        || !Set.of("para", "paragraph", "text", "markdown").contains(fragment.type())) {
                    throw new IllegalStateException("相邻文字块已变化，请重新加载后修正");
                }
                rect = codeLineBounds(rect, fragment.rect());
                var hidden = new DocumentIngestionService.Presentation(null, "resolver_only", null, null, null, null);
                changes.put(adjacent, new DocumentIngestionService.Block(fragment.id(), fragment.type(), fragment.rawText(),
                        fragment.cleanText(), fragment.page(), fragment.rect(), fragment.width(), fragment.height(),
                        fragment.confidence(), "accepted", false, -1, -1, fragment.level(), fragment.src(),
                        null, null, MERGED_INTO_CODE, null, -1, -1, hidden));
            }
            String code = correction.code().replace("\r\n", "\n").replace('\r', '\n');
            changes.put(block.id(), new DocumentIngestionService.Block(block.id(), "code", code, code, block.page(),
                    rect, block.width(), block.height(), block.confidence(), "accepted", true,
                    -1, -1, block.level(), block.src(), null, null, REVIEWED_AS_CODE,
                    DocumentMarkdownWriter.fenced(code, correction.language()), -1, -1, null));
        }
        return new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                page.method(), page.blocks().stream().map(block -> changes.getOrDefault(block.id(), block)).toList(), page.label());
    }

    private static double[] codeLineBounds(double[] first, double[] second) {
        if (first == null || first.length != 4 || second == null || second.length != 4
                || !java.util.Arrays.stream(first).allMatch(Double::isFinite) || !java.util.Arrays.stream(second).allMatch(Double::isFinite)
                || first[2] <= first[0] || second[2] <= second[0] || Math.min(first[3], second[3]) <= Math.max(first[1], second[1])
                || Math.max(first[0], second[0]) - Math.min(first[2], second[2]) > Math.max(12, first[3] - first[1]))
            throw new IllegalStateException("只有原文同一行的相邻文字块可以合并");
        return new double[]{Math.min(first[0], second[0]), Math.min(first[1], second[1]),
                Math.max(first[2], second[2]), Math.max(first[3], second[3])};
    }

    /** Reviewing a formula changes the candidate only; this explicit action approves its retrieval projection. */
    public Map<String, Object> publishScan(Long id, String sourceRevision, String artifactRevision) {
        if (!StringUtils.hasText(sourceRevision) || !StringUtils.hasText(artifactRevision))
            throw new IllegalArgumentException("请先加载并核对要入库的扫描版本");
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请等待当前任务完成");
        try {
            FileInfo info = require(id);
            var selection = selectMarkdown(info, "candidate");
            var candidate = requireMarkdown(selection);
            verifyMarkdownRevision(candidate, sourceRevision, artifactRevision);
            Path path = storageDir().resolve(info.getStoreName());
            var review = markdownReviewSummary(candidate, assetNames(extractionStore.assets(id, path, candidate)));
            var blockers = retrievalBlockers(info, candidate, review, currentExtraction(info));
            if (!blockers.isEmpty()) throw new IllegalStateException(String.join("；", blockers));
            saveExtractionResult(info, path, candidate, selection.published() != null);
            clearPendingScan(id, path);
            return detailMap(id);
        } finally { lock.unlock(); }
    }

    public Map<String, Object> retainPublishedFormula(Long id, String sourceRevision, String artifactRevision,
                                                       String publishedArtifactRevision, int page, String blockId) {
        return retainPublishedFormula(id, sourceRevision, artifactRevision, publishedArtifactRevision, page, blockId, false);
    }

    public Map<String, Object> retainPublishedFormula(Long id, String sourceRevision, String artifactRevision,
                                                       String publishedArtifactRevision, int page, String blockId, boolean keepBoth) {
        if (page < 1 || !StringUtils.hasText(blockId) || blockId.length() > 250)
            throw new IllegalArgumentException("公式位置无效，请刷新清洗结果");
        return retainPublishedFormulas(id, sourceRevision, artifactRevision, publishedArtifactRevision,
                new FormulaBlockKey(page, blockId), keepBoth);
    }

    public Map<String, Object> retainPublishedFormulas(Long id, String sourceRevision, String artifactRevision,
                                                        String publishedArtifactRevision) {
        return retainPublishedFormulas(id, sourceRevision, artifactRevision, publishedArtifactRevision, null, false);
    }

    public record PublishedFormulaResolution(String sourceRevision, String artifactRevision, String publishedArtifactRevision,
                                             int page, String blockId, String choice, String latex, String contentType,
                                             String content, String language, String candidateBlockId,
                                             List<String> relatedPublishedBlockIds, double[] codeRect, Integer remainderOffset,
                                             double[] remainderRect) {
        public PublishedFormulaResolution(String sourceRevision, String artifactRevision, String publishedArtifactRevision,
                                          int page, String blockId, String choice, String latex) {
            this(sourceRevision, artifactRevision, publishedArtifactRevision, page, blockId, choice, latex, null, null);
        }

        public PublishedFormulaResolution(String sourceRevision, String artifactRevision, String publishedArtifactRevision,
                                          int page, String blockId, String choice, String latex, String contentType, String content) {
            this(sourceRevision, artifactRevision, publishedArtifactRevision, page, blockId, choice, latex, contentType, content, null);
        }

        public PublishedFormulaResolution(String sourceRevision, String artifactRevision, String publishedArtifactRevision,
                                          int page, String blockId, String choice, String latex, String contentType,
                                          String content, String language) {
            this(sourceRevision, artifactRevision, publishedArtifactRevision, page, blockId, choice, latex, contentType,
                    content, language, null, null, null, null, null);
        }
    }

    public record PublishedFormulaRecognition(String sourceRevision, String artifactRevision, String publishedArtifactRevision,
                                              int page, String blockId, String method) { }

    public record CodeContinuation(String sourceRevision, String artifactRevision, String publishedArtifactRevision,
                                   int page, String blockId, int continuationPage, String continuationBlockId,
                                   String content, Integer remainderOffset, double[] continuationRect, double[] remainderRect) {
        public CodeContinuation(String sourceRevision, String artifactRevision, String publishedArtifactRevision,
                                int page, String blockId, int continuationPage, String continuationBlockId, String content) {
            this(sourceRevision, artifactRevision, publishedArtifactRevision, page, blockId, continuationPage,
                    continuationBlockId, content, null, null, null);
        }
    }

    public record CodeRegionRepair(String sourceRevision, String artifactRevision, String publishedArtifactRevision,
                                  List<CodeRegionEdit> edits, boolean validateOnly) {
        public CodeRegionRepair(String sourceRevision, String artifactRevision, String publishedArtifactRevision,
                                List<CodeRegionEdit> edits) {
            this(sourceRevision, artifactRevision, publishedArtifactRevision, edits, false);
        }
    }

    public record CodeRegionEdit(int page, List<String> blockIds, List<CodeRegionPart> parts,
                                List<String> excludePublishedFormulaIds) { }

    public record CodeRegionPart(String type, String content, String language, double[] rect,
                                String continuationKey, String blockId, Integer start, Integer end) { }

    public record TableRegionRepair(String version, String sourceRevision, String artifactRevision,
                                    List<TableRegionEdit> edits, List<Integer> resolvedPages, boolean validateOnly) { }

    public record TableRegionEdit(int page, List<String> blockIds, double[] rect, List<List<String>> rows, Boolean hasHeader) { }

    /** Repair verified table cells from retained source regions without rescanning or changing other blocks. */
    public Map<String, Object> repairTableRegions(Long id, TableRegionRepair request) {
        if (request == null || request.edits() == null || request.resolvedPages() == null
                || request.edits().isEmpty() && request.resolvedPages().isEmpty())
            throw new IllegalArgumentException("请选择要修正或确认的表格页");
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请等待当前任务完成");
        try {
            FileInfo info = require(id);
            var input = blockRecognitionReport(info, request.version(), request.sourceRevision(), request.artifactRevision());
            if (!"markdown".equals(input.format()))
                throw new IllegalArgumentException("当前版本没有可修正的结构化 Markdown");
            var warnings = Set.copyOf(input.report().warnings());
            var resolved = new LinkedHashSet<Integer>();
            for (Integer page : request.resolvedPages()) {
                if (page == null || page < 1 || !resolved.add(page) || !warnings.contains(tablePendingNotice(page))
                        || input.pages().stream().noneMatch(value -> value.page() == page && hasPhysicalFormulaCoordinates(value)))
                    throw new IllegalArgumentException("待确认的表格页无效、重复或已处理");
            }
            var edits = new LinkedHashMap<Integer, List<TableRegionEdit>>();
            var touched = new LinkedHashSet<BlockRecognitionRef>();
            for (var edit : request.edits()) {
                if (edit == null || edit.page() < 1 || !warnings.contains(tablePendingNotice(edit.page()))
                        || edit.blockIds() == null || edit.blockIds().isEmpty())
                    throw new IllegalArgumentException("请为待核对的表格页指定原文内容块");
                for (String blockId : edit.blockIds()) {
                    var ref = new BlockRecognitionRef(edit.page(), blockId);
                    if (!validBlockRecognitionRef(ref) || !touched.add(ref))
                        throw new IllegalArgumentException("不能重复替换表格内容块");
                }
                edits.computeIfAbsent(edit.page(), unused -> new ArrayList<>()).add(edit);
            }
            var repairedPages = Set.copyOf(edits.keySet());
            var pages = new ArrayList<DocumentIngestionService.Page>();
            for (var page : input.pages()) {
                var pageEdits = edits.remove(page.page());
                pages.add(pageEdits == null ? page : repairTablesOnPage(page, pageEdits));
            }
            if (!edits.isEmpty()) throw new BlockRecognitionRevisionChanged();
            var replacements = new LinkedHashMap<String, String>();
            for (int page : resolved) replacements.put(tablePendingNotice(page),
                    "第 " + page + " 页表格结构已对照原文" + (repairedPages.contains(page) ? "修正" : "核对"));
            var report = input.report();
            var updatedReport = new DocumentIngestionService.QualityReport(report.totalPages(), report.processedPages(),
                    report.ocrPages(), report.rejectedPages(), report.meanConfidence(),
                    report.warnings().stream().map(warning -> replacements.getOrDefault(warning, warning)).toList(),
                    report.truncated(), report.partial());
            var rendered = DocumentMarkdownWriter.render(withQualityReport(withStructuredPages(input, pages), updatedReport));
            Path path = storageDir().resolve(info.getStoreName());
            var result = withQualityReport(rendered, extractionStore.currentReport(id, path, rendered));
            if (!request.validateOnly()) {
                if ("candidate".equals(request.version())) {
                    try { extractionStore.savePendingScan(id, path, result); }
                    catch (IOException failure) { throw new IllegalStateException("表格修正无法保存，原有清洗结果保留", failure); }
                } else saveExtractionResult(info, path, result, false, touched);
            }
            return Map.of("artifactRevision", request.validateOnly() ? request.artifactRevision() : markdownRevision(result),
                    "version", request.version(), "repaired", request.edits().size(), "resolvedPages", List.copyOf(resolved),
                    "partial", result.report().partial(), "validateOnly", request.validateOnly());
        } finally { lock.unlock(); }
    }

    private static String tablePendingNotice(int page) {
        return "第 " + page + " 页表格结构待核对，已保留可用文字与坐标";
    }

    private static DocumentIngestionService.Page repairTablesOnPage(DocumentIngestionService.Page page, List<TableRegionEdit> edits) {
        if (!hasPhysicalFormulaCoordinates(page)) throw new IllegalArgumentException("表格修正必须保留原文页坐标");
        var blocks = new ArrayList<>(page.blocks());
        double tolerance = "px".equals(page.coordinateUnit()) ? 8 * 96.0 / 72 : 8;
        for (var edit : edits) {
            double[] area = exactRecognitionArea(page, edit.rect());
            var ids = new LinkedHashSet<>(edit.blockIds());
            var targets = blocks.stream().filter(block -> ids.contains(block.id())).toList();
            if (targets.size() != ids.size() || targets.stream().map(DocumentIngestionService.Block::id).distinct().count() != ids.size())
                throw new BlockRecognitionRevisionChanged();
            if (targets.stream().anyMatch(block -> block.page() != page.page() || !isTableRepairSource(block)
                    || !hasExactRecognitionArea(page, block.rect()) || !containsCodeRegion(area, block.rect(), tolerance)
                    || regionCoverage(block.rect(), area) < .7))
                throw new IllegalArgumentException("第 " + page.page() + " 页表格包含不可替换或跨出原文表格区域的内容块");
            if (blocks.stream().anyMatch(block -> !ids.contains(block.id()) && block.indexed()
                    && hasExactRecognitionArea(page, block.rect()) && regionCoverage(block.rect(), area) >= .18))
                throw new IllegalArgumentException("第 " + page.page() + " 页表格区域与未选中的正文内容重叠");
            String table = reviewedTableHtml(edit.rows(), Boolean.TRUE.equals(edit.hasHeader()));
            var first = targets.getFirst();
            int position = blocks.indexOf(first);
            blocks.removeIf(block -> ids.contains(block.id()));
            blocks.add(position, new DocumentIngestionService.Block(first.id(), "table", table, table, page.page(),
                    area.clone(), page.width(), page.height(), null, "accepted", true, -1, -1, 0,
                    null, null, null, DocumentBlockReview.CONFIRMED, table, -1, -1));
        }
        return new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                page.method(), List.copyOf(blocks), page.label());
    }

    private static boolean isTableRepairSource(DocumentIngestionService.Block block) {
        return Set.of("para", "paragraph", "text", "markdown", "heading", "table").contains(String.valueOf(block.type()))
                && block.indexed() && !StringUtils.hasText(block.src()) && block.presentation() == null
                && !DocumentBlockReview.hasManualDecision(block) && !DocumentBlockReview.isResolved(block);
    }

    private static String reviewedTableHtml(List<List<String>> rows, boolean hasHeader) {
        if (rows == null || rows.isEmpty() || rows.getFirst() == null || rows.getFirst().isEmpty())
            throw new IllegalArgumentException("请填写可核验的原文表格行列");
        int columns = rows.getFirst().size();
        boolean hasText = false;
        var html = new StringBuilder("<table>");
        html.append(hasHeader ? "<thead>" : "<tbody>");
        for (int row = 0; row < rows.size(); row++) {
            if (hasHeader && row == 1) html.append("</thead><tbody>");
            String tag = hasHeader && row == 0 ? "th" : "td";
            var values = rows.get(row);
            if (values == null || values.size() != columns)
                throw new IllegalArgumentException("表格每行必须保留同样数量的单元格");
            html.append("<tr>");
            for (String value : values) {
                if (value == null || value.codePoints().anyMatch(cp -> Character.isISOControl(cp)
                        && cp != '\n' && cp != '\r' && cp != '\t'))
                    throw new IllegalArgumentException("表格单元格必须是有效原文文字");
                hasText |= StringUtils.hasText(value);
                String escaped = org.springframework.web.util.HtmlUtils.htmlEscape(value.replace("\r\n", "\n").replace('\r', '\n'));
                html.append('<').append(tag).append('>').append(escaped.replace("\n", "<br>"))
                        .append("</").append(tag).append('>');
            }
            html.append("</tr>");
        }
        if (!hasText) throw new IllegalArgumentException("表格没有可收录文字");
        return html.append(hasHeader && rows.size() == 1 ? "</thead></table>" : "</tbody></table>").toString();
    }

    private record CodeRegionLink(DocumentIngestionService.Page page, DocumentIngestionService.Block block, String language) { }

    /** Replace verified code regions together in the pending version after validating every affected source part. */
    public Map<String, Object> repairCodeRegions(Long id, CodeRegionRepair request) {
        if (request == null || request.edits() == null || request.edits().isEmpty())
            throw new IllegalArgumentException("请选择要核对的代码区域");
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请等待当前任务完成");
        try {
            FileInfo info = require(id);
            var versions = publishedFormulaVersions(info, request.sourceRevision(), request.artifactRevision(),
                    request.publishedArtifactRevision());
            var candidate = versions.candidate();
            var before = unpreservedFormulas(versions.published(), candidate);
            var edits = new LinkedHashMap<Integer, List<CodeRegionEdit>>();
            var touched = new LinkedHashSet<BlockRecognitionRef>();
            var coveredOldFormulas = new LinkedHashSet<BlockRecognitionRef>();
            for (var edit : request.edits()) {
                if (edit == null || edit.page() < 1 || edit.blockIds() == null || edit.blockIds().isEmpty()
                        || edit.parts() == null || edit.parts().isEmpty())
                    throw new IllegalArgumentException("请填写页码、已核对的内容块和替换片段");
                for (String blockId : edit.blockIds()) {
                    var ref = new BlockRecognitionRef(edit.page(), blockId);
                    if (!validBlockRecognitionRef(ref) || !touched.add(ref))
                        throw new IllegalArgumentException("不能重复替换同一个内容块");
                }
                edits.computeIfAbsent(edit.page(), unused -> new ArrayList<>()).add(edit);
            }
            var links = new LinkedHashMap<String, List<CodeRegionLink>>();
            var pages = new ArrayList<DocumentIngestionService.Page>();
            for (var page : candidate.pages()) {
                var pageEdits = edits.remove(page.page());
                pages.add(pageEdits == null ? page : repairCodeRegionsOnPage(page, versions.published(), pageEdits, coveredOldFormulas, links));
            }
            if (!edits.isEmpty()) throw new BlockRecognitionRevisionChanged();
            var linked = applyRepairedCodeLinks(pages, links);
            var result = DocumentMarkdownWriter.render(withStructuredPages(candidate, linked));
            var remaining = unpreservedFormulas(versions.published(), result);
            var selected = before.stream().filter(plan -> coveredOldFormulas.contains(
                    new BlockRecognitionRef(plan.old().page(), plan.old().id()))).toList();
            if (request.validateOnly()) validatePublishedFormulaDecisions(remaining, before, selected);
            else savePublishedFormulaDecisions(info, result, remaining, before, selected);
            return Map.of("artifactRevision", request.validateOnly() ? request.artifactRevision() : markdownRevision(result),
                    "repaired", request.edits().size(), "resolved", coveredOldFormulas.size(), "remaining", remaining.size(),
                    "validateOnly", request.validateOnly());
        } finally { lock.unlock(); }
    }

    private static DocumentIngestionService.Page repairCodeRegionsOnPage(DocumentIngestionService.Page page,
            DocumentIngestionService.Extraction published, List<CodeRegionEdit> edits,
            Set<BlockRecognitionRef> coveredOldFormulas, Map<String, List<CodeRegionLink>> links) {
        if (!hasPhysicalFormulaCoordinates(page)) throw new IllegalArgumentException("代码区域必须对应原文页坐标");
        var blocks = new ArrayList<>(page.blocks());
        for (var edit : edits) {
            var targets = new LinkedHashMap<String, DocumentIngestionService.Block>();
            int first = -1;
            for (String id : edit.blockIds()) {
                var matches = blocks.stream().filter(block -> block.page() == page.page() && id.equals(block.id())).limit(2).toList();
                if (matches.size() != 1) throw new BlockRecognitionRevisionChanged();
                var target = matches.getFirst();
                int index = blocks.indexOf(target);
                if (first < 0) first = index;
                if (index != first + targets.size())
                    throw new IllegalArgumentException("每次替换须选中顺序相邻的内容块");
                if (!repairableCodeRegionBlock(target) || !hasExactRecognitionArea(page, target.rect()))
                    throw new IllegalArgumentException("代码区域包含已经核对或无法定位的内容块");
                targets.put(id, target);
            }
            var repaired = repairCodeRegionParts(page, edit, targets, links);
            validateRepairedCodeRegion(page, targets, repaired, blocks);
            blocks.subList(first, first + targets.size()).clear();
            blocks.addAll(first, repaired);
            selectRepairedFormulaExclusions(page, published, edit, repaired, blocks, coveredOldFormulas);
        }
        return new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                page.method(), List.copyOf(blocks), page.label());
    }

    private static boolean repairableCodeRegionBlock(DocumentIngestionService.Block block) {
        return Set.of("para", "paragraph", "text", "markdown", "heading", "formula").contains(String.valueOf(block.type()))
                && !DocumentBlockReview.hasManualDecision(block) && !DocumentBlockReview.isResolved(block)
                && (block.latexMessage() == null || !block.latexMessage().contains(PUBLISHED_FORMULA_REVIEW))
                && (!StringUtils.hasText(block.src()) || "formula".equals(block.type()) && block.src().matches("assets/[a-f0-9]{64}\\.png"))
                && (block.presentation() == null || "formula".equals(block.type())
                    && "block".equals(block.presentation().placement()) && block.presentation().groupId() == null);
    }

    private static List<DocumentIngestionService.Block> repairCodeRegionParts(DocumentIngestionService.Page page,
            CodeRegionEdit edit, Map<String, DocumentIngestionService.Block> targets, Map<String, List<CodeRegionLink>> links) {
        var parts = new ArrayList<DocumentIngestionService.Block>();
        var ends = new LinkedHashMap<String, Integer>();
        var divisions = new ArrayList<>(targets.keySet());
        int preceding = -1;
        for (var part : edit.parts()) {
            if (part == null) throw new IllegalArgumentException("替换片段不能为空");
            if ("code".equals(part.type())) {
                var rect = exactRecognitionArea(page, part.rect());
                if (part.blockId() != null || part.start() != null || part.end() != null
                        || !StringUtils.hasText(part.content()))
                    throw new IllegalArgumentException("请提供已经对照原文的代码");
                String id = edit.parts().size() == 1 && targets.size() == 1 ? divisions.getFirst()
                        : "reviewed-code-" + UUID.randomUUID();
                var code = DocumentBlockReview.confirm(new DocumentIngestionService.Block(id, "code", part.content(),
                        part.content(), page.page(), rect.clone(), page.width(), page.height(), null, "accepted",
                        true, -1, -1), "code", part.content(), part.language(), null);
                parts.add(code);
                if (StringUtils.hasText(part.continuationKey())) {
                    if (!part.continuationKey().matches("[A-Za-z0-9_.-]{1,100}") || !StringUtils.hasText(part.language()))
                        throw new IllegalArgumentException("跨页代码需要分组标识和统一语言");
                    links.computeIfAbsent(part.continuationKey(), unused -> new ArrayList<>())
                            .add(new CodeRegionLink(page, code, part.language()));
                }
            } else if ("preserve".equals(part.type())) {
                var target = targets.get(part.blockId());
                if (target == null || part.content() != null || part.language() != null || part.continuationKey() != null)
                    throw new IllegalArgumentException("保留片段须来自所选原文内容块");
                int index = divisions.indexOf(part.blockId());
                if (index < preceding) throw new IllegalArgumentException("保留正文顺序必须与原文一致");
                preceding = index;
                parts.add(preserveCodeRegionText(page, target, part, ends));
            } else throw new IllegalArgumentException("请选择代码或保留原正文");
        }
        if (parts.stream().noneMatch(block -> "code".equals(block.type())))
            throw new IllegalArgumentException("每个替换区域都须包含已核对的代码");
        return List.copyOf(parts);
    }

    private static DocumentIngestionService.Block preserveCodeRegionText(DocumentIngestionService.Page page,
            DocumentIngestionService.Block original, CodeRegionPart part, Map<String, Integer> ends) {
        String text = java.util.Objects.toString(original.cleanText(), "");
        int start = part.start() == null ? 0 : part.start();
        int end = part.end() == null ? text.length() : part.end();
        int prior = ends.getOrDefault(original.id(), 0);
        if (start < prior || start < 0 || end > text.length() || start >= end
                || start > 0 && text.charAt(start - 1) != '\n'
                || end < text.length() && text.charAt(end) != '\n' && text.charAt(end - 1) != '\n')
            throw new IllegalArgumentException("保留正文须按原有完整行选择且不得重复");
        ends.put(original.id(), end);
        if (start == 0 && end == text.length()) {
            if (part.rect() != null && !Arrays.equals(part.rect(), original.rect()))
                throw new IllegalArgumentException("完整保留的内容块须沿用原有位置");
            return original;
        }
        var area = exactRecognitionArea(page, part.rect());
        if (!containsCodeRegion(original.rect(), area, 8)
                || !Set.of("para", "paragraph", "text", "markdown").contains(original.type()))
            throw new IllegalArgumentException("只能拆分具有明确原文位置的普通正文");
        var markdown = original.markdown();
        boolean literal = DocumentMarkdownWriter.literalText(text).equals(markdown);
        if (!literal && !DocumentMarkdownWriter.inlineText(text).equals(markdown))
            throw new IllegalArgumentException("无法安全保留所选正文原有格式");
        String preserved = text.substring(start, end);
        if (!StringUtils.hasText(preserved))
            throw new IllegalArgumentException("保留片段没有可用正文");
        String fragment = literal ? DocumentMarkdownWriter.literalText(preserved) : DocumentMarkdownWriter.inlineText(preserved);
        if (!markdown.contains(fragment.strip()))
            throw new IllegalArgumentException("无法核验保留片段的原有 Markdown");
        String id = prior == 0 ? original.id() : "retained-prose-" + UUID.randomUUID();
        return new DocumentIngestionService.Block(id, original.type(), preserved, preserved, original.page(), area.clone(),
                original.width(), original.height(), original.confidence(), original.quality(), original.indexed(), -1, -1,
                original.level(), original.src(), null, null, original.latexMessage(), fragment, -1, -1, original.presentation());
    }

    private static void validateRepairedCodeRegion(DocumentIngestionService.Page page,
            Map<String, DocumentIngestionService.Block> targets, List<DocumentIngestionService.Block> parts,
            List<DocumentIngestionService.Block> originalBlocks) {
        double tolerance = "px".equals(page.coordinateUnit()) ? 8 * 96.0 / 72 : 8;
        double[] bounds = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, 0, 0};
        for (var target : targets.values()) {
            var rect = target.rect();
            bounds[0] = Math.min(bounds[0], rect[0]);
            bounds[1] = Math.min(bounds[1], rect[1]);
            bounds[2] = Math.max(bounds[2], rect[2]);
            bounds[3] = Math.max(bounds[3], rect[3]);
        }
        double previousBottom = 0;
        for (var part : parts) {
            var area = part.rect();
            if (area[1] < previousBottom - 2 || !containsCodeRegion(bounds, area, tolerance)
                    || regionCoverage(area, bounds) < .7)
                throw new IllegalArgumentException("第 " + page.page() + " 页的替换区域超出所选内容或彼此重叠");
            previousBottom = area[3];
            if (!"code".equals(part.type())) continue;
            if (originalBlocks.stream().anyMatch(block -> !targets.containsKey(block.id())
                    && !DocumentBlockReview.isPublishedFormulaExclusion(block)
                    && !"page_furniture".equals(block.quality()) && hasExactRecognitionArea(page, block.rect())
                    && regionCoverage(block.rect(), area) >= .20 && regionCoverage(area, block.rect()) >= .08))
                throw new IllegalArgumentException("第 " + page.page() + " 页的代码区域与未选中的内容重叠");
        }
        for (var target : targets.values()) {
            if (parts.contains(target)) continue;
            if ("heading".equals(target.type())) {
                String badge = java.util.Objects.toString(target.cleanText(), "").strip().toLowerCase(Locale.ROOT);
                if (parts.stream().noneMatch(part -> "code".equals(part.type())
                        && containsCodeRegion(part.rect(), target.rect(), tolerance)
                        && part.markdown().lines().findFirst().orElse("").replaceFirst("^[\u0060]+", "").equals(badge)))
                    throw new IllegalArgumentException("只能替换位于代码区域内的原始语言标签，正文标题须保留");
            }
            if (!codePartsCoverSource(target.rect(), parts, tolerance))
                throw new IllegalArgumentException("第 " + page.page() + " 页的内容块 " + target.id() + " 尚有未保留且未被代码覆盖的范围");
        }
    }

    private static boolean codePartsCoverSource(double[] source, List<DocumentIngestionService.Block> parts, double tolerance) {
        double coveredTo = source[1];
        for (var part : parts) {
            var area = part.rect();
            double overlap = Math.min(area[2], source[2]) - Math.max(area[0], source[0]);
            if (overlap < .6 * Math.min(area[2] - area[0], source[2] - source[0])) continue;
            if (area[1] > coveredTo + tolerance) break;
            if (area[3] > coveredTo) coveredTo = area[3];
        }
        return coveredTo >= source[3] - tolerance;
    }

    private static void selectRepairedFormulaExclusions(DocumentIngestionService.Page page,
            DocumentIngestionService.Extraction published, CodeRegionEdit edit, List<DocumentIngestionService.Block> parts,
            List<DocumentIngestionService.Block> blocks, Set<BlockRecognitionRef> covered) {
        if (edit.excludePublishedFormulaIds() == null || edit.excludePublishedFormulaIds().isEmpty()) return;
        var oldPages = published.pages().stream().filter(old -> old.page() == page.page()).limit(2).toList();
        if (oldPages.size() != 1) throw new BlockRecognitionRevisionChanged();
        var oldPage = oldPages.getFirst();
        for (String id : edit.excludePublishedFormulaIds()) {
            var ref = new BlockRecognitionRef(page.page(), id);
            if (!validBlockRecognitionRef(ref) || !covered.add(ref))
                throw new IllegalArgumentException("旧版公式位置无效或重复");
            var matches = oldPage.blocks().stream().filter(block -> id.equals(block.id())).limit(2).toList();
            if (matches.size() != 1) throw new BlockRecognitionRevisionChanged();
            var old = matches.getFirst();
            if (!"formula".equals(old.type()) || !old.indexed() || old.page() != page.page()
                    || !java.util.Objects.equals(oldPage.coordinateUnit(), page.coordinateUnit())
                    || Math.abs(oldPage.width() - page.width()) > .5 || Math.abs(oldPage.height() - page.height()) > .5
                    || !hasExactRecognitionArea(oldPage, old.rect())
                    || parts.stream().noneMatch(part -> "code".equals(part.type())
                    && regionCoverage(old.rect(), part.rect()) >= .75 && containsCodeRegion(part.rect(), old.rect(), 8)))
                throw new IllegalArgumentException("第 " + page.page() + " 页有旧版公式不在已核对的代码范围内");
            addPublishedFormulaExclusion(published, oldPage, page, blocks, old, "旧版公式标记已核对为代码");
        }
    }

    private static List<DocumentIngestionService.Page> applyRepairedCodeLinks(List<DocumentIngestionService.Page> pages,
            Map<String, List<CodeRegionLink>> links) {
        var presentation = new LinkedHashMap<BlockRecognitionRef, DocumentIngestionService.Presentation>();
        var pageByNumber = pages.stream().collect(Collectors.toMap(DocumentIngestionService.Page::page, page -> page));
        for (var group : links.values()) {
            if (group.size() == 1) continue;
            var parts = group.stream().sorted(java.util.Comparator.comparingInt(part -> part.page().page())).toList();
            if (parts.size() > 4) throw new IllegalArgumentException("一个代码分组最多跨四个相邻原文页");
            for (int i = 1; i < parts.size(); i++) {
                var before = parts.get(i - 1);
                var after = parts.get(i);
                var first = before.block().rect();
                var next = after.block().rect();
                double overlap = Math.min(first[2], next[2]) - Math.max(first[0], next[0]);
                if (after.page().page() != before.page().page() + 1 || !after.language().equals(before.language())
                        || !after.page().coordinateUnit().equals(before.page().coordinateUnit())
                        || Math.abs(after.page().width() - before.page().width()) > .5
                        || Math.abs(after.page().height() - before.page().height()) > .5
                        || first[3] < before.page().height() * .70 || next[1] > after.page().height() * .30
                        || overlap < .65 * Math.min(first[2] - first[0], next[2] - next[0])
                        || interveningCodeRegionContent(pageByNumber.get(before.page().page()), before.block(),
                                pageByNumber.get(after.page().page()))
                        || interveningCodeRegionContent(pageByNumber.get(after.page().page()), after.block(), null))
                    throw new IllegalArgumentException("跨页代码必须位于相邻原文页的连续区域");
            }
            var linked = new DocumentIngestionService.Presentation("code-continuation-" + UUID.randomUUID(),
                    "block", null, null, null, null);
            for (var part : parts) presentation.put(new BlockRecognitionRef(part.page().page(), part.block().id()), linked);
        }
        if (presentation.isEmpty()) return List.copyOf(pages);
        return pages.stream().map(page -> {
            var blocks = page.blocks().stream().map(block -> {
                var group = presentation.get(new BlockRecognitionRef(page.page(), block.id()));
                if (group == null) return block;
                return new DocumentIngestionService.Block(block.id(), block.type(), block.rawText(), block.cleanText(),
                        block.page(), block.rect(), block.width(), block.height(), block.confidence(), block.quality(), block.indexed(),
                        block.start(), block.end(), block.level(), block.src(), block.latex(), block.latexStatus(), block.latexMessage(),
                        block.markdown(), block.markdownStart(), block.markdownEnd(), group);
            }).toList();
            return new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                    page.method(), blocks, page.label());
        }).toList();
    }

    private static boolean interveningCodeRegionContent(DocumentIngestionService.Page page,
            DocumentIngestionService.Block part, DocumentIngestionService.Page followingPage) {
        return page.blocks().stream().anyMatch(block -> block != part && block.indexed()
                && !"page_furniture".equals(block.quality()) && hasExactRecognitionArea(page, block.rect())
                && (followingPage == null ? block.rect()[3] <= part.rect()[1] + 2
                        : block.rect()[1] >= part.rect()[3] - 2 && !recurringCodePageFooter(page, followingPage, block)));
    }

    private record PublishedFormulaVersions(DocumentIngestionService.Extraction published,
                                            DocumentIngestionService.Extraction candidate) { }

    private PublishedFormulaVersions publishedFormulaVersions(FileInfo info, String sourceRevision, String artifactRevision,
                                                               String publishedArtifactRevision) {
        if (!StringUtils.hasText(sourceRevision) || !StringUtils.hasText(artifactRevision)
                || !StringUtils.hasText(publishedArtifactRevision))
            throw new IllegalArgumentException("请先加载并核对已发布版和待发布版");
        var candidate = selectMarkdown(info, "latest").candidate();
        var published = currentExtraction(info).orElse(null);
        if (candidate == null || published == null || !sourceRevision.equals(candidate.sourceSha256())
                || !sourceRevision.equals(published.sourceSha256()) || !artifactRevision.equals(markdownRevision(candidate))
                || !publishedArtifactRevision.equals(markdownRevision(published)))
            throw new BlockRecognitionRevisionChanged();
        return new PublishedFormulaVersions(published, candidate);
    }

    private static FormulaRetention requirePublishedFormula(List<FormulaRetention> plans, BlockRecognitionRef ref) {
        var matches = plans.stream().filter(plan -> plan.old().page() == ref.page() && ref.blockId().equals(plan.old().id()))
                .limit(2).toList();
        if (matches.size() != 1) throw new BlockRecognitionRevisionChanged();
        return matches.getFirst();
    }

    /** Record the review decision in the pending scan and pin it to one published source block. */
    public Map<String, Object> resolvePublishedFormula(Long id, PublishedFormulaResolution request) {
        var ref = request == null ? null : new BlockRecognitionRef(request.page(), request.blockId());
        if (!validBlockRecognitionRef(ref)) throw new IllegalArgumentException("公式位置无效，请刷新清洗结果");
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请等待当前任务完成");
        try {
            FileInfo info = require(id);
            var versions = publishedFormulaVersions(info, request.sourceRevision(), request.artifactRevision(),
                    request.publishedArtifactRevision());
            var published = versions.published();
            var candidate = versions.candidate();
            var plans = unpreservedFormulas(published, candidate);
            var plan = requirePublishedFormula(plans, ref);
            if ("content".equals(request.choice()))
                return confirmCoveringFormulaContent(info, versions, plans, plan);
            var location = reviewCropLocation(published, ref);
            if ("exclude".equals(request.choice()))
                return excludePublishedFormula(info, versions, plans, plan, location.page());
            if ("code-region".equals(request.choice()))
                return resolvePublishedCodeRegion(info, versions, plans, plan, location.page(), request);
            String choice = String.valueOf(request.choice());
            String contentType = switch (choice) {
                case "code" -> "code";
                case "recognized" -> java.util.Objects.toString(request.contentType(), "formula");
                default -> "formula";
            };
            String content = switch (choice) {
                case "published", "candidate" -> formulaChoiceLatex(plan, choice);
                case "recognized", "code" -> {
                    if (!plan.canRecognize()) throw new IllegalArgumentException("无法核验原文区域，请刷新清洗结果");
                    String recognized = "formula".equals(contentType) && request.content() == null
                            ? request.latex() : request.content();
                    if (!StringUtils.hasText(recognized)) throw new IllegalArgumentException("请填写要确认的识别结果");
                    yield switch (contentType) {
                        case "formula" -> DocumentBlockRecognition.inheritEquationTag(recognized, formulaEvidence(plan.old()));
                        case "markdown", "code" -> recognized;
                        default -> throw new IllegalArgumentException("请选择公式、正文与公式或代码");
                    };
                }
                default -> throw new IllegalArgumentException("请选择要采用的公式版本或确认识别结果");
            };
            var confirmed = DocumentBlockReview.confirm(plan.old(), contentType, content, request.language(), null);
            var replacement = plan.canUseCandidate() || plan.canUsePublished() || plan.canRetain() ? plan.replacement() : null;
            var evidence = publishedCropSource(info, published, location);
            if (!hasExactRecognitionArea(location.page(), evidence.rect()))
                throw new IllegalArgumentException("请先在原文框选并保存这条公式的截图范围");
            var review = publishedDecisionProof(published, location, evidence);
            var pages = candidate.pages().stream().map(page -> page.page() == ref.page()
                    ? applyPublishedFormulaDecision(page, evidence, replacement, confirmed, review)
                    : page).toList();
            var result = DocumentMarkdownWriter.render(withStructuredPages(candidate, pages));
            var remaining = unpreservedFormulas(published, result);
            savePublishedFormulaDecisions(info, result, remaining, plans, List.of(plan));
            return Map.of("artifactRevision", markdownRevision(result), "remaining", remaining.size());
        } finally { lock.unlock(); }
    }

    private static String formulaChoiceLatex(FormulaRetention plan, String choice) {
        return switch (choice) {
            case "published" -> {
                if (!plan.canUsePublished()) throw new IllegalArgumentException("此已发布公式不能直接采用，请对照原文重新识别");
                yield formulaEvidence(plan.old());
            }
            case "candidate" -> {
                if (!plan.canUseCandidate()) throw new IllegalArgumentException("新版没有可单独对应的公式，请对照原文重新识别");
                yield plan.candidateResolutionLatex();
            }
            default -> throw new IllegalArgumentException("请选择已发布公式或当前公式");
        };
    }

    public record SelectedFormulaDecision(String sourceRevision, String artifactRevision, String publishedArtifactRevision,
                                          String choice, List<BlockRecognitionRef> blocks) { }

    public Map<String,Object> resolveSelectedFormulas(Long id, SelectedFormulaDecision request) {
        if (request == null || !Set.of("published", "candidate").contains(String.valueOf(request.choice())))
            throw new IllegalArgumentException("请选择已发布公式或当前公式");
        if (request.blocks() == null || request.blocks().isEmpty() || request.blocks().stream().anyMatch(ref -> !validBlockRecognitionRef(ref)))
            throw new IllegalArgumentException("请先筛选要处理的公式");
        var requested = Set.copyOf(request.blocks());
        if (requested.size() != request.blocks().size()) throw new IllegalArgumentException("选择的公式重复，请刷新后重试");
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请等待当前任务完成");
        try {
            var info = require(id);
            var versions = publishedFormulaVersions(info, request.sourceRevision(), request.artifactRevision(), request.publishedArtifactRevision());
            var published = versions.published();
            var candidate = versions.candidate();
            var plans = unpreservedFormulas(published, candidate);
            var selected = plans.stream().filter(plan -> requested.contains(plan.ref())).toList();
            if (selected.size() != requested.size() || selected.stream().map(FormulaRetention::ref).distinct().count() != requested.size())
                throw new BlockRecognitionRevisionChanged();
            var byPage = selected.stream().collect(Collectors.groupingBy(plan -> plan.old().page()));
            var pages = candidate.pages().stream().map(page -> {
                var choices = byPage.get(page.page());
                if (choices == null) return page;
                var blocks = new ArrayList<>(page.blocks());
                var ids = blocks.stream().map(DocumentIngestionService.Block::id).collect(Collectors.toSet());
                for (var plan : choices) {
                    var location = reviewCropLocation(published, plan.ref());
                    var evidence = publishedCropSource(info, published, location);
                    var confirmed = DocumentBlockReview.confirm(plan.old(), "formula", formulaChoiceLatex(plan, request.choice()), null, null);
                    if (plan.replacement() != null && !blocks.contains(plan.replacement()))
                        throw new IllegalArgumentException("所选公式指向同一处清洗结果，请逐项核对");
                    insertResolvedBlock(page, blocks, ids, evidence, plan.replacement(), confirmed.type(), confirmed.cleanText(),
                            confirmed.latex(), confirmed.markdown(), publishedDecisionProof(published, location, evidence));
                }
                return new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                        page.method(), List.copyOf(blocks), page.label());
            }).toList();
            var result = DocumentMarkdownWriter.render(withStructuredPages(candidate, pages));
            var remaining = unpreservedFormulas(published, result);
            var expected = plans.stream().filter(plan -> !requested.contains(plan.ref()))
                    .collect(Collectors.groupingBy(FormulaRetention::ref, Collectors.counting()));
            var actual = remaining.stream().collect(Collectors.groupingBy(FormulaRetention::ref, Collectors.counting()));
            if (!actual.equals(expected))
                throw new IllegalArgumentException("这些公式的处理结果相互影响，请调整筛选范围或逐项核对");
            savePublishedFormulaDecisions(info, result, remaining, plans, selected);
            return Map.of("artifactRevision", markdownRevision(result), "resolved", selected.size(), "remaining", remaining.size());
        } finally { lock.unlock(); }
    }

    private Map<String, Object> resolvePublishedCodeRegion(FileInfo info, PublishedFormulaVersions versions,
            List<FormulaRetention> plans, FormulaRetention selected, DocumentIngestionService.Page oldPage,
            PublishedFormulaResolution request) {
        if (!"code".equals(request.contentType()) || !StringUtils.hasText(request.content()))
            throw new IllegalArgumentException("请填写对照原文后的代码");
        var targetRef = new BlockRecognitionRef(request.page(), request.candidateBlockId());
        if (!validBlockRecognitionRef(targetRef))
            throw new IllegalArgumentException("请选择包含代码的待发布正文块");
        var candidate = versions.candidate();
        var target = reviewCropLocation(candidate, targetRef);
        var page = target.page();
        var paragraph = target.block();
        String text = paragraph.cleanText();
        String originalMarkdown = paragraph.markdown();
        boolean literalMarkup = DocumentMarkdownWriter.literalText(text).equals(originalMarkdown);
        if (!paragraph.indexed() || !Set.of("para", "paragraph", "text").contains(String.valueOf(paragraph.type()))
                || paragraph.presentation() != null || !StringUtils.hasText(text)
                || !literalMarkup && !DocumentMarkdownWriter.inlineText(text).equals(originalMarkdown))
            throw new IllegalArgumentException("只能整段替换或拆分普通正文块");

        var group = new ArrayList<FormulaRetention>();
        group.add(selected);
        var ids = new LinkedHashSet<String>();
        ids.add(request.blockId());
        if (request.relatedPublishedBlockIds() != null) {
            for (String id : request.relatedPublishedBlockIds()) {
                var related = new BlockRecognitionRef(request.page(), id);
                if (!validBlockRecognitionRef(related) || !ids.add(id))
                    throw new IllegalArgumentException("旧版公式标记位置无效或重复");
                group.add(requirePublishedFormula(plans, related));
            }
        }

        double[] original = exactRecognitionArea(page, paragraph.rect());
        double[] codeArea = exactRecognitionArea(page, request.codeRect());
        if (!hasPhysicalFormulaCoordinates(page))
            throw new IllegalArgumentException("原文页缺少可核验的区域坐标");
        double scale = "px".equals(page.coordinateUnit()) ? 96.0 / 72 : 1;
        double tolerance = 8 * scale;
        if (!containsCodeRegion(original, codeArea, tolerance) || regionCoverage(codeArea, original) < .8
                || group.stream().anyMatch(plan -> !plan.canExclude()
                || !alignedPublishedFormula(versions.published(), candidate, oldPage, page, plan.old())
                || !containsCodeRegion(codeArea, plan.old().rect(), 2 * scale)
                || regionCoverage(plan.old().rect(), codeArea) < .8))
            throw new IllegalArgumentException("代码区域与所选正文或旧版公式标记不一致");
        var code = DocumentBlockReview.confirm(paragraph, "code", request.content(), request.language(), null);
        var blocks = new ArrayList<>(page.blocks());
        int index = blocks.indexOf(paragraph);
        if (request.remainderOffset() == null) {
            if (request.remainderRect() != null || !containsCodeRegion(codeArea, original, tolerance)
                    || !isPlainCodeRegionMarkdown(originalMarkdown))
                throw new IllegalArgumentException("代码仅覆盖正文的一部分，请指定剩余正文起点");
            blocks.set(index, publishedCodeRegionBlock(code, paragraph.id(), codeArea, code.cleanText(), code.markdown()));
        } else {
            int offset = request.remainderOffset();
            if (offset < 1 || offset >= text.length() || text.charAt(offset - 1) != '\n'
                    || !StringUtils.hasText(text.substring(0, offset)) || !StringUtils.hasText(text.substring(offset)))
                throw new IllegalArgumentException("剩余正文起点必须在现有文字的换行处");
            double[] remainder = request.remainderRect() == null
                    ? new double[]{original[0], codeArea[3], original[2], original[3]} : request.remainderRect();
            exactRecognitionArea(page, remainder);
            if (Math.abs(codeArea[1] - original[1]) > 24 * scale || !containsCodeRegion(original, remainder, tolerance)
                    || remainder[1] < codeArea[3] || remainder[0] - original[0] > tolerance
                    || original[2] - remainder[2] > tolerance || original[3] - remainder[3] > tolerance)
                throw new IllegalArgumentException("剩余正文必须保留在代码区域下方的原文位置");
            String remainingText = text.substring(offset);
            String remainingMarkdown = literalMarkup ? DocumentMarkdownWriter.literalText(remainingText)
                    : DocumentMarkdownWriter.inlineText(remainingText);
            String prefix = text.substring(0, offset);
            String prefixMarkdown = literalMarkup ? DocumentMarkdownWriter.literalText(prefix)
                    : DocumentMarkdownWriter.inlineText(prefix);
            if (!originalMarkdown.endsWith(remainingMarkdown) || !isPlainCodeRegionMarkdown(prefixMarkdown)
                    || !originalMarkdown.substring(0, originalMarkdown.length() - remainingMarkdown.length()).stripTrailing()
                    .equals(prefixMarkdown.stripTrailing()))
                throw new IllegalArgumentException("代码区域包含其他 Markdown 结构，无法安全拆分");
            blocks.set(index, publishedCodeRegionBlock(paragraph, paragraph.id(), remainder, remainingText, remainingMarkdown));
            blocks.add(index, publishedCodeRegionBlock(code, "reviewed-code-" + UUID.randomUUID(), codeArea, code.cleanText(), code.markdown()));
        }
        addPublishedFormulaExclusions(versions.published(), oldPage, page, blocks, group, "旧版公式标记已核对为代码");
        var updatedPage = new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                page.method(), List.copyOf(blocks), page.label());
        var pages = candidate.pages().stream().map(item -> item == page ? updatedPage : item).toList();
        var result = DocumentMarkdownWriter.render(withStructuredPages(candidate, pages));
        var remaining = unpreservedFormulas(versions.published(), result);
        savePublishedFormulaDecisions(info, result, remaining, plans, group);
        return Map.of("artifactRevision", markdownRevision(result), "remaining", remaining.size(), "resolved", group.size());
    }

    private static boolean containsCodeRegion(double[] outer, double[] inner, double tolerance) {
        return outer[0] - tolerance <= inner[0] && outer[1] - tolerance <= inner[1]
                && outer[2] + tolerance >= inner[2] && outer[3] + tolerance >= inner[3];
    }

    private static boolean isPlainCodeRegionMarkdown(String markdown) {
        if (DocumentBlockReview.hasInlineMath(markdown)) return false;
        var parsed = org.commonmark.parser.Parser.builder().build().parse(markdown);
        for (var block = parsed.getFirstChild(); block != null; block = block.getNext()) {
            if (!(block instanceof org.commonmark.node.Paragraph)) return false;
            for (var child = block.getFirstChild(); child != null; child = child.getNext()) {
                if (!(child instanceof org.commonmark.node.Text || child instanceof org.commonmark.node.SoftLineBreak
                        || child instanceof org.commonmark.node.HardLineBreak)) return false;
            }
        }
        return true;
    }

    private static DocumentIngestionService.Block publishedCodeRegionBlock(DocumentIngestionService.Block block,
            String id, double[] area, String text, String markdown) {
        return new DocumentIngestionService.Block(id, block.type(), text, text, block.page(), area.clone(),
                block.width(), block.height(), block.confidence(), block.quality(), true, -1, -1, block.level(),
                block.src(), null, null, block.latexMessage(), markdown, -1, -1, block.presentation());
    }

    /** Connect adjacent, verified source fragments without combining their physical page coordinates. */
    public Map<String, Object> linkCodeContinuation(Long id, CodeContinuation request) {
        var primaryRef = request == null ? null : new BlockRecognitionRef(request.page(), request.blockId());
        var continuationRef = request == null ? null : new BlockRecognitionRef(request.continuationPage(), request.continuationBlockId());
        if (!validBlockRecognitionRef(primaryRef) || !validBlockRecognitionRef(continuationRef)
                || continuationRef.page() != primaryRef.page() + 1)
            throw new IllegalArgumentException("请选择相邻原文页中的代码和续行");
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请等待当前任务完成");
        try {
            FileInfo info = require(id);
            var versions = publishedFormulaVersions(info, request.sourceRevision(), request.artifactRevision(),
                    request.publishedArtifactRevision());
            var candidate = versions.candidate();
            var primary = reviewCropLocation(candidate, primaryRef);
            var continuation = reviewCropLocation(candidate, continuationRef);
            String language = codeContinuationLanguage(primary.block());
            validateCodeContinuation(primary, continuation);
            if (!StringUtils.hasText(request.content())) throw new IllegalArgumentException("请填写对照原文后的代码续行");
            var verified = DocumentBlockReview.confirm(continuation.block(), "code", request.content(), language, null);
            var groupId = "code-continuation-" + UUID.randomUUID();
            var group = new DocumentIngestionService.Presentation(groupId, "block", null, null, null, null);
            var continuationPage = reviewedContinuationPage(continuation, verified, group, request);
            var pages = candidate.pages().stream().map(page -> {
                if (page == primary.page())
                    return replaceCodeContinuationPart(page, primary.block(), primary.block(), group);
                if (page == continuation.page())
                    return continuationPage;
                return page;
            }).toList();
            var result = DocumentMarkdownWriter.render(withStructuredPages(candidate, pages));
            var plans = unpreservedFormulas(versions.published(), candidate);
            var remaining = unpreservedFormulas(versions.published(), result);
            if (remaining.size() != plans.size())
                throw new IllegalStateException("跨页接续改变了其他公式核对结果，原有清洗结果已保留");
            savePublishedFormulaDecisions(info, result, remaining, plans, List.of());
            return Map.of("artifactRevision", markdownRevision(result), "groupId", groupId, "remaining", remaining.size());
        } finally { lock.unlock(); }
    }

    private static String codeContinuationLanguage(DocumentIngestionService.Block block) {
        if (!block.indexed() || !"code".equals(block.type()) || block.presentation() != null
                || !StringUtils.hasText(block.cleanText()) || !StringUtils.hasText(block.markdown()))
            throw new IllegalArgumentException("所选首段不是独立的已核对代码");
        var parsed = org.commonmark.parser.Parser.builder().build().parse(block.markdown()).getFirstChild();
        if (!(parsed instanceof org.commonmark.node.FencedCodeBlock fence) || fence.getNext() != null
                || !block.markdown().equals(DocumentMarkdownWriter.fenced(block.cleanText(), fence.getInfo())))
            throw new IllegalArgumentException("无法核验首段代码格式");
        return fence.getInfo();
    }

    private static void validateCodeContinuation(ReviewCropLocation primary, ReviewCropLocation continuation) {
        var page = primary.page();
        var nextPage = continuation.page();
        var target = continuation.block();
        var text = target.cleanText();
        var markdown = target.markdown();
        if (!target.indexed() || !Set.of("para", "paragraph", "text").contains(String.valueOf(target.type()))
                || target.presentation() != null || !StringUtils.hasText(text)
                || !(DocumentMarkdownWriter.inlineText(text).equals(markdown)
                    || DocumentMarkdownWriter.literalText(text).equals(markdown))
                || !isPlainCodeRegionMarkdown(markdown))
            throw new IllegalArgumentException("只有下一页开头的独立正文块可以接为代码");
        double[] first = exactRecognitionArea(page, primary.block().rect());
        double[] next = exactRecognitionArea(nextPage, target.rect());
        double overlap = Math.min(first[2], next[2]) - Math.max(first[0], next[0]);
        if (!hasPhysicalFormulaCoordinates(page) || !page.coordinateUnit().equals(nextPage.coordinateUnit())
                || Math.abs(page.width() - nextPage.width()) > .5 || Math.abs(page.height() - nextPage.height()) > .5
                || first[3] < page.height() * .75 || next[1] > nextPage.height() * .25
                || overlap < .75 * Math.min(first[2] - first[0], next[2] - next[0])
                || nextPage.blocks().stream().filter(DocumentIngestionService.Block::indexed).findFirst().orElse(null) != target
                || page.blocks().stream().anyMatch(block -> block != primary.block() && block.indexed()
                    && hasExactRecognitionArea(page, block.rect()) && block.rect()[1] >= first[3]
                    && !recurringCodePageFooter(page, nextPage, block)))
            throw new IllegalArgumentException("代码与续行不在相邻页的连续原文位置");
    }

    private static boolean recurringCodePageFooter(DocumentIngestionService.Page page,
            DocumentIngestionService.Page nextPage, DocumentIngestionService.Block block) {
        if (!"para".equals(block.type()) || block.rect()[1] < page.height() * .95) return false;
        String label = block.cleanText().strip();
        if (label.isEmpty() || label.length() > 40 || label.indexOf('\n') >= 0) return false;
        String nextNumber = label.matches("[0-9]{1,6}") ? Integer.toString(Integer.parseInt(label) + 1) : null;
        return nextPage.blocks().stream().filter(other -> "para".equals(other.type())
                && (other.indexed() || "page_furniture".equals(other.quality()))
                && hasExactRecognitionArea(nextPage, other.rect()) && other.rect()[1] >= nextPage.height() * .95
                && (regionCoverage(block.rect(), other.rect()) >= .75 || regionCoverage(other.rect(), block.rect()) >= .75))
                .map(other -> other.cleanText().strip()).anyMatch(text -> label.equals(text) || text.equals(nextNumber));
    }

    private static DocumentIngestionService.Page reviewedContinuationPage(ReviewCropLocation continuation,
            DocumentIngestionService.Block verified, DocumentIngestionService.Presentation group, CodeContinuation request) {
        var page = continuation.page();
        var block = continuation.block();
        if (request.remainderOffset() == null) {
            if (request.continuationRect() != null || request.remainderRect() != null)
                throw new IllegalArgumentException("请选择剩余正文起点");
            return replaceCodeContinuationPart(page, block, verified, group);
        }
        String text = block.cleanText();
        int split = request.remainderOffset();
        if (split < 1 || split >= text.length() || text.charAt(split - 1) != '\n'
                || !StringUtils.hasText(text.substring(0, split)) || !StringUtils.hasText(text.substring(split)))
            throw new IllegalArgumentException("剩余正文起点必须在现有文字的换行处");
        double[] code = exactRecognitionArea(page, request.continuationRect());
        double[] remainder = exactRecognitionArea(page, request.remainderRect());
        double[] original = exactRecognitionArea(page, block.rect());
        double tolerance = "px".equals(page.coordinateUnit()) ? 32.0 / 3 : 8;
        if (!containsCodeRegion(original, code, tolerance) || !containsCodeRegion(original, remainder, tolerance)
                || Math.abs(code[1] - original[1]) > tolerance || remainder[1] < code[3]
                || Math.abs(remainder[0] - original[0]) > tolerance || Math.abs(remainder[2] - original[2]) > tolerance
                || Math.abs(remainder[3] - original[3]) > tolerance)
            throw new IllegalArgumentException("请选择续行的实际范围，并保留其下方的正文");
        String remainingText = text.substring(split);
        boolean literal = DocumentMarkdownWriter.literalText(text).equals(block.markdown());
        String remainingMarkup = literal ? DocumentMarkdownWriter.literalText(remainingText) : DocumentMarkdownWriter.inlineText(remainingText);
        String precedingText = text.substring(0, split);
        String precedingMarkup = literal ? DocumentMarkdownWriter.literalText(precedingText) : DocumentMarkdownWriter.inlineText(precedingText);
        if (!block.markdown().endsWith(remainingMarkup)
                || !block.markdown().substring(0, block.markdown().length() - remainingMarkup.length()).stripTrailing()
                        .equals(precedingMarkup.stripTrailing()))
            throw new IllegalArgumentException("续行与剩余正文的 Markdown 边界无法核验");
        var part = publishedCodeRegionBlock(verified, block.id(), code, verified.cleanText(), verified.markdown());
        var updated = replaceCodeContinuationPart(page, block, part, group);
        var blocks = new ArrayList<>(updated.blocks());
        String remainingId = "code-remainder-" + UUID.randomUUID();
        blocks.add(page.blocks().indexOf(block) + 1,
                publishedCodeRegionBlock(block, remainingId, remainder, remainingText, remainingMarkup));
        return new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                page.method(), List.copyOf(blocks), page.label());
    }

    private static DocumentIngestionService.Page replaceCodeContinuationPart(DocumentIngestionService.Page page,
            DocumentIngestionService.Block previous, DocumentIngestionService.Block part, DocumentIngestionService.Presentation group) {
        var linked = new DocumentIngestionService.Block(part.id(), part.type(), part.rawText(), part.cleanText(), part.page(),
                part.rect(), part.width(), part.height(), part.confidence(), part.quality(), part.indexed(),
                part.start(), part.end(), part.level(), part.src(), part.latex(), part.latexStatus(), part.latexMessage(),
                part.markdown(), part.markdownStart(), part.markdownEnd(), group);
        var blocks = page.blocks().stream().map(block -> block == previous ? linked : block).toList();
        return new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                page.method(), blocks, page.label());
    }

    /** Recognize the selected published crop, leaving both saved versions untouched until confirmation. */
    public DocumentBlockRecognition.Preview recognizePublishedFormula(Long id, PublishedFormulaRecognition request) {
        var ref = request == null ? null : new BlockRecognitionRef(request.page(), request.blockId());
        if (!validBlockRecognitionRef(ref)) throw new IllegalArgumentException("公式位置无效，请刷新清洗结果");
        String method = DocumentBlockRecognition.validateMethod(request.method());
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请稍后重新识别");
        byte[] png;
        String fingerprint;
        DocumentIngestionService.Block old;
        try {
            FileInfo info = require(id);
            var versions = publishedFormulaVersions(info, request.sourceRevision(), request.artifactRevision(),
                    request.publishedArtifactRevision());
            var published = versions.published();
            var plan = requirePublishedFormula(unpreservedFormulas(published, versions.candidate()), ref);
            if (!plan.canRecognize()) throw new IllegalArgumentException("无法核验原文区域，请刷新清洗结果");
            var location = reviewCropLocation(published, ref);
            old = location.block();
            Path source = storageDir().resolve(info.getStoreName());
            var crop = reviewBlockCrop(info, source, published, "published", location, true);
            if (crop.possibleClipping()) throw new IllegalArgumentException("裁图可能不全，请打开原文核对");
            png = crop.png();
            fingerprint = blockRecognitionFingerprint(location.page(), old, crop.manual() ? crop.rect() : null);
        } finally { lock.unlock(); }
        var preview = blockRecognition.recognizeSingleCrop(png, old, method);
        if (!lock.tryLock()) throw new BlockRecognitionRevisionChanged();
        try {
            FileInfo info = require(id);
            var published = publishedFormulaVersions(info, request.sourceRevision(), request.artifactRevision(),
                    request.publishedArtifactRevision()).published();
            var location = reviewCropLocation(published, ref);
            double[] manual = manualFormulaArea(id, storageDir().resolve(info.getStoreName()), published, "published",
                    location.page(), location.block());
            if (!fingerprint.equals(blockRecognitionFingerprint(location.page(), location.block(), manual)))
                throw new BlockRecognitionRevisionChanged();
        } finally { lock.unlock(); }
        return "formula".equals(preview.contentType()) ? new DocumentBlockRecognition.Preview(
                DocumentBlockRecognition.inheritEquationTag(preview.content(), formulaEvidence(old)), "formula", preview.method()) : preview;
    }

    private Map<String, Object> retainPublishedFormulas(Long id, String sourceRevision, String artifactRevision,
                                                         String publishedArtifactRevision, FormulaBlockKey selected,
                                                         boolean keepBoth) {
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请等待当前任务完成");
        try {
            FileInfo info = require(id);
            var versions = publishedFormulaVersions(info, sourceRevision, artifactRevision, publishedArtifactRevision);
            var candidate = versions.candidate();
            var published = versions.published();

            var plans = unpreservedFormulas(published, candidate);
            var selectedPlans = plans.stream().filter(plan -> selected == null ? plan.canBulkRetain()
                    : plan.old().page() == selected.page() && selected.blockId().equals(plan.old().id())).toList();
            if (selected != null) {
                if (selectedPlans.size() != 1) throw new BlockRecognitionRevisionChanged();
                var plan = selectedPlans.getFirst();
                if (keepBoth && !plan.canRetainAlongside())
                    throw new IllegalArgumentException("该公式不适用并列保留，请刷新并查看处理方式");
                if (!keepBoth && !plan.canRetain()) throw new IllegalArgumentException(plan.reason());
            }
            if (selectedPlans.isEmpty()) return Map.of("artifactRevision", artifactRevision, "retained", 0, "remaining", plans.size());

            var byPage = selectedPlans.stream().collect(Collectors.groupingBy(plan -> plan.old().page()));
            var pages = candidate.pages().stream().map(page -> applyFormulaRetentions(info, published, page, byPage.get(page.page()), keepBoth)).toList();
            var result = DocumentMarkdownWriter.render(withStructuredPages(candidate, pages));
            var remaining = unpreservedFormulas(published, result);
            savePublishedFormulaDecisions(info, result, remaining, plans, selectedPlans);

            var response = new LinkedHashMap<String, Object>();
            response.put("artifactRevision", markdownRevision(result));
            response.put("retained", selectedPlans.size());
            response.put("remaining", remaining.size());
            if (selected != null) {
                response.put("page", selected.page());
                response.put("blockId", selected.blockId());
            }
            return response;
        } finally { lock.unlock(); }
    }

    private void savePublishedFormulaDecisions(FileInfo info, DocumentIngestionService.Extraction result,
                                                List<FormulaRetention> remaining, List<FormulaRetention> prior,
                                                List<FormulaRetention> selected) {
        validatePublishedFormulaDecisions(remaining, prior, selected);
        Path path = storageDir().resolve(info.getStoreName());
        try { extractionStore.savePendingScan(info.getId(), path, result); }
        catch (IOException failed) { throw new IllegalStateException("公式核对结果无法保存，请重试", failed); }
    }

    private static void validatePublishedFormulaDecisions(List<FormulaRetention> remaining, List<FormulaRetention> prior,
            List<FormulaRetention> selected) {
        var expectedPending = prior.stream().filter(plan -> !selected.contains(plan)).map(FormulaRetention::old)
                .collect(Collectors.toSet());
        if (remaining.stream().anyMatch(plan -> !expectedPending.contains(plan.old())))
            throw new IllegalStateException("公式未能安全保存，原有清洗结果已保留，请尝试并列保留");
    }

    private Map<String, Object> confirmCoveringFormulaContent(FileInfo info, PublishedFormulaVersions versions,
            List<FormulaRetention> plans, FormulaRetention selected) {
        var covering = selected.coveringContent();
        if (covering == null) throw new IllegalArgumentException("当前代码块无法核验原公式，请刷新清洗结果");
        var group = publishedFormulaGroup(plans, selected);
        var candidate = versions.candidate();
        var pages = candidate.pages().stream().map(page -> {
            if (page.page() != selected.old().page()) return page;
            var blocks = page.blocks().stream().map(block -> block == covering.block()
                    ? recordCodeFormulaReview(block, covering.proof()) : block).toList();
            return new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                    page.method(), blocks, page.label());
        }).toList();
        return savePublishedFormulaMetadata(info, versions, plans, group, pages);
    }

    private Map<String, Object> excludePublishedFormula(FileInfo info, PublishedFormulaVersions versions,
            List<FormulaRetention> plans, FormulaRetention selected, DocumentIngestionService.Page oldPage) {
        var group = publishedFormulaGroup(plans, selected);
        if (group.stream().anyMatch(plan -> !plan.canExclude()))
            throw new IllegalArgumentException("无法核验要排除的旧版公式，请刷新清洗结果");
        var pages = versions.candidate().pages().stream().map(page -> {
            if (page.page() != oldPage.page()) return page;
            var blocks = new ArrayList<>(page.blocks());
            addPublishedFormulaExclusions(versions.published(), oldPage, page, blocks, group, "已排除旧版公式标记");
            return new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                    page.method(), List.copyOf(blocks), page.label());
        }).toList();
        return savePublishedFormulaMetadata(info, versions, plans, group, pages);
    }

    private static void addPublishedFormulaExclusions(DocumentIngestionService.Extraction published,
            DocumentIngestionService.Page oldPage, DocumentIngestionService.Page page,
            List<DocumentIngestionService.Block> blocks, List<FormulaRetention> group, String message) {
        for (var plan : group) addPublishedFormulaExclusion(published, oldPage, page, blocks, plan.old(), message);
    }

    private static void addPublishedFormulaExclusion(DocumentIngestionService.Extraction published,
            DocumentIngestionService.Page oldPage, DocumentIngestionService.Page page,
            List<DocumentIngestionService.Block> blocks, DocumentIngestionService.Block old, String message) {
        String id = publishedFormulaExclusionId(published, oldPage, old);
        if (blocks.stream().anyMatch(block -> id.equals(block.id()))) throw new BlockRecognitionRevisionChanged();
        blocks.add(new DocumentIngestionService.Block(id, DocumentBlockReview.PUBLISHED_FORMULA_EXCLUSION,
                "", "", page.page(), old.rect().clone(), page.width(), page.height(), null,
                DocumentBlockReview.EXCLUDED, false, -1, -1, 0, null, null, null, message, "", -1, -1));
    }

    private static List<FormulaRetention> publishedFormulaGroup(List<FormulaRetention> plans, FormulaRetention selected) {
        var covering = selected.coveringContent();
        if (covering == null) return List.of(selected);
        return plans.stream().filter(item -> item.coveringContent() != null
                && covering.groupKey().equals(item.coveringContent().groupKey())).toList();
    }

    private Map<String, Object> savePublishedFormulaMetadata(FileInfo info, PublishedFormulaVersions versions,
            List<FormulaRetention> plans, List<FormulaRetention> group, List<DocumentIngestionService.Page> pages) {
        // Formula decisions stored as metadata do not rewrite existing text, Markdown, or offsets.
        var candidate = versions.candidate();
        var result = new DocumentIngestionService.Extraction(candidate.status(), candidate.text(), candidate.chars(),
                candidate.error(), candidate.sourceSha256(), candidate.pipelineVersion(), pages, candidate.report(),
                candidate.markdown(), candidate.format());
        var remaining = unpreservedFormulas(versions.published(), result);
        savePublishedFormulaDecisions(info, result, remaining, plans, group);
        return Map.of("artifactRevision", markdownRevision(result), "remaining", remaining.size(), "resolved", group.size());
    }

    private static DocumentIngestionService.Block recordCodeFormulaReview(DocumentIngestionService.Block code, String proof) {
        String message = code.latexMessage();
        String updated = StringUtils.hasText(message) ? message + "\n" + proof : proof;
        return new DocumentIngestionService.Block(code.id(), code.type(), code.rawText(), code.cleanText(), code.page(),
                code.rect(), code.width(), code.height(), code.confidence(), code.quality(), code.indexed(), code.start(),
                code.end(), code.level(), code.src(), code.latex(), code.latexStatus(), updated, code.markdown(),
                code.markdownStart(), code.markdownEnd(), code.presentation());
    }

    private record CoveringFormulaContent(DocumentIngestionService.Block block, String text, String groupKey) {
        String proof() { return EMBEDDED_FORMULA_REVIEW + groupKey; }
    }

    private record FormulaRetention(DocumentIngestionService.Block old, DocumentIngestionService.Block replacement,
                                    String reason, boolean canBulkRetain, boolean sourceAligned, int overlappingFormulaCount,
                                    boolean canRecognize, boolean canUsePublished, String candidateResolutionLatex,
                                    CoveringFormulaContent coveringContent, boolean canExclude, String candidateLiteralText) {
        BlockRecognitionRef ref() { return new BlockRecognitionRef(old.page(), old.id()); }
        boolean canRetain() { return reason == null; }
        boolean canRetainAlongside() { return !canRetain() && overlappingFormulaCount > 0; }
        boolean canUseCandidate() { return StringUtils.hasText(candidateResolutionLatex); }

        Map<String, Object> item(Map<String, Long> groupSizes) {
            var item = new LinkedHashMap<String, Object>();
            item.put("page", old.page());
            item.put("blockId", old.id());
            item.put("latex", formulaEvidence(old));
            var confidenceBlock = replacement != null && (canUsePublished || canUseCandidate()) ? replacement : old;
            Double confidence = confidenceBlock.confidence();
            if (confidence != null && Double.isFinite(confidence) && confidence >= 0 && confidence <= 1) {
                item.put("confidence", confidence);
                item.put("confidenceSource", confidenceBlock == old ? "published" : "candidate");
            }
            if (sourceAligned) item.put("rect", old.rect());
            item.put("canRetain", canRetain());
            item.put("canBulkRetain", canBulkRetain);
            item.put("canRetainAlongside", canRetainAlongside());
            item.put("canUsePublished", canUsePublished);
            item.put("canUseCandidate", canUseCandidate());
            item.put("canRecognize", canRecognize);
            item.put("canExclude", canExclude);
            if (overlappingFormulaCount > 0) item.put("overlappingFormulaCount", overlappingFormulaCount);
            if (reason != null) item.put("reason", reason);
            if (replacement != null) {
                item.put("candidateBlockId", replacement.id());
                if (candidateLiteralText == null) item.put("candidateLatex", formulaEvidence(replacement));
            }
            if (candidateLiteralText != null) item.put("candidateLiteralText", candidateLiteralText);
            if (canUseCandidate() && !candidateResolutionLatex.equals(formulaEvidence(replacement)))
                item.put("candidateResolutionLatex", candidateResolutionLatex);
            if (coveringContent != null)
                item.put("coveringContent", Map.of("blockId", coveringContent.block().id(), "type", coveringContent.block().type(),
                        "text", coveringContent.text(), "groupKey", coveringContent.groupKey(),
                        "count", groupSizes.get(coveringContent.groupKey())));
            return item;
        }
    }

    private static List<FormulaRetention> unpreservedFormulas(DocumentIngestionService.Extraction published,
                                                             DocumentIngestionService.Extraction candidate) {
        if (!DocumentIngestionService.isCurrentStructuredPipeline(candidate.pipelineVersion())) return List.of();
        var targetPages = candidate.pages().stream().collect(Collectors.groupingBy(DocumentIngestionService.Page::page));
        var choices = new ArrayList<FormulaRetention>();
        for (var oldPage : published.pages()) {
            var targets = targetPages.getOrDefault(oldPage.page(), List.of());
            var newPage = targets.size() == 1 ? targets.getFirst() : null;
            var oldFormulas = oldPage.blocks().stream().filter(block -> block.indexed() && "formula".equals(block.type())).toList();
            if (oldFormulas.isEmpty()) continue;
            var newFormulaEvidence = indexedFormulaEvidence(newPage);
            for (var old : oldFormulas) {
                if (!preservesPublishedFormula(published, candidate, oldPage, newPage, old, newFormulaEvidence))
                    choices.add(planFormulaRetention(published, candidate, oldPage, newPage, old, oldFormulas));
            }
        }
        return List.copyOf(choices);
    }

    private static FormulaRetention planFormulaRetention(DocumentIngestionService.Extraction published,
            DocumentIngestionService.Extraction candidate, DocumentIngestionService.Page oldPage,
            DocumentIngestionService.Page newPage, DocumentIngestionService.Block old,
            List<DocumentIngestionService.Block> oldFormulas) {
        if (!alignedPublishedFormulaPage(published, candidate, oldPage, newPage, old))
            return new FormulaRetention(old, null, "原文页或区域无法对齐，请先核对原件", false, false, 0, false, false, null, null, false, null);
        if (!StringUtils.hasText(old.id()) || old.id().length() > 250
                || oldPage.blocks().stream().filter(block -> old.id().equals(block.id())).count() != 1)
            return new FormulaRetention(old, null, "已发布公式的标识无法唯一定位，请先核对原件", false, true, 0,
                    false, false, null, null, false, null);
        if (!hasExactRecognitionArea(oldPage, old.rect()) || !hasExactRecognitionArea(newPage, old.rect()))
            return new FormulaRetention(old, null, "请在原文中框选公式后核对", false, false, 0,
                    hasPhysicalFormulaCoordinates(oldPage), false, null, null, false, null);

        var covering = coveringFormulaContent(published, candidate, oldPage, newPage, old);
        if (covering != null)
            return new FormulaRetention(old, null, "该符号已出现在同一区域的代码中，请对照原图确认", false, true, 0,
                    false, false, null, covering, true, null);

        String latex = formulaEvidence(old).strip();
        boolean oldValid = validPublishedFormulaChoice(old, latex);
        String normalizedLatex = normalizeEvidence(latex);
        boolean embedded = newPage.blocks().stream().anyMatch(block -> !"formula".equals(block.type())
                && formulaRegionsIntersect(old.rect(), block.rect()) && containsFormulaMarkup(block, latex, normalizedLatex));

        var near = newPage.blocks().stream().filter(block -> "formula".equals(block.type())
                && formulaRegionsIntersect(old.rect(), block.rect())).toList();
        var literal = oldValid && hasPhysicalFormulaCoordinates(oldPage)
                ? planLiteralFormulaRetention(old, newPage, oldFormulas, near, latex) : null;
        if (literal != null) return literal;
        var replacement = near.size() == 1 ? near.getFirst() : null;
        boolean uniqueReplacement = replacement != null && StringUtils.hasText(replacement.id())
                && newPage.blocks().stream().filter(block -> replacement.id().equals(block.id())).count() == 1
                && oldFormulas.stream().noneMatch(other -> other != old && formulaRegionsIntersect(other.rect(), replacement.rect()));
        String candidateLatex = uniqueReplacement ? DocumentBlockRecognition.inheritEquationTag(formulaEvidence(replacement), latex) : null;
        if (!validPublishedFormulaChoice(old, candidateLatex)) candidateLatex = null;
        boolean directRetain = near.isEmpty() || uniqueReplacement && overlappingFormulaRegion(old, replacement)
                && overlappingFormulaRegion(replacement, old);
        boolean canUsePublished = oldValid && !embedded && (directRetain || uniqueReplacement);
        boolean canRecognize = hasPhysicalFormulaCoordinates(oldPage);
        if (!oldValid)
            return new FormulaRetention(old, replacement, "已发布公式的 LaTeX 无法直接沿用，请对照原文", false, true, 0,
                    canRecognize, false, candidateLatex, null, true, null);
        if (embedded)
            return new FormulaRetention(old, replacement, "同一区域的新版正文已含公式，请对照原文", false, true, 0,
                    canRecognize, false, candidateLatex, null, true, null);
        if (!directRetain) {
            String reason = replacement == null ? "同一区域存在多条新版公式，请对照原文重新识别"
                    : !uniqueReplacement ? "这条新版公式还与另一条已发布公式重叠，请对照原文重新识别"
                    : "新版公式区域与已发布公式有差异，请对照原文选择";
            return new FormulaRetention(old, replacement, reason, false, true, near.size(),
                    canRecognize, canUsePublished, candidateLatex, null, true, null);
        }
        return new FormulaRetention(old, replacement, null, replacement == null || !replacement.indexed(), true, near.size(),
                canRecognize, canUsePublished, candidateLatex, null, true, null);
    }

    private static final Pattern LITERAL_FORMULA_TEXT = Pattern.compile("\\\\(?:text|operatorname)\\{[^{}]*}");
    private static final Pattern LITERAL_FORMULA_TOKEN_SPACE = Pattern.compile("(?<=[^\\p{L}\\p{N}])\\s+|\\s+(?=[^\\p{L}\\p{N}])");
    private static final Pattern LITERAL_FORMULA_HAN_SPACE = Pattern.compile("(?<=\\p{IsHan})\\s+|\\s+(?=\\p{IsHan})");
    private static final Pattern LITERAL_FORMULA_SUBSCRIPT = Pattern.compile(
            "(?<=_)[lI](?![\\p{L}\\p{N}])|(?<=_\\{)[lI](?=})");

    private static FormulaRetention planLiteralFormulaRetention(DocumentIngestionService.Block old,
            DocumentIngestionService.Page page, List<DocumentIngestionService.Block> oldFormulas,
            List<DocumentIngestionService.Block> nearbyFormulas, String latex) {
        if (!isBracketedLiteralFormula(latex)) return null;
        String key = literalFormulaKey(latex);
        var matching = page.blocks().stream().filter(block -> isStandaloneLiteralFormula(page, old, block, key))
                .limit(2).toList();
        if (matching.isEmpty()) return null;
        var target = matching.getFirst();
        if (matching.size() != 1 || !nearbyFormulas.isEmpty()
                || page.blocks().stream().filter(block -> target.id().equals(block.id())).count() != 1
                || oldFormulas.stream().anyMatch(other -> other != old && formulaRegionsIntersect(other.rect(), target.rect())))
            return new FormulaRetention(old, null, "同一区域有重叠的旧公式或新版内容，请对照原文", false, true, 0,
                    true, false, null, null, true, null);
        return new FormulaRetention(old, target, "同一区域被识别为普通文本。可沿用已发布公式替换这段文字。", false, true, 0,
                true, true, null, null, true, target.cleanText());
    }

    private static boolean isStandaloneLiteralFormula(DocumentIngestionService.Page page, DocumentIngestionService.Block old,
            DocumentIngestionService.Block block, String expected) {
        if (!block.indexed() || block.page() != page.page()
                || !Set.of("para", "paragraph", "text").contains(String.valueOf(block.type()))
                || block.presentation() != null || StringUtils.hasText(block.src())
                || StringUtils.hasText(block.latex()) || StringUtils.hasText(block.latexStatus())
                || !StringUtils.hasText(block.id()) || !hasExactRecognitionArea(page, block.rect())
                || regionCoverage(block.rect(), old.rect()) < .98 || regionCoverage(old.rect(), block.rect()) < .35)
            return false;
        String text = java.util.Objects.toString(block.cleanText(), "").strip();
        String markdown = block.markdown();
        return isBracketedLiteralFormula(text) && text.equals(java.util.Objects.toString(block.rawText(), "").strip())
                && expected.equals(literalFormulaKey(text)) && validPublishedFormulaChoice(old, text)
                && (DocumentMarkdownWriter.inlineText(text).equals(markdown) || DocumentMarkdownWriter.literalText(text).equals(markdown))
                && isPlainCodeRegionMarkdown(markdown);
    }

    private static boolean isBracketedLiteralFormula(String text) {
        return text.length() > 2 && text.startsWith("[") && text.endsWith("]") && text.indexOf('=') >= 0
                && (text.contains("_{") || text.contains("^{") || LITERAL_FORMULA_TEXT.matcher(text).find());
    }

    private static String literalFormulaKey(String source) {
        var textArguments = LITERAL_FORMULA_TEXT.matcher(source);
        var normalized = new StringBuilder();
        int previous = 0;
        while (textArguments.find()) {
            normalized.append(literalFormulaTokens(source.substring(previous, textArguments.start())));
            normalized.append(LITERAL_FORMULA_HAN_SPACE.matcher(textArguments.group().replaceAll("\\s+", " ")).replaceAll(""));
            previous = textArguments.end();
        }
        return normalized.append(literalFormulaTokens(source.substring(previous))).toString();
    }

    private static String literalFormulaTokens(String source) {
        String compact = LITERAL_FORMULA_TOKEN_SPACE.matcher(source.strip().replaceAll("\\s+", " ")).replaceAll("");
        // This comparison only proposes a manual, same-region replacement of an unrendered paragraph.
        return LITERAL_FORMULA_SUBSCRIPT.matcher(compact).replaceAll("l");
    }

    private static boolean alignedPublishedFormula(DocumentIngestionService.Extraction published,
            DocumentIngestionService.Extraction candidate, DocumentIngestionService.Page oldPage,
            DocumentIngestionService.Page newPage, DocumentIngestionService.Block old) {
        return alignedPublishedFormulaPage(published, candidate, oldPage, newPage, old)
                && hasExactRecognitionArea(oldPage, old.rect()) && hasExactRecognitionArea(newPage, old.rect());
    }

    private static boolean alignedPublishedFormulaPage(DocumentIngestionService.Extraction published,
            DocumentIngestionService.Extraction candidate, DocumentIngestionService.Page oldPage,
            DocumentIngestionService.Page newPage, DocumentIngestionService.Block old) {
        return newPage != null && old.page() == oldPage.page() && newPage.page() == oldPage.page()
                && StringUtils.hasText(published.sourceSha256()) && published.sourceSha256().equals(candidate.sourceSha256())
                && java.util.Objects.equals(oldPage.coordinateUnit(), newPage.coordinateUnit())
                && Math.abs(oldPage.width() - newPage.width()) <= .5 && Math.abs(oldPage.height() - newPage.height()) <= .5;
    }

    private static boolean confirmedEmbeddedFormula(DocumentIngestionService.Extraction published,
            DocumentIngestionService.Extraction candidate, DocumentIngestionService.Page oldPage,
            DocumentIngestionService.Page newPage, DocumentIngestionService.Block old) {
        if (newPage.blocks().stream().noneMatch(block -> "code".equals(block.type()) && block.latexMessage() != null
                && block.latexMessage().contains(EMBEDDED_FORMULA_REVIEW))) return false;
        var covering = coveringFormulaContent(published, candidate, oldPage, newPage, old);
        return covering != null && covering.block().latexMessage() != null
                && covering.block().latexMessage().lines().anyMatch(covering.proof()::equals);
    }

    private static CoveringFormulaContent coveringFormulaContent(DocumentIngestionService.Extraction published,
            DocumentIngestionService.Extraction candidate, DocumentIngestionService.Page oldPage,
            DocumentIngestionService.Page newPage, DocumentIngestionService.Block old) {
        var presentation = old.presentation();
        if (DocumentIngestionService.isCurrentStructuredPipeline(published.pipelineVersion())
                || !StringUtils.hasText(published.sourceSha256()) || !published.sourceSha256().equals(candidate.sourceSha256())
                || old.page() != oldPage.page() || newPage.page() != oldPage.page()
                || !hasPhysicalFormulaCoordinates(oldPage) || !java.util.Objects.equals(oldPage.coordinateUnit(), newPage.coordinateUnit())
                || Math.abs(oldPage.width() - newPage.width()) > .5 || Math.abs(oldPage.height() - newPage.height()) > .5
                || !hasExactRecognitionArea(oldPage, old.rect()) || !hasExactRecognitionArea(newPage, old.rect())
                || presentation == null || !"annotation".equals(presentation.placement())
                || !StringUtils.hasText(presentation.sourceRef()) || !StringUtils.hasText(old.src())) return null;
        String latex = formulaEvidence(old).strip();
        if (!LITERAL_CODE_FORMULA.matcher(latex).matches()) return null;
        var figures = oldPage.blocks().stream().filter(block -> "figure".equals(block.type()) && block.indexed()
                && block.page() == oldPage.page() && block.presentation() != null && old.src().equals(block.src())
                && presentation.sourceRef().equals(block.presentation().sourceRef()) && Arrays.equals(old.rect(), block.rect()))
                .limit(2).toList();
        if (figures.size() != 1) return null;

        // Preserve identifier boundaries without treating adjacent Chinese prose as part of the identifier.
        String middle = Arrays.stream(latex.split("(?=[^A-Za-z0-9_])|(?<=[^A-Za-z0-9_])"))
                .map(Pattern::quote).collect(Collectors.joining("\\h*"));
        var exact = Pattern.compile("(?<![A-Za-z0-9_])" + middle + "(?![A-Za-z0-9_])");
        CoveringFormulaContent found = null;
        for (var block : newPage.blocks()) {
            if (!"code".equals(block.type()) || !block.indexed() || block.page() != newPage.page()
                    || !StringUtils.hasText(block.id()) || !hasExactRecognitionArea(newPage, block.rect())
                    || !formulaFigureContainsCode(old.rect(), block.rect()) || block.start() < 0 || block.end() <= block.start()
                    || block.end() > candidate.text().length() || !exact.matcher(candidate.text())
                    .region(block.start(), block.end()).find() || !StringUtils.hasText(block.markdown())) continue;
            var document = org.commonmark.parser.Parser.builder().build().parse(block.markdown());
            if (!(document.getFirstChild() instanceof org.commonmark.node.FencedCodeBlock code)
                    || code.getNext() != null || !exact.matcher(code.getLiteral()).find()) continue;
            if (found != null || newPage.blocks().stream().filter(other -> block.id().equals(other.id())).count() != 1) return null;
            String proof = sha256Hex(published.sourceSha256() + "\n" + blockRecognitionFingerprint(oldPage, figures.getFirst())
                    + "\n" + latex + "\n" + blockFingerprintWithReview(newPage, block, null));
            found = new CoveringFormulaContent(block, code.getLiteral().stripTrailing(), proof);
        }
        return found;
    }

    private static boolean formulaFigureContainsCode(double[] figure, double[] code) {
        return regionCoverage(code, figure) >= .98;
    }

    private static double regionCoverage(double[] region, double[] other) {
        double overlap = Math.max(0, Math.min(region[2], other[2]) - Math.max(region[0], other[0]))
                * Math.max(0, Math.min(region[3], other[3]) - Math.max(region[1], other[1]));
        return overlap / ((region[2] - region[0]) * (region[3] - region[1]));
    }

    private static boolean hasPhysicalFormulaCoordinates(DocumentIngestionService.Page page) {
        return "pt".equals(page.coordinateUnit()) || "px".equals(page.coordinateUnit());
    }

    private static boolean validPublishedFormulaChoice(DocumentIngestionService.Block old, String latex) {
        if (!StringUtils.hasText(latex)) return false;
        try {
            DocumentBlockReview.confirm(old, "formula", latex, null, null);
            return true;
        } catch (IllegalStateException | IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean containsFormulaMarkup(DocumentIngestionService.Block block, String latex, String normalizedLatex) {
        String markdown = java.util.Objects.toString(block.markdown(), java.util.Objects.toString(block.cleanText(), ""));
        return !normalizedLatex.isBlank() && normalizeEvidence(markdown).equals(normalizedLatex) || markdown.contains("$" + latex + "$")
                || markdown.contains("\\(" + latex + "\\)") || markdown.contains("$$\n" + latex + "\n$$");
    }

    private static boolean formulaRegionsIntersect(double[] left, double[] right) {
        if (left == null || right == null || left.length != 4 || right.length != 4) return false;
        double intersection = (Math.min(left[2], right[2]) - Math.max(left[0], right[0]))
                * Math.max(0, Math.min(left[3], right[3]) - Math.max(left[1], right[1]));
        double area = Math.min((left[2] - left[0]) * (left[3] - left[1]), (right[2] - right[0]) * (right[3] - right[1]));
        return area > 0 && intersection / area >= .2;
    }

    private DocumentIngestionService.Block publishedCropSource(FileInfo info, DocumentIngestionService.Extraction published,
                                                               ReviewCropLocation location) {
        var manual = manualFormulaArea(info.getId(), storageDir().resolve(info.getStoreName()), published, "published",
                location.page(), location.block());
        return manual == null ? location.block() : withReviewSourceRectangle(location.block(), manual);
    }

    private static String publishedDecisionProof(DocumentIngestionService.Extraction published, ReviewCropLocation location,
                                                 DocumentIngestionService.Block evidence) {
        var proof = publishedFormulaReview(published, location.page(), location.block());
        return evidence == location.block() ? proof : publishedCropProof(proof, evidence.rect());
    }

    private DocumentIngestionService.Page applyFormulaRetentions(FileInfo info, DocumentIngestionService.Extraction published,
            DocumentIngestionService.Page page, List<FormulaRetention> plans, boolean keepBoth) {
        if (plans == null) return page;
        var blocks = new ArrayList<>(page.blocks());
        var ids = blocks.stream().map(DocumentIngestionService.Block::id).collect(Collectors.toSet());
        for (var plan : plans) {
            var replacement = keepBoth ? null : plan.replacement();
            var evidence = publishedCropSource(info, published, reviewCropLocation(published, plan.ref()));
            insertResolvedFormula(page, blocks, ids, evidence, replacement, formulaEvidence(plan.old()).strip(), "沿用已发布公式");
        }
        return new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                page.method(), List.copyOf(blocks), page.label());
    }

    private static DocumentIngestionService.Page applyPublishedFormulaDecision(DocumentIngestionService.Page page,
            DocumentIngestionService.Block old, DocumentIngestionService.Block replacement,
            DocumentIngestionService.Block confirmed, String review) {
        var blocks = new ArrayList<>(page.blocks());
        boolean code = "code".equals(confirmed.type());
        var codeMatches = code ? blocks.stream().filter(block -> "code".equals(block.type()) && block.indexed()
                && block.page() == page.page() && hasExactRecognitionArea(page, block.rect())
                && sameFormulaRegion(old, block) && confirmed.cleanText().equals(block.cleanText())).limit(2).toList()
                : List.<DocumentIngestionService.Block>of();
        if (codeMatches.size() == 1) {
            var existing = codeMatches.getFirst();
            blocks.set(blocks.indexOf(existing), recordCodeFormulaReview(existing, review));
        } else {
            if (code && replacement != null && !sameFormulaRegion(old, replacement)) replacement = null;
            var ids = blocks.stream().map(DocumentIngestionService.Block::id).collect(Collectors.toSet());
            insertResolvedBlock(page, blocks, ids, old, replacement, confirmed.type(), confirmed.cleanText(),
                    confirmed.latex(), confirmed.markdown(), review);
        }
        return new DocumentIngestionService.Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                page.method(), List.copyOf(blocks), page.label());
    }

    private static void insertResolvedFormula(DocumentIngestionService.Page page, List<DocumentIngestionService.Block> blocks,
                                              Set<String> ids, DocumentIngestionService.Block old,
                                              DocumentIngestionService.Block replacement, String latex, String review) {
        insertResolvedBlock(page, blocks, ids, old, replacement, "formula", latex, latex, null, review);
    }

    private static void insertResolvedBlock(DocumentIngestionService.Page page, List<DocumentIngestionService.Block> blocks,
            Set<String> ids, DocumentIngestionService.Block old, DocumentIngestionService.Block replacement,
            String type, String text, String latex, String markdown, String review) {
        String id = replacement == null ? "retained-formula-" + UUID.randomUUID() : replacement.id();
        while (replacement == null && !ids.add(id)) id = "retained-formula-" + UUID.randomUUID();
        boolean formula = "formula".equals(type);
        var presentation = formula && old.presentation() != null && "inline".equals(old.presentation().placement())
                ? new DocumentIngestionService.Presentation(null, "inline", null, null, null, null) : null;
        var resolved = new DocumentIngestionService.Block(id, type, old.rawText(), text,
                page.page(), old.rect().clone(), page.width(), page.height(), old.confidence(), "accepted", true,
                -1, -1, 0, null, latex, formula ? "restored" : null, review, markdown, -1, -1, presentation);
        if (replacement != null) blocks.set(blocks.indexOf(replacement), resolved);
        else blocks.add(formulaInsertionIndex(blocks, old.rect()), resolved);
    }

    private static int formulaInsertionIndex(List<DocumentIngestionService.Block> blocks, double[] rect) {
        for (int i = 0; i < blocks.size(); i++) {
            var next = blocks.get(i).rect();
            if (next != null && next.length == 4 && (next[1] >= rect[3]
                    || next[0] >= rect[2] && next[3] >= rect[1] && next[1] < rect[3])) return i;
        }
        return blocks.size();
    }

    private void saveExtractionResult(FileInfo info, Path path, DocumentIngestionService.Extraction result) {
        saveExtractionResult(info,path,result,false);
    }

    private void saveExtractionResult(FileInfo info, Path path, DocumentIngestionService.Extraction result,boolean replaceGeneratedProse) {
        saveExtractionResult(info, path, result, replaceGeneratedProse, Set.of());
    }

    private void saveExtractionResult(FileInfo info, Path path, DocumentIngestionService.Extraction result,
                                      boolean replaceGeneratedProse, Set<BlockRecognitionRef> verifiedTableSources) {
        saveExtractionResult(info, path, result, replaceGeneratedProse, verifiedTableSources, Set.of());
    }

    private void saveExtractionResult(FileInfo info, Path path, DocumentIngestionService.Extraction result,
                                      boolean replaceGeneratedProse, Set<BlockRecognitionRef> verifiedTableSources,
                                      Set<BlockRecognitionRef> confirmedBatchSources) {
        var text = new DocumentTextService.Extracted(result.status(), result.text(), result.error(), result.chars());
        String saved = persistExtraction(info, path, result, text, false, replaceGeneratedProse, verifiedTableSources, confirmedBatchSources);
        if ("preserved".equals(saved))
            throw new IllegalStateException("本次处理未覆盖已有可靠正文或无法保存，已保留上次正文和定位");
        if (!result.status().equals(saved)) throw new IllegalStateException("正文抽取报告无法保存，原件已保留");
        publishChanged(info.getCategoryId());
    }

    private DocumentIngestionService.Extraction retainStructuredFormulaReviews(FileInfo info, DocumentIngestionService.Extraction next) {
        var previous = currentExtraction(info).filter(value -> next.sourceSha256().equals(value.sourceSha256()));
        if (previous.isEmpty()) return next;
        var reviewed = previous.get().pages().stream().flatMap(page -> page.blocks().stream())
                .filter(block -> "formula".equals(block.type()) && block.indexed()
                        && (DocumentBlockReview.CONFIRMED.equals(block.latexMessage()) || "restored".equals(block.latexStatus())
                        || DocumentBlockReview.automaticFormulaDecision(block) != null)).toList();
        if (reviewed.isEmpty()) return next;
        boolean vision = extractionMethod(next).cloud();
        var pages = next.pages().stream().map(page -> new DocumentIngestionService.Page(page.page(), page.width(), page.height(),
                page.coordinateUnit(), page.method(), page.blocks().stream().map(block -> {
                    if (!"needs_review".equals(block.latexStatus()) || "deepseek_ocr_truncated".equals(block.quality())) return block;
                    if (vision && (!StringUtils.hasText(block.latex()) || page.blocks().stream()
                            .filter(candidate -> "formula".equals(candidate.type()) && block.latex().equals(candidate.latex())).count() != 1))
                        return block;
                    var matches = reviewed.stream().filter(old -> old.page() == block.page()
                            && (vision ? block.latex().equals(old.latex()) : sameFormulaRegion(old, block))
                            && (DocumentBlockReview.automaticFormulaDecision(old) == null
                            || DocumentBlockReview.sameFormulaText(old.latex(), block.latex()))).toList();
                    if (matches.size() != 1) return block;
                    var match = matches.getFirst();
                    String decision = DocumentBlockReview.automaticFormulaDecision(match);
                    return reviewedFormula(block, match.latex(), decision == null ? DocumentBlockReview.CONFIRMED : decision);
                }).toList(), page.label())).toList();
        return withStructuredPages(next, pages);
    }

    private static boolean sameFormulaRegion(DocumentIngestionService.Block before, DocumentIngestionService.Block after) {
        if (before.rect() == null || after.rect() == null || before.rect().length != 4 || after.rect().length != 4
                || Math.abs(before.width()-after.width()) > .5 || Math.abs(before.height()-after.height()) > .5) return false;
        for (int i=0;i<4;i++) if (Math.abs(before.rect()[i]-after.rect()[i]) > .5) return false;
        return true;
    }

    private static boolean overlappingFormulaRegion(DocumentIngestionService.Block before, DocumentIngestionService.Block after) {
        if (before.rect()==null || after.rect()==null || before.rect().length!=4 || after.rect().length!=4
                || Math.abs(before.width()-after.width())>.5 || Math.abs(before.height()-after.height())>.5) return false;
        double[] left=before.rect(), right=after.rect();
        double area=Math.max(0,left[2]-left[0])*Math.max(0,left[3]-left[1]);
        double covered=Math.max(0,Math.min(left[2],right[2])-Math.max(left[0],right[0]))
                * Math.max(0,Math.min(left[3],right[3])-Math.max(left[1],right[1]));
        return area>0 && covered/area>=.8;
    }

    private static boolean confirmedSameVersionCorrection(DocumentIngestionService.Extraction previous,
                                                          DocumentIngestionService.Extraction next,
                                                          DocumentIngestionService.Block old,
                                                          DocumentIngestionService.Page newPage) {
        if (!previous.pipelineVersion().equals(next.pipelineVersion()) || !previous.sourceSha256().equals(next.sourceSha256())) return false;
        if (DocumentMediaProcessor.localScanNeedsReview(old)) return newPage.blocks().stream().anyMatch(block ->
                old.id().equals(block.id()) && old.page() == block.page() && Arrays.equals(old.rect(), block.rect())
                && old.src().equals(block.src()) && java.util.Objects.equals(old.rawText(), block.rawText())
                && java.util.Objects.equals(old.presentation(), block.presentation())
                && DocumentBlockReview.hasManualDecision(block));
        if ("formula".equals(old.type())) return newPage.blocks().stream().anyMatch(block ->
                block.id().equals(old.id()) && block.indexed() && (
                        "formula".equals(block.type()) && "recognized".equals(block.latexStatus()) && sameFormulaRegion(old,block)
                        || reviewedCodeCovers(old, block)));
        return newPage.blocks().stream().anyMatch(block -> block.id().equals(old.id()) && !block.indexed()
                && MERGED_INTO_CODE.equals(block.latexMessage()) && sameFormulaRegion(old, block))
                && newPage.blocks().stream().anyMatch(block -> reviewedCodeCovers(old, block));
    }

    private static boolean reviewedCodeCovers(DocumentIngestionService.Block before, DocumentIngestionService.Block code) {
        String message = code.latexMessage();
        return code.indexed() && "code".equals(code.type()) && message != null
                && (REVIEWED_AS_CODE.equals(message) || message.startsWith(REVIEWED_AS_CODE + "\n"))
                && (sameFormulaRegion(before, code) || overlappingFormulaRegion(before, code));
    }

    private static DocumentIngestionService.Block reviewedFormula(DocumentIngestionService.Block block, String latex) {
        return reviewedFormula(block, latex, DocumentBlockReview.CONFIRMED);
    }

    private static DocumentIngestionService.Block reviewedFormula(DocumentIngestionService.Block block, String latex, String decision) {
        return new DocumentIngestionService.Block(block.id(), block.type(), block.rawText(), latex,
                block.page(), block.rect(), block.width(), block.height(), block.confidence(), "accepted", true,
                -1, -1, block.level(), block.src(), latex, "recognized", decision, null, -1, -1, block.presentation());
    }

    private static DocumentIngestionService.Extraction withStructuredPages(DocumentIngestionService.Extraction input,
                                                                          List<DocumentIngestionService.Page> pages) {
        return new DocumentIngestionService.Extraction(input.status(), input.text(), input.chars(), input.error(), input.sourceSha256(),
                input.pipelineVersion(), List.copyOf(pages), input.report());
    }

    /** Reprocess retained regions without rerunning all Office/PDF/OCR parsers. */
    public Map<String, Object> processMedia(Long id, boolean force) {
        return processMedia(id,force,false);
    }

    public Map<String, Object> processMedia(Long id, boolean force, boolean forceLocalScan) {
        return processMedia(id,force,forceLocalScan,new DocumentMediaProcessor.LocalScanSession());
    }

    public Map<String,Object> processMedia(Long id,boolean force,boolean forceLocalScan,DocumentMediaProcessor.LocalScanSession localSession) {
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请等待当前任务完成");
        try {
            FileInfo info = require(id);
            var current = currentExtraction(info);
            Path path = storageDir().resolve(info.getStoreName());
            if (current.isEmpty() || !DocumentIngestionService.isCurrentPipeline(current.get().pipelineVersion())) {
                if (extractionStore.readPendingScan(id, path).filter(value -> extractionMethod(value).cloud()).isPresent())
                    throw new IllegalStateException("请先审核发布云端清洗结果，再处理公式与图片");
                return reextract(id, true,forceLocalScan,localSession); // Reentrant lock retains the same file boundary.
            }
            if (mediaProcessor == null) throw new IllegalStateException("图片处理服务尚未启用");
            var input = withConfirmedFormulaCache(info, current.get());
            boolean reclassified = false;
            if ("epub".equalsIgnoreCase(info.getExt())) {
                var upgraded = DocumentMediaProcessor.upgradeEpubImageReviews(input);
                var progress = DocumentMediaProcessor.localScanProgress(upgraded);
                reclassified = !force && upgraded != input && progress.requested()
                        && progress.unattempted() == 0 && progress.retryableFailures() == 0;
                input = upgraded;
                if (!reclassified && !mediaProcessor.epubImageOcrConfigured())
                    throw new IllegalStateException("请先配置本地图片 OCR，再识别 EPUB 插图。");
                forceLocalScan = true;
            }
            if (!reclassified) {
                input = forceLocalScan || DocumentMediaProcessor.pendingLocalScans(input) > 0
                        ? mediaProcessor.process(id, path, info.getExt(), input, force, true, forceLocalScan, localSession)
                        : mediaProcessor.process(id, path, info.getExt(), input, force);
            }
            var result = renderWithOriginalImages(info, path, input);
            var extracted = new DocumentTextService.Extracted(result.status(), result.text(), result.error(), result.chars());
            if ("preserved".equals(persistExtraction(info, path, result, extracted, false)))
                throw new IllegalStateException("本次处理未通过，已保留上次可用正文和定位");
            publishChanged(info.getCategoryId());
            return detailMap(id);
        } finally { lock.unlock(); }
    }

    public List<Long> markdownCandidates(boolean force, boolean processMedia) {
        return fileInfoMapper.selectList(Wrappers.<FileInfo>lambdaQuery().orderByAsc(FileInfo::getId)).stream()
                .filter(info -> !Set.of("unsupported", "skipped").contains(String.valueOf(info.getTextStatus()))
                        || Set.of("pdf", "png", "jpg", "jpeg", "tif", "tiff", "bmp", "gif", "webp").contains(String.valueOf(info.getExt())))
                .filter(info -> {
                    var pending = extractionStore.readPendingScanSummary(info.getId(), storageDir().resolve(info.getStoreName()));
                    if (pending.filter(summary -> Set.of(DocumentIngestionService.VISION_PIPELINE_VERSION,
                            DocumentIngestionService.DEEPSEEK_OCR_PIPELINE_VERSION).contains(summary.getOrDefault("pipelineVersion", ""))).isPresent())
                        return false;
                    return force || pending.isPresent() || currentExtraction(info).map(extraction -> !"markdown".equals(extraction.format())
                            || !currentPipelineFor(info, extraction)
                            || documentTextService.prefersStructured(info.getExt())
                                && DocumentIngestionService.completedPages(extraction) < extraction.report().totalPages()
                            || processMedia && extraction.pages().stream().flatMap(page -> page.blocks().stream())
                                    .anyMatch(block -> block.quality() != null && (block.quality().startsWith("vision_")
                                            || Set.of("pending","failed","media_pending","ocr_required","uncertain_formula")
                                                    .contains(block.quality())))).orElse(true);
                })
                .map(FileInfo::getId).toList();
    }

    /** A render-validated reader candidate can update the canonical MD without another model request. */
    public void refreshConfirmedFormulas(Long id) {
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，公式候选已缓存，请完成后再次确认");
        try {
            FileInfo info = require(id);
            var current = currentExtraction(info);
            if (current.isEmpty()) { reextract(id, false); return; }
            var result = DocumentMarkdownWriter.render(withConfirmedFormulaCache(info, current.get()));
            var extracted = new DocumentTextService.Extracted(result.status(), result.text(), result.error(), result.chars());
            if ("preserved".equals(persistExtraction(info, storageDir().resolve(info.getStoreName()), result, extracted, false)))
                throw new IllegalStateException("Markdown 保存失败，已保留原正文和公式候选");
            publishChanged(info.getCategoryId());
        } finally { lock.unlock(); }
    }

    private DocumentIngestionService.Extraction withConfirmedFormulaCache(FileInfo info, DocumentIngestionService.Extraction extraction) {
        Map<String, PdfLayoutExtractor.Block> confirmed = readingFormulaCandidates(info, extraction);
        if (confirmed.isEmpty()) return extraction;
        List<DocumentIngestionService.Page> pages = new ArrayList<>();
        boolean changed = false;
        for (var page : extraction.pages()) {
            List<DocumentIngestionService.Block> blocks = new ArrayList<>();
            for (var block : page.blocks()) {
                var candidate = confirmed.get(page.page() + ":" + block.id());
                if ("formula".equals(block.type()) && candidate != null && "recognized".equals(candidate.latexStatus())
                        && candidate.latex() != null && !candidate.latex().isBlank()
                        && (!block.indexed() || !"recognized".equals(block.latexStatus())
                        || !java.util.Objects.equals(block.latex(), candidate.latex()))) {
                    blocks.add(new DocumentIngestionService.Block(block.id(), block.type(), block.rawText(), candidate.latex(),
                            block.page(), block.rect(), block.width(), block.height(), block.confidence(), "accepted", true,
                            -1,-1,block.level(),block.src(),candidate.latex(),"recognized",candidate.latexMessage(),null,-1,-1,block.presentation()));
                    changed = true;
                } else blocks.add(block);
            }
            pages.add(new DocumentIngestionService.Page(page.page(),page.width(),page.height(),page.coordinateUnit(),page.method(),List.copyOf(blocks),page.label()));
        }
        if (!changed) return extraction;
        var report = extraction.report();
        boolean pending = pages.stream().flatMap(page -> page.blocks().stream()).anyMatch(block -> !block.indexed()
                && !Set.of("empty","non_text","page_furniture","superseded_by_formula").contains(block.quality()));
        int rejected = (int) pages.stream().filter(page -> page.blocks().stream().noneMatch(DocumentIngestionService.Block::indexed)).count();
        var updatedReport = new DocumentIngestionService.QualityReport(report.totalPages(),report.processedPages(),report.ocrPages(),
                rejected,report.meanConfidence(),report.warnings(),report.truncated(),pending || report.truncated() || report.processedPages()<report.totalPages());
        return new DocumentIngestionService.Extraction("ok",extraction.text(),extraction.chars(),null,extraction.sourceSha256(),
                extraction.pipelineVersion(),List.copyOf(pages),updatedReport);
    }

    /** 更新手填说明（抽不出正文的资料靠它进检索） */
    public Map<String, Object> updateSummary(Long id, String summary) {
        FileInfo info = require(id);
        info.setSummary(summary == null ? null : summary.trim());
        fileInfoMapper.updateById(info);
        publishChanged(info.getCategoryId());
        return detailMap(id);
    }

    /**
     * 改显示文件名（**只改基名，不允许改扩展名**）。
     *
     * <h3>为什么不允许改扩展名</h3>
     * 磁盘上的真实文件用 {@code storeName}（随机名）保存，改名只动 {@code originName}；
     * 而抽正文时 {@code extractInto} 是按 {@code info.getExt()} **选解析器**的
     * （pdf→PDFBox、docx→POI…）。若允许把 {@code 报告.pdf} 改成 {@code 报告.docx}，
     * 库里的 ext 就与磁盘内容的真实格式不一致 → 下次重抽会用 Word 解析器去读 PDF，
     * 报出莫名的错。所以这里明确拒绝，并把原因告诉用户（而不是静默接受）。
     *
     * <h3>为什么顺带改知识块里的标题</h3>
     * {@code kb_chunk.title} 是资料标题的**冗余列**（检索结果展示用）。不改的话，
     * 改了名之后检索命中的还是旧标题，用户会以为没生效。
     */
    public Map<String, Object> rename(Long id, String newName) {
        FileInfo info = require(id);
        String raw = newName == null ? "" : newName.trim();
        if (!StringUtils.hasText(raw)) {
            throw new IllegalArgumentException("文件名不能为空");
        }
        // 去掉路径分隔符：浏览器传入或用户粘贴可能带上目录（防目录穿越）
        String cleaned = StringUtils.cleanPath(raw).replace('\\', '/');
        int slash = cleaned.lastIndexOf('/');
        if (slash >= 0) {
            cleaned = cleaned.substring(slash + 1);
        }
        if (!StringUtils.hasText(cleaned) || cleaned.startsWith(".")) {
            throw new IllegalArgumentException("文件名不合法（不能只有扩展名或隐藏文件）");
        }
        String newExt = extOf(cleaned);
        String oldExt = info.getExt() == null ? "" : info.getExt();
        if (!newExt.equalsIgnoreCase(oldExt)) {
            throw new IllegalArgumentException("不能改扩展名（现在 ." + oldExt + "）；"
                    + "抽正文是按扩展名选解析器的，改了会出现「按 Word 解析 PDF」这类错。"
                    + "只改名字部分即可，例如把「旧名." + oldExt + "」改成「新名." + oldExt + "」。");
        }
        // 去掉结尾的 ".ext" 就是新基名；基名不能为空。
        // 与上传路径用同一条清洗规则（去控制字符）—— 否则"上传时干净、改名时能塞进换行"，
        // 界面显示的名字又会与真实名字不一致。
        String base = sanitizeControls(
                cleaned.substring(0, cleaned.length() - (oldExt.isEmpty() ? 0 : oldExt.length() + 1)));
        if (!StringUtils.hasText(base)) {
            throw new IllegalArgumentException("文件名不能为空");
        }
        if (cleaned.length() > 200) {
            throw new IllegalArgumentException("文件名太长（≤200 字符）");
        }

        info.setOriginName(base + (oldExt.isEmpty() ? "" : "." + oldExt));
        fileInfoMapper.updateById(info);

        // 同步知识块里的冗余标题（仅 file 来源）
        try {
            int changed = kbChunkMapper.refreshTitleBySource("file", info.getId(), info.getOriginName());
            if (changed > 0) {
                log.info("资料 #{} 改名后同步了 {} 个知识块的标题", id, changed);
            }
        } catch (Exception e) {
            log.warn("改名后同步知识块标题失败（检索展示可能仍是旧标题）：{}", e.getMessage());
        }
        publishChanged(info.getCategoryId());
        return detailMap(id);
    }

    /** 换分类（资料按分类进知识图谱） */
    public Map<String, Object> updateCategory(Long id, Long categoryId) {
        FileInfo info = require(id);
        info.setCategoryId(categoryId);
        fileInfoMapper.updateById(info);
        publishChanged(categoryId);
        return detailMap(id);
    }

    private FileInfo require(Long id) {
        FileInfo info = id == null ? null : fileInfoMapper.selectById(id);
        if (info == null) {
            throw new IllegalArgumentException("资料不存在: " + id);
        }
        return info;
    }

    /** 资料实体（内部用） */
    public FileInfo detail(Long id) {
        return require(id);
    }

    /** 资料详情（含分类名、是否有正文、抽取状态）—— 正文不在这里返回，见 textOf */
    public Map<String, Object> detailMap(Long id) {
        FileInfo info = require(id);
        Map<String, Object> m = new LinkedHashMap<>(toMap(info));
        m.put("categoryName", categoryNameOf(info.getCategoryId()));
        m.put("hasText", StringUtils.hasText(info.getTextContent()));
        m.put("extraction", extractionSummary(info));
        addPendingScan(m, info);
        return m;
    }

    /**
     * 抽取出来的正文（阅读器用）：正文 + 状态 + 字数。
     * <p>单独一个接口而不是塞进 detail：正文动辄十几万字（实测一份 PDF 118,747 字），
     * 列表与详情页根本用不到。抽不出时把原因一并返回，界面才能解释"为什么这里是空的"。
     */
    public Map<String, Object> textOf(Long id) {
        FileInfo info = require(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", info.getId());
        m.put("originName", info.getOriginName());
        m.put("ext", info.getExt());
        m.put("text", info.getTextContent() == null ? "" : info.getTextContent());
        m.put("chars", info.getTextContent() == null ? 0 : info.getTextContent().length());
        m.put("textStatus", info.getTextStatus());
        m.put("textError", info.getTextError());
        m.put("extraction", extractionSummary(info));
        return m;
    }

    private java.util.Optional<DocumentIngestionService.Extraction> currentExtraction(FileInfo info) {
        if (info.getId() == null || !StringUtils.hasText(info.getStoreName())) return java.util.Optional.empty();
        return extractionStore.read(info.getId(), storageDir().resolve(info.getStoreName()), info.getTextContent());
    }

    private Map<String, Object> extractionSummary(FileInfo info) {
        return currentExtraction(info).map(DocumentExtractionStore::summary).orElseGet(DocumentExtractionStore::notProcessed);
    }

    private DocumentScanReset scanResetFiles(FileInfo info) {
        try { return DocumentScanReset.inspect(storageDir(), info.getId()); }
        catch (IOException failed) { throw new IllegalStateException("无法读取本资料的扫描结果", failed); }
    }

    private String scanResetRevision(FileInfo info, DocumentScanReset disk, String published, String candidate) {
        boolean legacy = StringUtils.hasText(info.getTextContent()) || info.getExtractedAt() != null
                || info.getTextStatus() != null && !Set.of("pending", "not_processed").contains(info.getTextStatus());
        if (!legacy && published == null && candidate == null && disk.stamp().isEmpty()) return null;
        Path source = storageDir().resolve(info.getStoreName());
        String sourceStamp;
        try {
            var attrs = Files.readAttributes(source, java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            sourceStamp = attrs.size() + ":" + attrs.lastModifiedTime() + ":" + attrs.fileKey();
        } catch (java.nio.file.NoSuchFileException absent) {
            sourceStamp = "missing";
        } catch (IOException failed) {
            throw new IllegalStateException("无法读取原件版本", failed);
        }
        return sha256Hex(info.getId() + "\n" + info.getStoreName() + "\n" + sourceStamp + "\n" + info.getTextStatus() + "\n"
                + info.getExtractedAt() + "\n" + (published == null ? sha256Hex(java.util.Objects.toString(info.getTextContent(), "")) : published)
                + "\n" + candidate + "\n" + disk.stamp());
    }

    @Transactional
    public Map<String,Object> resetScanResults(Long id, String expectedRevision) {
        if (expectedRevision == null || !expectedRevision.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("请先加载需要清除的扫描结果");
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请等待当前任务完成");
        boolean releaseAfterTransaction = false;
        try {
            var info = require(id);
            var disk = scanResetFiles(info);
            var current = currentExtraction(info).map(this::markdownRevision).orElse(null);
            var path = storageDir().resolve(info.getStoreName());
            var pending = extractionStore.readPendingScan(id, path).map(this::markdownRevision).orElse(null);
            if (!expectedRevision.equals(scanResetRevision(info, disk, current, pending)))
                throw new IllegalStateException("扫描结果已变化，请刷新后重新确认清除");
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()
                    && org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override public void afterCompletion(int status) {
                                try { finishScanReset(disk, status == STATUS_COMMITTED, id); }
                                finally { lock.unlock(); }
                            }
                        });
                releaseAfterTransaction = true;
            }
            boolean success = false;
            try {
                disk.stage();
                if (fileInfoMapper.resetScanResults(id) != 1) throw new IllegalStateException("资料已变化，请重新加载");
                kbChunkMapper.deleteBySource("file", id);
                publishChanged(info.getCategoryId());
                success = true;
                return Map.of("reset", true);
            } catch (IOException failed) {
                throw new IllegalStateException("无法清除本资料的扫描结果", failed);
            } finally {
                if (!releaseAfterTransaction) finishScanReset(disk, success, id);
            }
        } finally { if (!releaseAfterTransaction) lock.unlock(); }
    }

    private static void finishScanReset(DocumentScanReset disk, boolean committed, Long id) {
        try {
            if (committed) disk.discard();
            else disk.restore();
        } catch (IOException failed) {
            if (!committed) throw new IllegalStateException("无法恢复清除前的扫描结果", failed);
            log.warn("资料 #{} 扫描结果已清除，临时目录清理失败", id, failed);
        }
    }

    /** The complete report includes rejected candidates for review, while text_content contains accepted evidence only. */
    public Object extractionOf(Long id) {
        FileInfo info = require(id);
        var pending = extractionStore.readPendingScan(id, storageDir().resolve(info.getStoreName()));
        Object current = currentExtraction(info).<Object>map(value -> value).orElseGet(DocumentExtractionStore::notProcessed);
        if (pending.isEmpty()) return current;
        Map<String, Object> result = new com.fasterxml.jackson.databind.ObjectMapper().convertValue(current,
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
        result.put("pendingUpgrade", true);
        result.put("scanProgress", DocumentExtractionStore.summary(pending.get()));
        Map<String,Object> candidate = new com.fasterxml.jackson.databind.ObjectMapper().convertValue(pending.get(),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() { });
        candidate.put("assets", extractionStore.assets(id,storageDir().resolve(info.getStoreName()),pending.get()));
        candidate.put("artifactRevision",markdownRevision(pending.get()));
        result.put("scanCandidate", candidate);
        return result;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ReviewExtractionReport(@JsonUnwrapped DocumentIngestionService.Extraction extraction,
                                         String artifactRevision, List<DocumentExtractionStore.Asset> assets,
                                         DocumentMediaProcessor.LocalScanProgress localScanProgress,
                                         Boolean pendingUpgrade, Map<String, Object> scanProgress,
                                         ReviewExtractionReport scanCandidate, Map<String, Object> retrievalReview,
                                         String resetRevision) { }

    /** HTTP view adds revision pins and the source image manifest without copying the large report tree. */
    public Object extractionForReview(Long id) {
        FileInfo info = require(id);
        Path path = storageDir().resolve(info.getStoreName());
        var current = currentExtraction(info).orElse(null);
        var pending = extractionStore.readPendingScan(id, path).orElse(null);
        String pendingRevision = pending == null ? null : markdownRevision(pending);
        String currentRevision = current == null ? null : markdownRevision(current);
        String resetRevision = scanResetRevision(info, scanResetFiles(info), currentRevision, pendingRevision);
        var candidate = pending == null ? null : reviewReport(id, path, pending, pendingRevision, null, null, null, null,
                current == null ? null : publishedFormulaReviewItems(current, pending, pendingRevision));
        var progress = pending == null ? null : DocumentExtractionStore.summary(pending);
        if (current != null) return reviewReport(id, path, current, currentRevision, resetRevision, candidate == null ? null : true,
                progress, candidate, null);
        var result = DocumentExtractionStore.notProcessed();
        if (resetRevision != null) result.put("resetRevision", resetRevision);
        if (candidate != null) {
            result.put("pendingUpgrade", true);
            result.put("scanProgress", progress);
            result.put("scanCandidate", candidate);
        }
        return result;
    }

    private ReviewExtractionReport reviewReport(Long id, Path path, DocumentIngestionService.Extraction extraction,
            String revision, String resetRevision, Boolean pending, Map<String, Object> progress, ReviewExtractionReport candidate,
            Map<String, Object> retrievalReview) {
        var assets = extractionStore.assets(id, path, extraction);
        var report = DocumentCleaningStatus.currentReport(extraction, assetNames(assets)::contains);
        var localScan = DocumentMediaProcessor.localScanProgress(extraction);
        return new ReviewExtractionReport(withQualityReport(extraction, report), revision, assets,
                localScan.requested() ? localScan : null, pending, progress, candidate, retrievalReview, resetRevision);
    }

    private static DocumentIngestionService.Extraction withQualityReport(DocumentIngestionService.Extraction extraction,
            DocumentIngestionService.QualityReport report) {
        if (report == extraction.report()) return extraction;
        return new DocumentIngestionService.Extraction(extraction.status(), extraction.text(), extraction.chars(),
                extraction.error(), extraction.sourceSha256(), extraction.pipelineVersion(), extraction.pages(), report,
                extraction.markdown(), extraction.format());
    }

    private Map<String, Object> publishedFormulaReviewItems(DocumentIngestionService.Extraction published,
            DocumentIngestionService.Extraction candidate, String candidateRevision) {
        var plans = unpreservedFormulas(published, candidate);
        var groupSizes = plans.stream().map(FormulaRetention::coveringContent).filter(java.util.Objects::nonNull)
                .collect(Collectors.groupingBy(CoveringFormulaContent::groupKey, Collectors.counting()));
        return Map.of("candidateSourceRevision", candidate.sourceSha256(), "candidateArtifactRevision", candidateRevision,
                "publishedArtifactRevision", markdownRevision(published), "unpreservedFormulas",
                plans.stream().map(plan -> plan.item(groupSizes)).toList());
    }

    public boolean isCurrentMarkdown(Long id) {
        FileInfo info = require(id);
        return currentExtraction(info).filter(value -> "markdown".equals(value.format()) && currentPipelineFor(info, value)).isPresent();
    }

    public boolean prefersScan(Long id) { return documentTextService.prefersStructured(require(id).getExt()); }

    boolean supportsEpubImageScan(Long id) {
        return "epub".equalsIgnoreCase(require(id).getExt()) && mediaProcessor != null && mediaProcessor.epubImageOcrConfigured();
    }

    boolean supportsMigrationPageScan(Long id) {
        return documentTextService.supportsPageExtraction(require(id).getExt());
    }

    boolean hasUnfinishedCloudMigrationScan(Long id, CleaningMethod method) {
        FileInfo info = require(id);
        if (method == CleaningMethod.DEEPSEEK_OCR && !"pdf".equalsIgnoreCase(info.getExt())) return false;
        return currentExtraction(info).filter(value -> extractionMethod(value) == method
                && value.report().totalPages() > 0 && value.completedPages() < value.report().totalPages()).isPresent();
    }

    public boolean hasPendingScan(Long id) {
        FileInfo info = require(id);
        return extractionStore.readPendingScan(id, storageDir().resolve(info.getStoreName())).isPresent();
    }

    public boolean hasPendingLocalScan(Long id) {
        FileInfo info = require(id);
        return extractionStore.readPendingScan(id, storageDir().resolve(info.getStoreName())).filter(value -> !extractionMethod(value).cloud()).isPresent();
    }

    public boolean hasUnfinishedScan(Long id) {
        return currentExtraction(require(id)).filter(value -> DocumentIngestionService.STRUCTURED_PIPELINE_VERSION.equals(value.pipelineVersion())
                && value.completedPages() < value.report().totalPages()).isPresent();
    }

    private boolean currentPipelineFor(FileInfo info, DocumentIngestionService.Extraction extraction) {
        if (extractionMethod(extraction).cloud()) return true;
        return documentTextService.prefersStructured(info.getExt())
                ? DocumentIngestionService.STRUCTURED_PIPELINE_VERSION.equals(extraction.pipelineVersion())
                : DocumentIngestionService.isCurrentPipeline(extraction.pipelineVersion());
    }

    private void addPendingScan(Map<String, Object> detail, FileInfo info) {
        if (info.getId() == null || !StringUtils.hasText(info.getStoreName())) return;
        extractionStore.readPendingScan(info.getId(), storageDir().resolve(info.getStoreName())).ifPresent(candidate -> {
            detail.put("pendingUpgrade", true);
            detail.put("scanProgress", DocumentExtractionStore.summary(candidate));
        });
    }

    public Map<String,Object> markdownOf(Long id) {
        return markdownOf(id, "latest", null, null);
    }

    private record MarkdownSelection(String version, DocumentIngestionService.Extraction selected,
                                     DocumentIngestionService.Extraction published, DocumentIngestionService.Extraction candidate) { }

    public static final class MarkdownCandidateUnavailable extends IllegalStateException {
        MarkdownCandidateUnavailable() { super("新扫描版本已变化或已入库，请重新加载 Markdown"); }
    }

    private MarkdownSelection selectMarkdown(FileInfo info, String requestedVersion) {
        String version = requestedVersion == null || requestedVersion.isBlank() ? "latest" : requestedVersion;
        if (!Set.of("latest", "published", "candidate").contains(version))
            throw new IllegalArgumentException("Markdown 版本须为 latest、published 或 candidate");
        var published = currentExtraction(info).filter(value -> "markdown".equals(value.format())).orElse(null);
        var candidate = extractionStore.readPendingScan(info.getId(), storageDir().resolve(info.getStoreName()))
                .filter(value -> "markdown".equals(value.format())).orElse(null);
        if ("candidate".equals(version) && candidate == null)
            throw new MarkdownCandidateUnavailable();
        boolean showCandidate = !"published".equals(version) && candidate != null;
        return new MarkdownSelection(showCandidate ? "candidate" : "published", showCandidate ? candidate : published, published, candidate);
    }

    private String markdownRevision(DocumentIngestionService.Extraction extraction) {
        return extractionStore.artifactRevision(extraction);
    }

    private void verifyMarkdownRevision(DocumentIngestionService.Extraction extraction, String sourceRevision, String artifactRevision) {
        if (sourceRevision != null && !sourceRevision.equals(extraction.sourceSha256())
                || artifactRevision != null && !artifactRevision.equals(markdownRevision(extraction)))
            throw new IllegalStateException("扫描或核对结果已更新，请重新加载 Markdown 后操作");
    }

    private static boolean otherNeedsReview(DocumentIngestionService.Block block, Set<String> availableImages) {
        return DocumentCleaningStatus.otherNeedsReview(block, availableImages::contains);
    }

    private static Map<String,Object> markdownReviewSummary(DocumentIngestionService.Extraction extraction,
                                                           Set<String> availableImages) {
        var blocks = extraction.pages().stream().flatMap(page -> page.blocks().stream()).toList();
        long formulas = blocks.stream().filter(DocumentCleaningStatus::formulaNeedsReview).count();
        long others = blocks.stream().filter(block -> otherNeedsReview(block, availableImages)).count();
        var local = DocumentMediaProcessor.localScanProgress(extraction);
        if (local.requested()) others = Math.max(others, local.regions() - local.completed());
        boolean pictureOnly = extractionMethod(extraction).cloud() && "empty".equals(extraction.status())
                && blocks.stream().anyMatch(DocumentIngestionService::isRetainedVisionPicture);
        boolean complete = ("ok".equals(extraction.status()) || pictureOnly) && !extraction.report().truncated()
                && extraction.report().processedPages() == extraction.report().totalPages()
                && extraction.completedPages() == extraction.report().totalPages();
        return Map.of("formulaCount", formulas, "otherCount", others, "total", formulas + others, "complete", complete);
    }

    private static Set<String> assetNames(List<DocumentExtractionStore.Asset> assets) {
        return assets.stream().map(DocumentExtractionStore.Asset::name).collect(Collectors.toUnmodifiableSet());
    }

    private List<String> retrievalBlockers(FileInfo info, DocumentIngestionService.Extraction candidate, Map<String, Object> review,
                                          java.util.Optional<DocumentIngestionService.Extraction> published) {
        List<String> blockers = new ArrayList<>();
        if (!Boolean.TRUE.equals(review.get("complete"))) blockers.add("扫描尚未完整覆盖原件，请继续扫描并核对失败页");
        if (extractionMethod(candidate).cloud() && !StringUtils.hasText(candidate.text())) blockers.add("没有合格的检索正文，可阅读或下载原图");
        long formulas = ((Number)review.get("formulaCount")).longValue();
        if (formulas > 0) blockers.add("仍有 " + formulas + " 处公式待核对");
        if (published.isPresent() && losesReliableEvidence(info, candidate, true, published))
            blockers.add("新扫描尚未保留已有可靠公式或完整原文定位");
        return List.copyOf(blockers);
    }

    public Map<String,Object> markdownOf(Long id, String version, String sourceRevision, String artifactRevision) {
        return markdownOf(id, version, sourceRevision, artifactRevision, false);
    }

    public Map<String,Object> markdownOf(Long id, String version, String sourceRevision, String artifactRevision, boolean reader) {
        FileInfo info=require(id);
        var selection=selectMarkdown(info, version);
        var value=selection.selected();
        if (value == null) return DocumentExtractionStore.notProcessed();
        verifyMarkdownRevision(value, sourceRevision, artifactRevision);
        Map<String,Object> result=new LinkedHashMap<>(DocumentExtractionStore.summary(value));
        result.put("status","ok"); result.put("extractionStatus",value.status()); result.put("markdown",value.markdown());
        // Readable latest text and the persisted retrieval projection deliberately have separate identities.
        String indexedMarkdown = selection.published() == null ? "" : selection.published().text();
        if (reader) {
            result.put("indexedMarkdownChars", indexedMarkdown == null ? 0 : indexedMarkdown.length());
        } else {
            result.put("indexedMarkdown", indexedMarkdown);
            result.put("reviewMarkdown", value.text());
        }
        result.put("pages",value.pages());
        result.put("selectedVersion",selection.version());
        var revision = markdownRevision(value);
        result.put("artifactRevision", revision);
        result.put("candidateAvailable",selection.candidate()!=null);
        result.put("publishedAvailable",selection.published()!=null);
        result.put("pendingUpgrade",selection.candidate()!=null);
        result.put("retrievalVersion","published");
        Path path = storageDir().resolve(info.getStoreName());
        var assets = extractionStore.assets(id, path, value);
        var availableImages = assetNames(assets);
        result.put("report", DocumentCleaningStatus.currentReport(value, availableImages::contains));
        var review = markdownReviewSummary(value, availableImages);
        result.put("reviewSummary", review);
        Map<String,Object> retrieval = new LinkedHashMap<>();
        var candidate = selection.candidate();
        retrieval.put("required", candidate != null);
        if (candidate == null) {
            retrieval.put("canPublish", false);
            retrieval.put("blockers", List.of());
            retrieval.put("excludedOtherCount", 0);
        } else {
            var candidateReview = candidate == value ? review
                    : markdownReviewSummary(candidate, assetNames(extractionStore.assets(id, path, candidate)));
            var published = java.util.Optional.ofNullable(selection.published()).or(() -> currentExtraction(info));
            var blockers = retrievalBlockers(info, candidate, candidateReview, published);
            retrieval.put("canPublish", blockers.isEmpty());
            retrieval.put("blockers", blockers);
            retrieval.put("excludedOtherCount", candidateReview.get("otherCount"));
            retrieval.put("candidateArtifactRevision", candidate == value ? revision : markdownRevision(candidate));
            retrieval.put("candidateSourceRevision", candidate.sourceSha256());
            if (candidate == value && published.isPresent())
                retrieval.putAll(publishedFormulaReviewItems(published.get(), candidate, revision));
        }
        result.put("retrievalReview",retrieval);
        result.put("assets", assets);
        return result;
    }

    private static DocumentIngestionService.Extraction requireMarkdown(MarkdownSelection selection) {
        if (selection.selected()==null) throw new IllegalArgumentException("尚无当前版本的结构化 Markdown，请先重新抽取");
        return selection.selected();
    }

    public byte[] markdownBytes(Long id) {
        return markdownBytes(id,"latest",null,null);
    }

    public byte[] markdownBytes(Long id,String version,String sourceRevision,String artifactRevision) {
        var extraction=requireMarkdown(selectMarkdown(require(id),version));
        verifyMarkdownRevision(extraction,sourceRevision,artifactRevision);
        return extraction.markdown().getBytes(StandardCharsets.UTF_8);
    }

    public byte[] markdownAsset(Long id,String hash,String sourceRevision) {
        FileInfo info=require(id);
        Path path=storageDir().resolve(info.getStoreName());
        var published=currentExtraction(info).filter(value -> "markdown".equals(value.format()) && value.sourceSha256().equals(sourceRevision));
        var pending=extractionStore.readPendingScan(id,path).filter(value -> value.sourceSha256().equals(sourceRevision));
        if (published.isEmpty() && pending.isEmpty()) throw new IllegalArgumentException("来源版本已变化，请重新加载 Markdown");
        if (published.isPresent()) try { return extractionStore.asset(id,path,published.get(),hash); }
        catch (IOException | IllegalArgumentException ignored) { }
        if (pending.isPresent()) try { return extractionStore.asset(id,path,pending.get(),hash); }
        catch (IOException | IllegalArgumentException ignored) { }
        throw new IllegalArgumentException("原图资产无法读取，请重新处理该资料");
    }

    /** Portable export: relative image references resolve inside the ZIP without external requests. */
    public byte[] markdownBundle(Long id) {
        return markdownBundle(id,"latest",null,null);
    }

    public byte[] markdownBundle(Long id,String version,String sourceRevision,String artifactRevision) {
        var bundle=streamMarkdownBundle(id,version,sourceRevision,artifactRevision);
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try { bundle.writeTo(bytes); }
        catch(IOException failed) { throw new IllegalStateException("Markdown 打包失败：请检查资料衍生文件",failed); }
        return bytes.toByteArray();
    }

    public StreamingResponseBody streamMarkdownBundle(Long id,String version,String sourceRevision,String artifactRevision) {
        FileInfo info=require(id); var extraction=requireMarkdown(selectMarkdown(info,version));
        verifyMarkdownRevision(extraction,sourceRevision,artifactRevision);
        Path source=storageDir().resolve(info.getStoreName());
        List<DocumentExtractionStore.Asset> assets;
        try {
            assets=extractionStore.exportAssets(id,source,extraction);
        } catch(IOException failed) { throw new IllegalStateException("Markdown 打包失败：图片资产可能缺失或损坏，请重新处理该资料",failed); }
        return output -> {
            try(var zip=new java.util.zip.ZipOutputStream(output,StandardCharsets.UTF_8)) {
                zip.putNextEntry(new java.util.zip.ZipEntry("document.md"));
                var markdown=new OutputStreamWriter(zip,StandardCharsets.UTF_8);
                markdown.write(extraction.markdown()); markdown.flush(); zip.closeEntry();
                zip.putNextEntry(new java.util.zip.ZipEntry("locations.json"));
                new com.fasterxml.jackson.databind.ObjectMapper().writer()
                        .without(com.fasterxml.jackson.core.JsonGenerator.Feature.AUTO_CLOSE_TARGET).writeValue(zip,extraction);
                zip.closeEntry();
                for(var asset:assets) {
                    zip.putNextEntry(new java.util.zip.ZipEntry(asset.name()));
                    extractionStore.writeExportAsset(id,source,asset,zip);
                    zip.closeEntry();
                }
            }
        };
    }

    public List<DocumentExtractionStore.SourceLocation> sourceLocations(Long id, String text) {
        return sourceLocations(id, text, "");
    }

    public List<DocumentExtractionStore.SourceLocation> sourceLocations(Long id, String text, String question) {
        if (text == null || text.isBlank()) return List.of();
        FileInfo info = fileInfoMapper.selectById(id);
        if (info == null) return List.of();
        return currentExtraction(info).map(value -> DocumentExtractionStore.locate(value, text, question)).orElseGet(List::of);
    }

    /** Render evidence on demand from the verified report's physical coordinates and original file. */
    public byte[] extractionBlockImage(Long id, int pageNumber, String blockId, String sourceRevision,
                                      String version, String artifactRevision) {
        return extractionBlockCrop(id, pageNumber, blockId, sourceRevision, version, artifactRevision).png();
    }

    /** Use the same physical coordinates for the editor, preview, and recognition. */
    public FormulaCropRegion formulaCropRegion(Long id, FormulaCropRequest request) {
        var ref = formulaCropRef(request);
        FileInfo info = require(id);
        var report = blockRecognitionReport(info, request.version(), request.sourceRevision(), request.artifactRevision());
        Path source = storageDir().resolve(info.getStoreName());
        var location = editableFormulaCropLocation(info, report, ref);
        return currentFormulaCropRegion(info, source, report, request.version(), location);
    }

    private FormulaCropRegion currentFormulaCropRegion(FileInfo info, Path source, DocumentIngestionService.Extraction report,
                                                       String version, ReviewCropLocation location) {
        var page = location.page();
        var block = location.block();
        if (!hasExactRecognitionArea(page, block.rect())
                && manualFormulaArea(info.getId(), source, report, version, page, block) == null)
            return new FormulaCropRegion(null, page.width(), page.height(), page.coordinateUnit(), false, true, null);
        return formulaCropRegion(page, block, reviewBlockCrop(info, source, report, version, location, true));
    }

    public FormulaCropRegion saveFormulaCropRegion(Long id, FormulaCropRequest request) {
        var ref = formulaCropRef(request);
        FileInfo info = require(id);
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请稍后调整裁图");
        try {
            var report = blockRecognitionReport(info, request.version(), request.sourceRevision(), request.artifactRevision());
            Path source = storageDir().resolve(info.getStoreName());
            var location = editableFormulaCropLocation(info, report, ref);
            var page = location.page();
            if (!hasExactRecognitionArea(page, request.rect()))
                throw new IllegalArgumentException("裁图必须是原文页内的有效区域");
            if (request.expectedCropRevision() != null) {
                var previous = currentFormulaCropRegion(info, source, report, request.version(), location);
                if (!request.expectedCropRevision().equals(java.util.Objects.toString(previous.cropRevision(), "")))
                    throw new BlockRecognitionRevisionChanged("截图范围已更新，请重新打开原文后调整");
            }
            double[] rect = request.rect().clone();
            var crop = renderManualFormulaCrop(info, source, page, rect);
            extractionStore.saveManualFormulaCrop(id, source, request.version(), ref.page(), ref.blockId(),
                    new DocumentExtractionStore.ManualFormulaCrop(report.sourceSha256(),
                            blockRecognitionFingerprint(page, location.block()), rect));
            return formulaCropRegion(page, location.block(), crop);
        } catch (IOException failed) {
            throw new IllegalStateException("无法保存调整后的裁图，请重试", failed);
        } finally { lock.unlock(); }
    }

    private static BlockRecognitionRef formulaCropRef(FormulaCropRequest request) {
        var ref = request == null ? null : new BlockRecognitionRef(request.page(), request.blockId());
        if (!validBlockRecognitionRef(ref)) throw new IllegalArgumentException("裁图标识无效，请刷新清洗报告");
        return ref;
    }

    private static ReviewCropLocation editableFormulaCropLocation(FileInfo info, DocumentIngestionService.Extraction report,
                                                                   BlockRecognitionRef ref) {
        var location = reviewCropLocation(report, ref);
        var page = location.page();
        if (!hasPhysicalBlockCrop(String.valueOf(info.getExt()).toLowerCase(Locale.ROOT), page)
                || !Double.isFinite(page.width()) || !Double.isFinite(page.height()) || page.width() <= 0 || page.height() <= 0
                || !"formula".equals(location.block().type()))
            throw new IllegalArgumentException("这个内容块没有可调整的原文公式裁图");
        DocumentBlockReview.requireContentBlock(location.block());
        return location;
    }

    private static FormulaCropRegion formulaCropRegion(DocumentIngestionService.Page page, DocumentIngestionService.Block block,
                                                       BlockCrop crop) {
        String revision = sha256Hex(blockRecognitionFingerprint(page, block) + "\n" + crop.manual() + "\n" + Arrays.toString(crop.rect()));
        return new FormulaCropRegion(crop.rect(), page.width(), page.height(), page.coordinateUnit(), crop.manual(),
                crop.possibleClipping(), revision);
    }

    public BlockCrop extractionBlockCrop(Long id, int pageNumber, String blockId, String sourceRevision,
                                         String version, String artifactRevision) {
        return extractionBlockCrop(id, pageNumber, blockId, sourceRevision, version, artifactRevision, false);
    }

    public BlockCrop extractionBlockCrop(Long id, int pageNumber, String blockId, String sourceRevision,
                                         String version, String artifactRevision, boolean exact) {
        if (pageNumber < 1 || !StringUtils.hasText(blockId) || blockId.length() > 250
                || sourceRevision == null || !sourceRevision.matches("[a-fA-F0-9]{64}"))
            throw new IllegalArgumentException("原文区域标识无效，请重新打开清洗报告");
        FileInfo info = require(id);
        Path source = storageDir().resolve(info.getStoreName());
        var extraction = switch (String.valueOf(version)) {
            case "published" -> currentExtraction(info);
            case "candidate" -> extractionStore.readPendingScan(id, source);
            default -> throw new IllegalArgumentException("请指定已发布或待审核的清洗结果");
        };
        var report = extraction.orElseThrow(() -> new IllegalStateException("清洗结果已变化，请重新加载后查看原文"));
        verifyMarkdownRevision(report, sourceRevision, artifactRevision);
        var pages = report.pages().stream().filter(item -> item.page() == pageNumber).limit(2).toList();
        if (pages.size() != 1) throw new IllegalArgumentException("清洗结果中无法唯一定位该原文页");
        var page = pages.getFirst();
        var blocks = page.blocks().stream().filter(item -> blockId.equals(item.id()) && item.page() == pageNumber).limit(2).toList();
        if (blocks.size() != 1) throw new IllegalArgumentException("清洗结果中无法唯一定位该内容块，请重新加载清洗报告");
        return reviewBlockCrop(info, source, report, version, new ReviewCropLocation(page, blocks.getFirst()), exact);
    }

    private BlockCrop reviewBlockCrop(FileInfo info, Path source, DocumentIngestionService.Extraction report, String version,
                                      ReviewCropLocation location, boolean exact) {
        var block = location.block();
        var page = location.page();
        if (!"formula".equals(block.type()))
            return new BlockCrop(physicalBlockCrop(info, source, page, block.rect(), exact), false, false, false);
        double[] manual = manualFormulaArea(info.getId(), source, report, version, page, block);
        if (manual != null) return renderManualFormulaCrop(info, source, page, manual);
        double[] area = block.rect();
        if (!hasExactRecognitionArea(page, area)) {
            if (exact) throw new IncompleteFormulaCrop();
            return new BlockCrop(physicalBlockCrop(info, source, page, area, false), true, true, false);
        }
        var alternate = alternateFormulaPage(info, source, report, version, page);
        double[] recovered = recoveredFormulaArea(info, source, alternate, page, block, area);
        double[] bounds = recovered == null ? area : recovered;
        byte[] png = physicalBlockCrop(info, source, page, bounds, true);
        if (!DocumentMediaAssets.formulaTouchesCropBoundary(png))
            return new BlockCrop(png, true, false, recovered != null, bounds, false);

        double[] padded = paddedFormulaArea(page, block, alternate, bounds);
        if (!Arrays.equals(bounds, padded)) {
            byte[] retry = physicalBlockCrop(info, source, page, padded, true);
            if (!DocumentMediaAssets.formulaTouchesCropBoundary(retry))
                return new BlockCrop(retry, true, false, recovered != null, padded, false);
        }
        return new BlockCrop(png, true, true, recovered != null, bounds, false);
    }

    private static BlockCrop renderManualFormulaCrop(FileInfo info, Path source, DocumentIngestionService.Page page, double[] rect) {
        byte[] png = physicalBlockCrop(info, source, page, rect, true);
        return new BlockCrop(png, true, DocumentMediaAssets.formulaTouchesCropBoundary(png), false, rect, true);
    }

    private record AlternateFormulaPage(DocumentIngestionService.Extraction report, DocumentIngestionService.Page page) { }

    private AlternateFormulaPage alternateFormulaPage(FileInfo info, Path source, DocumentIngestionService.Extraction report,
                                                      String version, DocumentIngestionService.Page page) {
        var alternate = "candidate".equals(version) ? currentExtraction(info) : extractionStore.readPendingScan(info.getId(), source);
        if (alternate.isEmpty() || !report.sourceSha256().equals(alternate.get().sourceSha256())) return null;
        var other = alternate.get();
        var pages = other.pages().stream().filter(item -> item.page() == page.page()).limit(2).toList();
        if (pages.size() != 1) return null;
        var otherPage = pages.getFirst();
        if (!java.util.Objects.equals(otherPage.coordinateUnit(), page.coordinateUnit())
                || !Double.isFinite(otherPage.width()) || !Double.isFinite(otherPage.height())
                || Math.abs(otherPage.width() - page.width()) > 0.5 || Math.abs(otherPage.height() - page.height()) > 0.5)
            return null;
        return new AlternateFormulaPage(other, otherPage);
    }

    private double[] recoveredFormulaArea(FileInfo info, Path source, AlternateFormulaPage alternate,
                                           DocumentIngestionService.Page page, DocumentIngestionService.Block block, double[] area) {
        if (alternate == null) return null;
        double[] match = null;
        for (var candidate : alternate.page().blocks()) {
            double[] nearby = candidate.rect();
            if (candidate.page() != page.page() || !hasExactRecognitionArea(page, nearby) || !extendsFormulaRow(area, nearby)) continue;
            boolean reliableFormula = "formula".equals(candidate.type()) && candidate.indexed()
                    && ("recognized".equals(candidate.latexStatus()) || "restored".equals(candidate.latexStatus()));
            boolean reliableVisual = DocumentBlockReview.isFigure(candidate) && candidate.indexed() && block.id().equals(candidate.id())
                    && verifiedReviewAsset(info.getId(), source, alternate.report(), candidate) != null;
            if (!reliableFormula && !reliableVisual) continue;
            if (match != null) return null;
            match = nearby;
        }
        return match;
    }

    private static double[] paddedFormulaArea(DocumentIngestionService.Page page, DocumentIngestionService.Block formula,
                                               AlternateFormulaPage alternate, double[] area) {
        boolean pdf = "pt".equals(page.coordinateUnit());
        double padding = pdf ? 6 : 24;
        double clearance = pdf ? 1 : 4;
        double[] proposed = {Math.max(0, area[0] - padding), Math.max(0, area[1] - padding),
                Math.min(page.width(), area[2] + padding), Math.min(page.height(), area[3] + padding)};
        double[] padded = proposed.clone();
        limitFormulaPadding(page, formula, page.blocks(), area, proposed, padded, clearance);
        if (alternate != null)
            limitFormulaPadding(page, formula, alternate.page().blocks(), area, proposed, padded, clearance);
        return padded;
    }

    private static void limitFormulaPadding(DocumentIngestionService.Page page, DocumentIngestionService.Block formula,
                                            List<DocumentIngestionService.Block> blocks, double[] area, double[] proposed,
                                            double[] padded, double clearance) {
        for (var neighbor : blocks) {
            if (neighbor == formula || neighbor.page() != page.page()) continue;
            double[] box = neighbor.rect();
            if (!hasExactRecognitionArea(page, box) || box[0] - clearance >= proposed[2] || box[2] + clearance <= proposed[0]
                    || box[1] - clearance >= proposed[3] || box[3] + clearance <= proposed[1]) continue;
            // Move only added edges back from nearby content, keeping the original region intact.
            if (box[0] < area[0]) padded[0] = Math.min(area[0], Math.max(padded[0], box[2] + clearance));
            if (box[1] < area[1]) padded[1] = Math.min(area[1], Math.max(padded[1], box[3] + clearance));
            if (box[2] > area[2]) padded[2] = Math.max(area[2], Math.min(padded[2], box[0] - clearance));
            if (box[3] > area[3]) padded[3] = Math.max(area[3], Math.min(padded[3], box[1] - clearance));
        }
    }

    private static boolean extendsFormulaRow(double[] input, double[] nearby) {
        double width = input[2] - input[0], height = input[3] - input[1];
        double otherWidth = nearby[2] - nearby[0], otherHeight = nearby[3] - nearby[1];
        double shorter = Math.min(height, otherHeight);
        double verticalOverlap = Math.min(input[3], nearby[3]) - Math.max(input[1], nearby[1]);
        double centerDifference = Math.abs(input[1] + input[3] - nearby[1] - nearby[3]) / 2;
        double horizontalTolerance = Math.min(width * 0.05, 6);
        return otherWidth >= width * 1.15 && otherWidth <= width * 3
                && nearby[0] <= input[0] + horizontalTolerance && nearby[2] >= input[2] - horizontalTolerance
                && verticalOverlap >= shorter * 0.75 && centerDifference <= shorter * 0.25
                && Math.max(height, otherHeight) <= shorter * 1.45;
    }

    private static byte[] physicalBlockCrop(FileInfo info, Path source, DocumentIngestionService.Page page, double[] rect,
                                            boolean exact) {
        String ext = String.valueOf(info.getExt()).toLowerCase(Locale.ROOT);
        if (!hasPhysicalBlockCrop(ext, page)) throw new IllegalArgumentException("这份资料没有可用于裁图的物理页坐标，请查看原件");
        double[] area = exact ? exactRecognitionArea(page, rect) : reviewCropArea(page, rect);
        try {
            if ("pdf".equals(ext)) {
                try (PDDocument document = Loader.loadPDF(source.toFile())) {
                    if (page.page() > document.getNumberOfPages()) throw new IllegalArgumentException("页码超出原文范围");
                    return DocumentMediaAssets.pdfPng(document, page.page(), area);
                }
            }
            return DocumentMediaAssets.rasterPng(source, page.page() - 1, area);
        } catch (IOException | IndexOutOfBoundsException invalid) {
            throw new IllegalStateException("无法裁出原文区域，请打开原文页核对", invalid);
        }
    }

    private static final Set<String> RASTER_IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "tif", "tiff", "bmp", "gif", "webp");

    private static boolean hasPhysicalBlockCrop(String ext, DocumentIngestionService.Page page) {
        return "pdf".equals(ext) && "pt".equals(page.coordinateUnit())
                || RASTER_IMAGE_EXTENSIONS.contains(ext) && "px".equals(page.coordinateUnit());
    }

    private static double[] reviewCropArea(DocumentIngestionService.Page page, double[] rect) {
        double width = page.width(), height = page.height();
        if (!Double.isFinite(width) || !Double.isFinite(height) || width <= 0 || height <= 0
                || rect == null || rect.length != 4 || !java.util.Arrays.stream(rect).allMatch(Double::isFinite))
            throw new IllegalArgumentException("该内容块没有有效的原文区域，请打开原文页核对");
        double left = Math.max(0, rect[0]), top = Math.max(0, rect[1]);
        double right = Math.min(width, rect[2]), bottom = Math.min(height, rect[3]);
        if (right <= left || bottom <= top)
            throw new IllegalArgumentException("该内容块的位置超出原文页，请打开原文页核对");
        double horizontal = "pt".equals(page.coordinateUnit()) ? 12 : 18;
        double vertical = "pt".equals(page.coordinateUnit()) ? 6 : 10;
        return new double[]{Math.max(0, left - horizontal), Math.max(0, top - vertical),
                Math.min(width, right + horizontal), Math.min(height, bottom + vertical)};
    }

    /** Decode the exact raster frame used by OCR; browser GIF animation/EXIF rotation must not move its coordinates. */
    public byte[] extractionPageImage(Long id, int page) {
        return extractionPageImage(id, page, null);
    }

    public byte[] extractionPageImage(Long id, int page, String sourceRevision) {
        FileInfo info = require(id);
        String ext = String.valueOf(info.getExt()).toLowerCase(Locale.ROOT);
        if (sourceRevision != null && (!sourceRevision.matches("[a-fA-F0-9]{64}") || currentExtraction(info)
                .filter(value -> value.sourceSha256().equalsIgnoreCase(sourceRevision))
                .or(() -> extractionStore.readPendingScan(id,storageDir().resolve(info.getStoreName()))
                        .filter(value -> value.sourceSha256().equalsIgnoreCase(sourceRevision))).isEmpty()))
            throw new IllegalArgumentException("来源版本已变化，请重新加载抽取报告");
        Path source = storageDir().resolve(info.getStoreName());
        if ("pdf".equals(ext)) {
            if (sourceRevision == null || page < 1) throw new IllegalArgumentException("缺少可核验的 PDF 原文页");
            return extractionPdfPageImage(source, page);
        }
        if (!RASTER_IMAGE_EXTENSIONS.contains(ext) || page < 1)
            throw new IllegalArgumentException("请选择支持的原文页");
        try (var input = ImageIO.createImageInputStream(source.toFile())) {
            if (input == null || Files.size(source) > 64L * 1024 * 1024) throw new IllegalArgumentException("图片缺失或超出处理范围");
            var decoders = ImageIO.getImageReaders(input);
            if (!decoders.hasNext()) throw new IllegalArgumentException("当前图像格式不能生成原文预览");
            var decoder = decoders.next();
            try {
                decoder.setInput(input, false, true);
                if (page > decoder.getNumImages(true)) throw new IllegalArgumentException("图片页码超出范围");
                int width = decoder.getWidth(page - 1), height = decoder.getHeight(page - 1);
                if (width < 1 || height < 1 || (long) width * height > 12_000_000)
                    throw new IllegalArgumentException("原图页超过 1200 万像素预览上限");
                BufferedImage bitmap = decoder.read(page - 1);
                try {
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    if (!ImageIO.write(bitmap, "png", output)) throw new IOException("原图编码失败");
                    return output.toByteArray();
                } finally { bitmap.flush(); }
            } finally { decoder.dispose(); }
        } catch (IOException invalid) { throw new IllegalArgumentException("无法读取原图页，请下载原文件核对"); }
    }

    private static byte[] extractionPdfPageImage(Path source, int page) {
        try (PDDocument report = Loader.loadPDF(source.toFile())) {
            if (page > report.getNumberOfPages()) throw new IllegalArgumentException("页码超出原文范围");
            var box = report.getPage(page - 1).getCropBox();
            double side = Math.max(box.getWidth(), box.getHeight());
            if (!Double.isFinite(side) || side <= 0) throw new IllegalArgumentException("PDF 原文页尺寸无效");
            var bitmap = new PDFRenderer(report).renderImage(page - 1, (float) Math.min(2, 1440 / side));
            try (var output = new ByteArrayOutputStream()) {
                if (!ImageIO.write(bitmap, "png", output)) throw new IOException("原文页图像编码失败");
                return output.toByteArray();
            } finally { bitmap.flush(); }
        } catch (IOException invalid) {
            throw new IllegalArgumentException("无法生成 PDF 原文页预览，请打开原件核对", invalid);
        }
    }

    /**
     * 排版还原后的正文（阅读器「抽取正文」用）。
     *
     * <p>与 {@link #textOf} 的分工：textOf 给的是**检索层实际用的那份纯文本**（一行一段、两栏交错），
     * 这里给的是**按坐标重建过版面的结构化正文**（标题/作者/章节/段落/列表/脚注，按页返回），
     * PDF 从字形坐标还原，Word 从 OOXML 结构还原，Markdown 保留原有 LaTeX。
     */
    public Map<String, Object> layoutOf(Long id) {
        FileInfo info = require(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", info.getId());
        m.put("ext", info.getExt() == null ? "" : info.getExt());
        m.put("textStatus", info.getTextStatus() == null ? "" : info.getTextStatus());
        var extraction = currentExtraction(info);
        if (extraction.isPresent()) {
            var value = extraction.get();
            Map<String, PdfLayoutExtractor.Block> recognized = readingFormulaCandidates(info, value);
            m.put("extraction", DocumentExtractionStore.summary(value));
            m.put("status", value.pages().isEmpty() ? value.status() : "ok");
            m.put("error", value.error());
            m.put("chars", value.chars());
            m.put("pageCount", value.report().totalPages());
            m.put("pages", value.pages().stream().map(page -> {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("page", page.page()); item.put("columns", 1); item.put("label",page.label());
                item.put("width", page.width()); item.put("height", page.height()); item.put("method", page.method());
                item.put("blocks", page.blocks().stream().filter(block -> block.indexed() || Set.of("figure","formula").contains(block.type())
                        || Set.of("non_text", "uncertain_formula").contains(block.quality())).map(block -> {
                    Map<String, Object> b = new LinkedHashMap<>();
                    b.put("id", block.id()); b.put("type", block.type());
                    b.put("text", block.cleanText()); b.put("rawText", block.rawText()); b.put("cleanText", block.cleanText());
                    b.put("page", block.page()); b.put("rect", block.rect());
                    b.put("width", block.width()); b.put("height", block.height());
                    b.put("level", block.level()); b.put("src", block.src());
                    b.put("presentation",block.presentation());
                    b.put("confidence", block.confidence()); b.put("quality", block.quality()); b.put("indexed", block.indexed());
                    b.put("start", block.start()); b.put("end", block.end());
                    b.put("markdown", block.markdown()); b.put("markdownStart", block.markdownStart()); b.put("markdownEnd", block.markdownEnd());
                    var formula = recognized.get(page.page() + ":" + block.id());
                    b.put("latex", formula == null ? block.latex() : formula.latex());
                    b.put("latexStatus", formula == null ? block.latexStatus() : formula.latexStatus());
                    b.put("latexMessage", formula == null ? block.latexMessage() : formula.latexMessage());
                    return b;
                }).toList());
                return item;
            }).toList());
            return m;
        }
        String ext = info.getExt() == null ? "" : info.getExt().toLowerCase(Locale.ROOT);
        if (!Set.of("pdf", "docx", "docm", "md", "markdown").contains(ext)) {
            m.put("status", "unsupported");
            m.put("error", "该格式使用分段正文阅读");
            m.put("pages", List.of());
            m.put("chars", 0);
            m.put("pageCount", 0);
            return m;
        }
        Path path = storageDir().resolve(info.getStoreName());
        if (!Files.exists(path)) {
            m.put("status", "missing");
            m.put("error", "文件已丢失: " + info.getStoreName());
            m.put("pages", List.of());
            m.put("chars", 0);
            m.put("pageCount", 0);
            return m;
        }
        // 版面还原要逐页重建几何（PDF 从字形坐标、Word 从 OOXML），还可能带上公式识别 —— 秒级起步，
        // 而它只是"把已经上传的文件再看一遍"。按「文件内容版本 + 公式识别结果版本」缓存，见 layoutCachePath。
        Map<String, Object> cached = readLayoutCache(id, path);
        if (cached != null) {
            // 元信息是"活的"：id/ext/textStatus 每次按当前行回填，缓存里只认版面那几项
            cached.put("id", info.getId());
            cached.put("ext", info.getExt() == null ? "" : info.getExt());
            cached.put("textStatus", info.getTextStatus() == null ? "" : info.getTextStatus());
            return cached;
        }
        PdfLayoutExtractor.Layout layout;
        try {
            if ("pdf".equals(ext)) {
                layout = pdfLayoutExtractor.extract(path);
                layout = withRecognizedFormulas(id, path, layout);
            }
            else if ("docx".equals(ext) || "docm".equals(ext)) layout = wordLayoutExtractor.extract(path);
            else {
                DocumentTextService.Extracted extracted = documentTextService.extract(path, ext, Files.size(path));
                if (!DocumentTextService.STATUS_OK.equals(extracted.status())) {
                    layout = new PdfLayoutExtractor.Layout(extracted.status(), extracted.error(), List.of(), 0, 0);
                } else layout = textMathLayout.extract(extracted.text());
            }
        } catch (Exception e) {
            log.warn("结构化正文抽取失败: {} - {}", info.getId(), e.toString());
            layout = new PdfLayoutExtractor.Layout("failed", e.getMessage(), List.of(), 0, 0);
        }
        m.put("status", layout.status());
        m.put("error", layout.error());
        m.put("pages", layout.pages());
        m.put("chars", layout.chars());
        m.put("pageCount", layout.pageCount());
        writeLayoutCache(id, path, m);
        return m;
    }

    /** Reader-only formula confirmations remain visible after ingestion, without rewriting indexed evidence. */
    private Map<String, PdfLayoutExtractor.Block> readingFormulaCandidates(FileInfo info, DocumentIngestionService.Extraction extraction) {
        if (!"pdf".equalsIgnoreCase(info.getExt())) return Map.of();
        Path directory = formulaRecognitionCacheDirectory(info.getId());
        if (!Files.isDirectory(directory) || !StringUtils.hasText(extraction.sourceSha256())) return Map.of();
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        Map<String, PdfLayoutExtractor.Block> result = new LinkedHashMap<>();
        for (var page : extraction.pages()) for (var block : page.blocks()) {
            // Derived formulas can share their parent's image and coordinates. A region cache belongs to the parent.
            if (!"formula".equals(block.type()) || block.rect() == null || block.id().contains("-vision-formula-")) continue;
            var original = new PdfLayoutExtractor.Block(block.type(), block.rawText(), block.level(), block.src(),
                    block.page(), block.rect(), block.latex(), block.latexStatus(), block.latexMessage());
            var cached = withRecognizedFormula(directory, extraction.sourceSha256(), page.page(), original, json);
            if (cached != original) result.put(page.page() + ":" + block.id(), cached);
        }
        return result;
    }

    /**
     * 「抽取正文」的结果缓存文件（`uploads/.derived/{id}/layout-{revision}-{formulaStamp}.json`）。
     *
     * <p>键里两段都必要：<b>revision</b> 来自文件内容（大小 + mtime 的哈希，见 {@link #sourceRevision}），
     * 换一份文件或重传同名文件都**不会**复用旧版面；<b>formulaStamp</b> 是公式识别缓存目录里最新的
     * 修改时间 —— 公式识别是异步补上的，识别结果晚到时要重算，不能把"还没识别的版本"缓存成最终结果。
     *
     * <p>目录沿用公式识别那套 `.derived/{id}/`：删除资料时一起清掉，不会留孤儿文件。
     */
    private Path layoutCachePath(Long id, Path source) {
        long formulaStamp = 0L;
        Path formulaDir = storageDir().resolve(".derived").resolve(String.valueOf(id)).resolve("formula-ocr");
        if (Files.isDirectory(formulaDir)) {
            try (var files = Files.list(formulaDir)) {
                for (Path f : (Iterable<Path>) files::iterator) {
                    try {
                        formulaStamp = Math.max(formulaStamp, Files.getLastModifiedTime(f).toMillis());
                    } catch (IOException ignored) {
                        // 单个文件读不到时间戳就当它不存在
                    }
                }
            } catch (IOException e) {
                log.warn("公式识别缓存目录读取失败，本次按无识别结果处理: {}", e.toString());
            }
        }
        return storageDir().resolve(".derived").resolve(String.valueOf(id))
                .resolve("layout-" + sourceRevision(source) + "-" + formulaStamp + ".json");
    }

    /** 分段翻译 + **落盘缓存**（阅读器用）。真正翻译由调用方以 supplier 传进来。
     *
     * <p>为什么必须缓存：对照阅读时同一段会被反复选中（来回翻页、切模式、重开阅读器），
     * 每选一次就调一次模型 = 白花 token；译文又是确定性任务，同一段输入结果稳定。
     * 缓存键 = 「目标语言 + 原文 + 译文身份（档案/模型）」的哈希，落在
     * `uploads/.derived/{id}/translate/`（与版面/公式缓存同一处，删资料时一起清）。
     *
     * <p>键里带译文身份的意义：换了「阅读器翻译」的档案就自动重译，不会拿旧模型的译文糊弄。
     * 返回体多一个 `cached` 字段，界面想知道这次有没有花钱可以看它。
     *
     * <p>翻译器用 supplier 注入而不是构造器依赖：这个类的构造器被好几个测试直接 new，
     * 为一个缓存再牵一条依赖会把它们全改一遍 —— 代价不值得。
     */
    public Map<String, Object> translateCached(Long id, String text, String targetLang, String identity,
                                              java.util.function.Supplier<Map<String, Object>> compute) {
        String src = text == null ? "" : text;
        String lang = (targetLang == null || targetLang.isBlank()) ? "简体中文" : targetLang.trim();
        String key = sha256Hex(src + "\u0000" + lang + "\u0000" + (identity == null ? "" : identity));
        Path cache = storageDir().resolve(".derived").resolve(String.valueOf(id)).resolve("translate").resolve(key + ".json");
        if (Files.isRegularFile(cache)) {
            try {
                Map<String, Object> hit = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                        cache.toFile(),
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                hit.put("cached", true);
                return hit;
            } catch (Exception e) {
                log.warn("译文缓存读取失败，改为重译: {} - {}", cache, e.toString());
            }
        }
        Map<String, Object> out = compute.get();
        try {
            Files.createDirectories(cache.getParent());
            new com.fasterxml.jackson.databind.ObjectMapper().writeValue(cache.toFile(), out);
        } catch (Exception e) {
            log.warn("译文缓存写入失败（不影响本次结果）: {} - {}", cache, e.toString());
        }
        out.put("cached", false);
        return out;
    }

    /** 文本的 SHA-256 十六进制（缓存键只用它，不落原文） */
    private static String sha256Hex(String text) {
        try {
            byte[] bytes = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    /** 读版面缓存；缺失或解析失败都返回 null（→ 上层重算，缓存问题绝不影响阅读） */
    private Map<String, Object> readLayoutCache(Long id, Path source) {
        Path cache = layoutCachePath(id, source);
        if (!Files.isRegularFile(cache)) return null;
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                    cache.toFile(),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.warn("版面缓存读取失败，改为重算: {} - {}", cache, e.toString());
            return null;
        }
    }

    /** 写版面缓存；失败只记日志（这次读取照样返回新算的结果） */
    private void writeLayoutCache(Long id, Path source, Map<String, Object> layout) {
        Path cache = layoutCachePath(id, source);
        try {
            Files.createDirectories(cache.getParent());
            new com.fasterxml.jackson.databind.ObjectMapper().writeValue(cache.toFile(), layout);
        } catch (Exception e) {
            log.warn("版面缓存写入失败（不影响本次结果）: {} - {}", cache, e.toString());
        }
    }

    /** 渲染插图的分辨率：150 够看清图里的字，单页位图也就 8MB 左右，不至于把内存吃掉 */
    private static final float FIGURE_DPI = 150f;
    private static final float FORMULA_DPI = 300f;
    private static final long MAX_FORMULA_PIXELS = 5_000_000;

    /** Render only the selected formula into a high-resolution canvas, rather than a full-page bitmap. */
    public byte[] formulaImage(Long id, int pageNo, double[] rect) {
        validateFormulaRect(pageNo, rect);
        FileInfo info = require(id);
        if (!"pdf".equalsIgnoreCase(info.getExt())) throw new IllegalArgumentException("公式原图识别目前支持 PDF");
        Path source = storageDir().resolve(info.getStoreName());
        double scale = FORMULA_DPI / 72.0;
        try (PDDocument doc = Loader.loadPDF(source.toFile())) {
            if (pageNo > doc.getNumberOfPages()) throw new IllegalArgumentException("页码超出原文范围");
            var box = doc.getPage(pageNo - 1).getCropBox();
            boolean sideways = Math.floorMod(doc.getPage(pageNo - 1).getRotation(), 180) != 0;
            double pageWidth = sideways ? box.getHeight() : box.getWidth();
            double pageHeight = sideways ? box.getWidth() : box.getHeight();
            // Preserve tiny subscript glyphs and equation numbers at the edges of the detected block.
            int left = Math.max(0, (int) Math.floor((rect[0] - 2) * scale));
            int top = Math.max(0, (int) Math.floor((rect[1] - 2) * scale));
            int right = (int) Math.min(Math.ceil(pageWidth * scale), Math.ceil((rect[2] + 2) * scale));
            int bottom = (int) Math.min(Math.ceil(pageHeight * scale), Math.ceil((rect[3] + 2) * scale));
            int width = right - left, height = bottom - top;
            if (width <= 0 || height <= 0) throw new IllegalArgumentException("公式区域位于页面之外");
            if ((long) width * height > MAX_FORMULA_PIXELS)
                throw new IllegalArgumentException("识别区域过大，请缩小到单个公式");
            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = image.createGraphics();
            try {
                graphics.setColor(Color.WHITE);
                graphics.setBackground(Color.WHITE);
                graphics.fillRect(0, 0, width, height);
                graphics.translate(-left, -top);
                new PDFRenderer(doc).renderPageToGraphics(pageNo - 1, graphics, (float) scale, (float) scale);
            } finally { graphics.dispose(); }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ImageIO.write(image, "png", bytes);
            return bytes.toByteArray();
        } catch (IllegalArgumentException e) { throw e; }
        catch (IOException e) { throw new IllegalStateException("公式原图渲染失败，请查看原文", e); }
    }

    /** Source content, page and geometry determine cache identity; replacing a file never reuses an old result. */
    public String formulaRecognitionKey(Long id, int pageNo, double[] rect) {
        validateFormulaRect(pageNo, rect);
        FileInfo info = require(id);
        if (!"pdf".equalsIgnoreCase(info.getExt())) throw new IllegalArgumentException("公式原图识别目前支持 PDF");
        return formulaKey(sourceRevision(storageDir().resolve(info.getStoreName())), pageNo, rect);
    }

    public Path formulaRecognitionCachePath(Long id, String key) {
        if (id == null || id < 1 || key == null || !key.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("公式缓存标识无效");
        return formulaRecognitionCacheDirectory(id).resolve(key + ".json");
    }

    private Path formulaRecognitionCacheDirectory(Long id) {
        return storageDir().resolve(".derived").resolve(String.valueOf(id)).resolve("formula-ocr");
    }

    private static void validateFormulaRect(int pageNo, double[] rect) {
        if (pageNo < 1 || rect == null || rect.length != 4
                || !java.util.Arrays.stream(rect).allMatch(Double::isFinite)
                || rect[2] <= rect[0] || rect[3] <= rect[1]
                || java.util.Arrays.stream(rect).anyMatch(value -> Math.abs(value) > 100_000))
            throw new IllegalArgumentException("公式区域不合法");
    }

    private static String sourceRevision(Path path) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(path)) {
                byte[] buffer = new byte[16_384];
                for (int count; (count = input.read(buffer)) >= 0;) if (count > 0) digest.update(buffer, 0, count);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) { throw new IllegalStateException("无法读取公式原文件", e); }
    }

    private static String formulaKey(String revision, int page, double[] rect) {
        String value = "formula-image-v1:" + revision + ":" + page;
        for (double coordinate : rect) value += ":" + Double.toHexString(coordinate);
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private PdfLayoutExtractor.Layout withRecognizedFormulas(Long id, Path source, PdfLayoutExtractor.Layout layout) {
        if (layout.pages().stream().noneMatch(page -> page.blocks().stream().anyMatch(block -> "formula".equals(block.type())))) return layout;
        Path directory = formulaRecognitionCacheDirectory(id);
        if (!Files.isDirectory(directory)) return layout;
        String revision = sourceRevision(source);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        List<PdfLayoutExtractor.PageLayout> pages = new ArrayList<>();
        for (var page : layout.pages()) {
            List<PdfLayoutExtractor.Block> blocks = new ArrayList<>();
            for (var block : page.blocks())
                blocks.add(withRecognizedFormula(directory, revision, page.page(), block, json));
            pages.add(new PdfLayoutExtractor.PageLayout(page.page(), page.columns(), blocks));
        }
        return new PdfLayoutExtractor.Layout(layout.status(), layout.error(), pages, layout.chars(), layout.pageCount());
    }

    private PdfLayoutExtractor.Block withRecognizedFormula(Path directory, String revision, int page,
                                                           PdfLayoutExtractor.Block block, com.fasterxml.jackson.databind.ObjectMapper json) {
        if (!"formula".equals(block.type()) || block.rect() == null) return block;
        Path cached = directory.resolve(formulaKey(revision, page, block.rect()) + ".json");
        try {
            if (Files.isRegularFile(cached) && Files.size(cached) <= 65_536) {
                var saved = json.readTree(cached.toFile());
                String latex = saved.path("latex").asText("");
                String status = saved.path("status").asText("");
                if (!latex.isBlank() && latex.length() <= 12_000 && Set.of("recognized", "partial").contains(status)) {
                    String description = "视觉模型 " + saved.path("profile").asText("") + " / "
                            + saved.path("model").asText("") + " 识别（已缓存），请核对原图。"
                            + saved.path("message").asText("");
                    return new PdfLayoutExtractor.Block(block.type(), block.text(), block.level(), block.src(),
                            block.page(), block.rect(), latex, status, description);
                }
            }
        } catch (Exception e) { log.debug("忽略不可用公式识别缓存: {}", cached.getFileName()); }
        return block;
    }

    /**
     * 「抽取正文」里的插图：把 PDF 那一页渲染出来，**只裁那块图**，返回 PNG 字节。
     *
     * <p>为什么裁而不是整页截：论文的图与正文是排在一起的，整页截图会把两栏正文也塞进图里。
     * 位置来自 {@link PdfLayoutExtractor#figureRect}（单位正方形经 CTM 变换后的包围盒），
     * 所以这里只要按 {@code dpi/72} 缩放裁一刀。
     *
     * <p>裁出来的图缓存到 {@code uploads/.derived/<fileId>/p<页>-<序号>.png}：
     * 翻页来回滚动时不会再渲染一遍（渲染一页 150dpi 要几十毫秒，滚动时很显眼）。
     */
    public byte[] pageImage(Long id, int pageNo, int idx) {
        int[] rect = rectOf(id, pageNo, idx);
        return cropPng(id, pageNo, "f" + idx, rect);
    }

    /**
     * 按**任意区域**裁一页（pt，左上角原点、y 向下）：公式块用这个。
     *
     * <p>公式的 LaTeX 还原保留原图作为对照，无法确定的结构也能按原图阅读。
     */
    public byte[] pageImageRect(Long id, int pageNo, double x0, double y0, double x1, double y1) {
        if (!Double.isFinite(x0) || !Double.isFinite(y0) || !Double.isFinite(x1) || !Double.isFinite(y1)
                || x1 <= x0 || y1 <= y0 || pageNo < 1) {
            throw new IllegalArgumentException("裁剪区域不合法");
        }
        double s = FIGURE_DPI / 72.0;
        int left = (int) Math.floor(x0 * s), top = (int) Math.floor(y0 * s);
        int right = (int) Math.ceil(x1 * s), bottom = (int) Math.ceil(y1 * s);
        int[] rect = {left, top, right - left, bottom - top};
        // 使用实际像素边界，避免两个不同小数坐标共享缓存；v2 不复用旧的裁剪图。
        String key = "v2-r" + left + "_" + top + "_" + right + "_" + bottom;
        return cropPng(id, pageNo, key, rect);
    }

    /** 插图：位置来自 {@link PdfLayoutExtractor#figureRect} */
    private int[] rectOf(Long id, int pageNo, int idx) {
        FileInfo info = require(id);
        Path src = storageDir().resolve(info.getStoreName());
        if (!Files.exists(src)) {
            throw new IllegalStateException("文件已丢失: " + info.getStoreName());
        }
        int[] rect = pdfLayoutExtractor.figureRect(src, pageNo, idx, FIGURE_DPI);
        if (rect == null) {
            throw new IllegalArgumentException("第 " + pageNo + " 页没有第 " + idx + " 张插图");
        }
        return rect;
    }

    /**
     * 渲染该页 → 按 {@code rect}（px）裁一刀 → PNG（带缓存）。
     * <p>缓存到 {@code uploads/.derived/<fileId>/p<页>-<key>.png}：公式与插图共用这一套，
     * 翻页来回滚动时不会再渲染一遍（渲染一页 150dpi 要几十毫秒，滚动时很显眼）。
     */
    private byte[] cropPng(Long id, int pageNo, String key, int[] rect) {
        FileInfo info = require(id);
        String ext = info.getExt() == null ? "" : info.getExt().toLowerCase(Locale.ROOT);
        if (!"pdf".equals(ext)) {
            throw new IllegalArgumentException("只有 PDF 才能按区域裁剪");
        }
        Path src = storageDir().resolve(info.getStoreName());
        if (!Files.exists(src)) {
            throw new IllegalStateException("文件已丢失: " + info.getStoreName());
        }
        Path cache = storageDir().resolve(".derived").resolve(String.valueOf(id))
                .resolve("p" + pageNo + "-" + key + ".png");
        try {
            if (Files.exists(cache)) {
                return Files.readAllBytes(cache);
            }
            byte[] png;
            try (PDDocument doc = Loader.loadPDF(src.toFile())) {
                if (pageNo < 1 || pageNo > doc.getNumberOfPages()) {
                    throw new IllegalArgumentException("页码超出原文范围");
                }
                BufferedImage full = new PDFRenderer(doc)
                        .renderImageWithDPI(pageNo - 1, FIGURE_DPI, ImageType.RGB);
                int x = Math.max(0, rect[0]);
                int y = Math.max(0, rect[1]);
                int right = (int) Math.min((long) rect[0] + rect[2], full.getWidth());
                int bottom = (int) Math.min((long) rect[1] + rect[3], full.getHeight());
                int w = right - x;
                int h = bottom - y;
                if (w <= 0 || h <= 0) {
                    throw new IllegalArgumentException("裁剪区域位于页面之外");
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ImageIO.write(full.getSubimage(x, y, w, h), "png", out);
                png = out.toByteArray();
            }
            Files.createDirectories(cache.getParent());
            Files.write(cache, png, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            return png;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("区域渲染失败: " + e.getMessage(), e);
        }
    }

    /** 统一检索用的轻量列表（正文为截断片段） */
    public List<Map<String, Object>> searchFiles(String kw, int limit) {        return fileInfoMapper.searchFiles(kw == null ? "" : kw.trim(), limit);
    }

    /** 自动召回候选（最近 N 条，正文截断） */
    public List<Map<String, Object>> retrievalScan(int limit) {
        return fileInfoMapper.retrievalScan(limit);
    }

    /**
     * 自动召回候选（**按检索词先过滤**）。
     * <p>传入词表时用整列 LIKE 先筛（召回不被"只取前 2000 字"限制），词表为空时退化为"最近 N 条"。
     */
    public List<Map<String, Object>> retrievalCandidates(List<String> terms, int limit) {
        if (terms == null || terms.isEmpty()) {
            return retrievalScan(limit);
        }
        return fileInfoMapper.retrievalScanByTerms(terms, limit);
    }

/**
     * 保存阅读位置（页码 / 缩放 / 阅读模式）。
     * <p><b>故意不触发 publishChanged</b>：翻个页不是"知识变更"，没必要让增量索引与 wiki 跟着跑。
     */
    public Map<String, Object> saveReadingState(Long id, Integer page, java.math.BigDecimal scale, String mode) {
        FileInfo info = require(id);
        info.setReadPage(page);
        info.setReadScale(scale);
        info.setReadMode(StringUtils.hasText(mode) ? mode.trim() : null);
        fileInfoMapper.updateById(info);
        return Map.of("ok", true, "page", page == null ? 0 : page,
                "scale", scale == null ? 0 : scale, "mode", info.getReadMode() == null ? "" : info.getReadMode());
    }
    /** 下载/内联打开的结果载体 */
    public DownloadItem download(Long id) {
        FileInfo info = id == null ? null : fileInfoMapper.downloadNames(id);
        if (info == null) throw new IllegalArgumentException("资料不存在: " + id);
        Path path = storageDir().resolve(info.getStoreName());
        if (!Files.exists(path)) {
            throw new IllegalStateException("文件已丢失: " + info.getStoreName());
        }
        String encodedName = URLEncoder.encode(info.getOriginName(), StandardCharsets.UTF_8)
                .replace("+", "%20");
        return new DownloadItem(new FileSystemResource(path), encodedName, info.getOriginName(),
                mediaTypeOf(info.getOriginName()));
    }

    /**
     * 删除资料：删数据库记录，磁盘文件**移进回收站**（不是直接删掉）。
     *
     * <p>为什么不是真删：删资料是不可逆操作，而误删的代价很大 —— 实测踩过：
     * 一条 14MB 的 PDF 被误删后，正文虽然还在知识库里，**原文件本身再也拿不回来**。
     * 回收站给一次后悔的机会：文件改名为 {@code <storeName>.deleted-<时间戳>} 移到
     * {@code uploads/.trash/} 下，恢复只需把它移回上一级目录（storeName 就是原名，
     * 记录已删所以不会同名冲突）。
     *
     * <p>不做自动清理：什么时候清由人来定 —— 自动删"超过 N 天"的文件，
     * 等于把"后悔窗口"偷偷关掉，与这里的目的相反。要清理直接删 {@code uploads/.trash/} 即可。
     */
    @Transactional
    public void delete(Long id) {
        var lock = extractionLocks.computeIfAbsent(id, unused -> new java.util.concurrent.locks.ReentrantLock());
        if (!lock.tryLock()) throw new IllegalStateException("该资料正在处理，请等待当前任务完成");
        try { moveToTrash(id); }
        finally { lock.unlock(); }
    }

    private void moveToTrash(Long id) {
        FileInfo info = require(id);
        fileInfoMapper.deleteById(id);
        Path file = storageDir().resolve(info.getStoreName());
        try {
            if (Files.exists(file)) {
                Path trash = storageDir().resolve(TRASH_DIR);
                Files.createDirectories(trash);
                Path target = trash.resolve(info.getStoreName()
                        + ".deleted-" + System.currentTimeMillis());
                Files.move(file, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                log.info("资料 #{} 已移入回收站: {}（恢复：移回 {}/ 即可）", id, target.getFileName(), TRASH_DIR);
            }
        } catch (IOException e) {
            log.warn("移入回收站失败(记录已删): {}", info.getStoreName(), e);
        }
        publishChanged(info.getCategoryId());
    }

    /** 回收站目录名（相对上传目录）：删除的资料放这里，便于人工恢复 */
    public static final String TRASH_DIR = ".trash";

    /** 列出回收站里的文件（供界面/排查用；按修改时间倒序） */
    public List<Map<String, Object>> trash() {
        Path dir = storageDir().resolve(TRASH_DIR);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (var stream = Files.list(dir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .sorted((a, b) -> {
                        try {
                            return Files.getLastModifiedTime(b).compareTo(Files.getLastModifiedTime(a));
                        } catch (IOException e) {
                            return 0;
                        }
                    })
                    .map(p -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("name", p.getFileName().toString());
                        try {
                            m.put("size", Files.size(p));
                            m.put("deletedAt", Files.getLastModifiedTime(p).toInstant().toString());
                        } catch (IOException e) {
                            m.put("size", 0L);
                        }
                        return m;
                    })
                    .toList();
        } catch (IOException e) {
            log.warn("读取回收站失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** 列表用的字段（**不含正文**：正文列是 MEDIUMTEXT，列表永远不需要它） */
    public Map<String, Object> toMap(FileInfo info) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", info.getId());
        m.put("originName", info.getOriginName());
        m.put("size", info.getSize() == null ? 0L : info.getSize());
        m.put("ext", info.getExt() == null ? "" : info.getExt());
        m.put("categoryId", info.getCategoryId() == null ? 0L : info.getCategoryId());
        m.put("summary", info.getSummary() == null ? "" : info.getSummary());
        m.put("textStatus", info.getTextStatus() == null ? "" : info.getTextStatus());
        m.put("textChars", info.getTextChars() == null ? 0 : info.getTextChars());
        m.put("textError", info.getTextError() == null ? "" : info.getTextError());
        m.put("extractedAt", info.getExtractedAt() == null ? "" : info.getExtractedAt().toString());
        m.put("createdAt", info.getCreatedAt() == null ? "" : info.getCreatedAt().toString());
        // 阅读位置：阅读器打开时从这里恢复（只存页码/缩放/模式，不存滚动像素）
        m.put("readPage", info.getReadPage());
        m.put("readScale", info.getReadScale());
        m.put("readMode", info.getReadMode());
        m.put("folderId", info.getFolderId());
        return m;
    }

    private String categoryNameOf(Long categoryId) {
        if (categoryId == null || categoryId <= 0) {
            return "";
        }
        org.dyh.learnhub.entity.Category c = categoryMapper.selectById(categoryId);
        return c == null || c.getName() == null ? "" : c.getName();
    }

    private static String extOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 && dot < name.length() - 1 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    /**
     * 按扩展名推断 Content-Type。
     * <p>内联阅读时必须给对，否则 PDF 会被浏览器当成二进制下载 —— 用户点"打开"只会得到一个下载框。
     * 认不出的一律当二进制：宁可不渲染，也不要拿一个错的类型去猜。
     */
    private static MediaType mediaTypeOf(String name) {
        return switch (extOf(name == null ? "" : name)) {
            case "pdf" -> MediaType.APPLICATION_PDF;
            case "epub" -> MediaType.parseMediaType("application/epub+zip");
            case "png" -> MediaType.IMAGE_PNG;
            case "jpg", "jpeg" -> MediaType.IMAGE_JPEG;
            case "gif" -> MediaType.IMAGE_GIF;
            case "webp" -> MediaType.parseMediaType("image/webp");
            case "svg" -> MediaType.parseMediaType("image/svg+xml");
            case "txt", "log", "csv", "tsv", "md", "markdown", "json", "xml", "yml", "yaml" ->
                    new MediaType("text", "plain", StandardCharsets.UTF_8);
            case "html", "htm" -> MediaType.TEXT_HTML;
            case "mp4" -> MediaType.parseMediaType("video/mp4");
            case "mp3" -> MediaType.parseMediaType("audio/mpeg");
            default -> MediaType.APPLICATION_OCTET_STREAM;
        };
    }

    /**
     * @param mediaType 按扩展名推断的类型：**内联阅读时必须给对**，否则 PDF 会被当成二进制下载
     */
    public record DownloadItem(Resource resource, String encodedName, String originName,
                               MediaType mediaType) {
    }
}
