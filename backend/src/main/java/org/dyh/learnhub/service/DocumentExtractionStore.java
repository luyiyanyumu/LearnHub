package org.dyh.learnhub.service;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Version-bound provenance is stored with the uploads, so existing backup/delete lifecycles cover it. */
@Service
public class DocumentExtractionStore {
    // Reports are local, versioned files. Allow a full extraction field to reach the Java String size limit.
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxStringLength(Integer.MAX_VALUE).build()).build());
    private record Saved(String sourceSha256, String textSha256, DocumentIngestionService.Extraction extraction, String markdownFile) { }
    private record SavedScanProgress(long sourceSize, long sourceModified, Map<String,Object> summary) { }
    public record Coverage(int totalPages, int processedPages, boolean partial, boolean truncated, Integer completedPages,
                           List<DocumentExtractionLimits.Reason> limitReasons) { }
    private record ParsedCoverage(Coverage coverage, boolean mayClearPartial) { }
    private record CachedCoverage(BasicFileAttributes attributes, String textDigest, Coverage coverage,
                                  boolean checksAssets, FileTime assetsModified) {
        boolean matches(BasicFileAttributes current, String expectedDigest) {
            return textDigest.equals(expectedDigest) && sameFile(attributes, current);
        }
    }
    private record CachedPendingSummary(BasicFileAttributes attributes, Map<String,Object> summary) { }
    private static final long CACHE_REPORT_BYTES = 48L * 1024 * 1024;
    private static final int CACHE_REPORT_COUNT = 8;
    private static final long MAX_ASSET_BYTES = 8L * 1024 * 1024;
    private record FileStamp(long size, FileTime modified, FileTime changed, Object fileKey, String digest) { }
    private static final class CachedArtifact {
        final Path source;
        final FileStamp sourceStamp;
        final FileStamp reportStamp;
        final Path markdown;
        final FileStamp markdownStamp;
        final String textDigest;
        final DocumentIngestionService.Extraction extraction;
        private String revision;
        private Set<String> assets;

        CachedArtifact(Path source, FileStamp sourceStamp, FileStamp reportStamp, Path markdown, FileStamp markdownStamp,
                       String textDigest, DocumentIngestionService.Extraction extraction) {
            this.source = source;
            this.sourceStamp = sourceStamp;
            this.reportStamp = reportStamp;
            this.markdown = markdown;
            this.markdownStamp = markdownStamp;
            this.textDigest = textDigest;
            this.extraction = extraction;
        }

        synchronized String revision() {
            if (revision == null) revision = encodeRevision(extraction);
            return revision;
        }

        synchronized Set<String> assets() {
            if (assets == null) assets = Collections.unmodifiableSet(collectAssetHashes(extraction));
            return assets;
        }
    }
    private final LinkedHashMap<Path, CachedArtifact> artifacts = new LinkedHashMap<>(CACHE_REPORT_COUNT, .75f, true);
    private long artifactBytes;
    private record VerifiedAsset(FileStamp stamp, Asset asset) { }
    private final Map<Path, VerifiedAsset> verifiedAssets = Collections.synchronizedMap(new LinkedHashMap<>(128, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Path, VerifiedAsset> eldest) { return size() > 4096; }
    });
    private final Map<Path, CachedCoverage> coverageCache = Collections.synchronizedMap(new LinkedHashMap<>(32, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Path, CachedCoverage> eldest) { return size() > 512; }
    });
    private final Map<Path, CachedPendingSummary> legacyPendingSummaries = Collections.synchronizedMap(new LinkedHashMap<>(8, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Path, CachedPendingSummary> eldest) { return size() > 32; }
    });
    public record Asset(String name, String sha256, long bytes, String mediaType) { }
    private static final java.util.regex.Pattern ASSET = java.util.regex.Pattern.compile("assets/([a-f0-9]{64})\\.png");

    public record SourceLocation(int page, double[] rect, double width, double height, String coordinateUnit,
                                 String blockId, Double confidence, String method, String sourceRevision, String pipelineVersion) {
        public SourceLocation(int page,double[] rect,double width,double height,String coordinateUnit,String blockId,
                              Double confidence,String method,String sourceRevision) {
            this(page,rect,width,height,coordinateUnit,blockId,confidence,method,sourceRevision,null);
        }
    }

    private static Path target(Path source, Long id) {
        if (id == null || id <= 0) throw new IllegalArgumentException("资料 ID 无效");
        return source.toAbsolutePath().getParent().resolve(".derived").resolve(id.toString()).resolve("ingestion.json");
    }

    private static boolean sameFile(BasicFileAttributes before, BasicFileAttributes after) {
        return before.size() == after.size() && before.lastModifiedTime().equals(after.lastModifiedTime())
                && Objects.equals(before.fileKey(), after.fileKey());
    }

    private static FileStamp stamp(Path path) throws IOException {
        return stamp(path, Long.MAX_VALUE);
    }

    private static FileStamp stamp(Path path, long maxBytes, LinkOption... options) throws IOException {
        if (path.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            try {
                var attributes = Files.readAttributes(path, "unix:size,lastModifiedTime,ctime,fileKey,isRegularFile", options);
                if (!Boolean.TRUE.equals(attributes.get("isRegularFile")) || (long) attributes.get("size") > maxBytes)
                    throw new IOException("抽取文件不可用");
                if (attributes.get("ctime") instanceof FileTime changed && attributes.get("fileKey") != null)
                    return new FileStamp((long) attributes.get("size"), (FileTime) attributes.get("lastModifiedTime"),
                            changed, attributes.get("fileKey"), null);
            } catch (UnsupportedOperationException | IllegalArgumentException unsupported) {
                // File providers may expose basic attributes without the Unix change time.
            }
        }
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, options);
        if (!attributes.isRegularFile() || attributes.size() > maxBytes) throw new IOException("抽取文件不可用");
        // Without a change time, a same-size overwrite could restore mtime and evade a stat-only check.
        return new FileStamp(attributes.size(), attributes.lastModifiedTime(), null, attributes.fileKey(), sha256(path));
    }

    private static String hash(Path path, FileStamp stamp) throws IOException {
        return stamp.digest() == null ? sha256(path) : stamp.digest();
    }

    private CachedArtifact cachedArtifact(Path path, Path source, FileStamp sourceStamp, FileStamp reportStamp,
                                           String textDigest) throws IOException {
        CachedArtifact cached;
        synchronized (artifacts) { cached = artifacts.get(path); }
        if (cached == null || !cached.source.equals(source) || !cached.sourceStamp.equals(sourceStamp)
                || !cached.reportStamp.equals(reportStamp) || !Objects.equals(cached.textDigest, textDigest)) return null;
        return cached.markdown == null || cached.markdownStamp.equals(stamp(cached.markdown)) ? cached : null;
    }

    private void rememberArtifact(Path path, CachedArtifact cached) {
        if (cached.reportStamp.size() > CACHE_REPORT_BYTES) {
            forgetArtifact(path);
            return;
        }
        synchronized (artifacts) {
            var previous = artifacts.put(path, cached);
            artifactBytes += cached.reportStamp.size() - (previous == null ? 0 : previous.reportStamp.size());
            while (artifactBytes > CACHE_REPORT_BYTES || artifacts.size() > CACHE_REPORT_COUNT) {
                var eldest = artifacts.pollFirstEntry();
                artifactBytes -= eldest.getValue().reportStamp.size();
            }
        }
    }

    private void forgetArtifact(Path path) {
        synchronized (artifacts) {
            var previous = artifacts.remove(path);
            if (previous != null) artifactBytes -= previous.reportStamp.size();
        }
    }

    private CachedArtifact cachedArtifact(DocumentIngestionService.Extraction extraction) {
        synchronized (artifacts) {
            for (var entry : artifacts.values()) if (entry.extraction == extraction) return entry;
        }
        return null;
    }

    // Persisted model snapshots are read-only; consumers clone coordinate arrays before altering geometry.
    private static DocumentIngestionService.Extraction readOnly(DocumentIngestionService.Extraction value) {
        var pages = value.pages().stream().map(page -> new DocumentIngestionService.Page(page.page(), page.width(), page.height(),
                page.coordinateUnit(), page.method(), List.copyOf(page.blocks()), page.label())).toList();
        var report = value.report();
        var immutableReport = new DocumentIngestionService.QualityReport(report.totalPages(), report.processedPages(), report.ocrPages(),
                report.rejectedPages(), report.meanConfidence(), List.copyOf(report.warnings()), report.truncated(), report.partial());
        return new DocumentIngestionService.Extraction(value.status(), value.text(), value.chars(), value.error(), value.sourceSha256(),
                value.pipelineVersion(), pages, immutableReport, value.markdown(), value.format());
    }

    private static boolean validOffsets(DocumentIngestionService.Extraction value) {
        int length = value.text() == null ? 0 : value.text().length();
        return value.pages().stream().flatMap(page -> page.blocks().stream()).noneMatch(block ->
                block.indexed() && (block.start() < 0 || block.end() <= block.start() || block.end() > length));
    }

    public void save(Long id, Path source, DocumentIngestionService.Extraction extraction) throws IOException {
        if (!sha256(source).equals(extraction.sourceSha256())) throw new IOException("原文件已变化，请重新抽取");
        String markdown = extraction.markdown() == null ? extraction.text() : extraction.markdown();
        String markdownFile = "document-" + digest(markdown) + ".md";
        Path directory = target(source, id).getParent();
        atomicWrite(directory.resolve(markdownFile), staged -> writeUtf8(Files.newOutputStream(staged), markdown));
        String textSha256 = digest(extraction.text());
        // Content-addressed reports allow the DB transaction to keep reading the old version until it commits.
        Path destination = directory.resolve("ingestion-" + textSha256 + ".json");
        atomicWrite(destination, staged -> {
            JSON.writeValue(staged.toFile(), new Saved(extraction.sourceSha256(), textSha256, extraction, markdownFile));
            if (Files.isRegularFile(destination) && Files.mismatch(destination, staged) != -1) {
                Path history=destination.resolveSibling("history-"+sha256(destination)+".json");
                if (!Files.exists(history)) atomicWrite(history, copy -> Files.copy(destination, copy, StandardCopyOption.REPLACE_EXISTING));
            }
        });
        coverageCache.remove(destination);
        forgetArtifact(destination);
    }

    static Path reportPath(Path source, Long id, String text) {
        return target(source, id).resolveSibling("ingestion-" + digest(text) + ".json");
    }

    /** A new scan generation is resumable without replacing the published text or its navigation report. */
    public void savePendingScan(Long id, Path source, DocumentIngestionService.Extraction extraction) throws IOException {
        if (!DocumentIngestionService.isCurrentStructuredPipeline(extraction.pipelineVersion())
                || !sha256(source).equals(extraction.sourceSha256())) throw new IOException("扫描候选不属于当前原件或模型版本");
        Path pending = target(source, id).resolveSibling("pending-scan.json");
        atomicWrite(pending, staged -> JSON.writeValue(staged.toFile(), extraction));
        forgetArtifact(pending);
        legacyPendingSummaries.remove(pending);
        var attributes = Files.readAttributes(source, BasicFileAttributes.class);
        atomicWrite(pending.resolveSibling("pending-scan-progress.json"), staged -> JSON.writeValue(staged.toFile(),
                new SavedScanProgress(attributes.size(), attributes.lastModifiedTime().toMillis(), summary(extraction))));
    }

    public Optional<DocumentIngestionService.Extraction> readPendingScan(Long id, Path source) {
        Path path = target(source, id).resolveSibling("pending-scan.json");
        try {
            FileStamp reportStamp = stamp(path);
            FileStamp sourceStamp = stamp(source);
            var cached = cachedArtifact(path, source, sourceStamp, reportStamp, null);
            if (cached != null) return Optional.of(cached.extraction);
            var extraction = JSON.readValue(path.toFile(), DocumentIngestionService.Extraction.class);
            if (!DocumentIngestionService.isCurrentStructuredPipeline(extraction.pipelineVersion())
                    || !hash(source, sourceStamp).equals(extraction.sourceSha256()) || !validOffsets(extraction)
                    || !reportStamp.equals(stamp(path)) || !sourceStamp.equals(stamp(source)))
                return Optional.empty();
            var immutable = readOnly(extraction);
            rememberArtifact(path, new CachedArtifact(source, sourceStamp, reportStamp, null, null, null, immutable));
            return Optional.of(immutable);
        } catch (Exception invalid) { return Optional.empty(); }
    }

    public void clearPendingScan(Long id, Path source) throws IOException {
        Path pending = target(source, id).resolveSibling("pending-scan.json");
        Files.deleteIfExists(pending);
        forgetArtifact(pending);
        legacyPendingSummaries.remove(pending);
        Files.deleteIfExists(pending.resolveSibling("pending-scan-progress.json"));
    }

    record ManualFormulaCrop(String sourceRevision, String blockFingerprint, double[] rect) { }

    private static Path manualFormulaCropPath(Long id, Path source, String version, int page, String blockId) {
        if (!"candidate".equals(version) && !"published".equals(version))
            throw new IllegalArgumentException("清洗结果版本无效");
        return target(source, id).getParent().resolve("formula-crops")
                .resolve(version + "-" + digest(page + "\n" + blockId) + ".json");
    }

    ManualFormulaCrop readManualFormulaCrop(Long id, Path source, String version, int page, String blockId) {
        Path path = manualFormulaCropPath(id, source, version, page, blockId);
        try {
            if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 4096) return null;
            return JSON.readValue(path.toFile(), ManualFormulaCrop.class);
        } catch (IOException invalid) {
            return null;
        }
    }

    void saveManualFormulaCrop(Long id, Path source, String version, int page, String blockId,
                               ManualFormulaCrop crop) throws IOException {
        atomicWrite(manualFormulaCropPath(id, source, version, page, blockId), staged -> JSON.writeValue(staged.toFile(), crop));
    }

    record PausedExtraction(DocumentIngestionService.Extraction extraction, boolean retainedPending) { }

    /** A paused raw batch is separate from both the published text and the scan awaiting review. */
    void savePausedExtraction(Long id, Path source, DocumentIngestionService.Extraction extraction,
                              boolean retainedPending) throws IOException {
        if (!DocumentIngestionService.isCurrentPipeline(extraction.pipelineVersion())
                || !validOffsets(extraction) || !sha256(source).equals(extraction.sourceSha256()))
            throw new IOException("暂停进度不属于当前原件或识别版本");
        atomicWrite(pausedPath(id, source), staged -> JSON.writeValue(staged.toFile(), new PausedExtraction(extraction, retainedPending)));
    }

    Optional<PausedExtraction> readPausedExtraction(Long id, Path source) {
        Path path = pausedPath(id, source);
        try {
            FileStamp saved = stamp(path);
            FileStamp original = stamp(source);
            var checkpoint = JSON.readValue(path.toFile(), PausedExtraction.class);
            var extraction = checkpoint.extraction();
            if (!DocumentIngestionService.isCurrentPipeline(extraction.pipelineVersion()) || !validOffsets(extraction)
                    || !hash(source, original).equals(extraction.sourceSha256())
                    || !saved.equals(stamp(path)) || !original.equals(stamp(source))) return Optional.empty();
            return Optional.of(new PausedExtraction(readOnly(extraction), checkpoint.retainedPending()));
        } catch (Exception unavailable) { return Optional.empty(); }
    }

    void clearPausedExtraction(Long id, Path source) throws IOException {
        Files.deleteIfExists(pausedPath(id, source));
    }

    private static Path pausedPath(Long id, Path source) {
        return target(source, id).resolveSibling("paused-extraction.json");
    }

    /** Lists only inspect a bounded progress record; full source verification still precedes every resume and review. */
    public Optional<Map<String,Object>> readPendingScanSummary(Long id, Path source) {
        Path path = target(source, id).resolveSibling("pending-scan-progress.json");
        Path pending = path.resolveSibling("pending-scan.json");
        try {
            if (!Files.isRegularFile(path) || Files.size(path) > 128_000
                    || !Files.isRegularFile(pending)) return Optional.empty();
            var saved = JSON.readValue(path.toFile(), SavedScanProgress.class);
            var attributes = Files.readAttributes(source, BasicFileAttributes.class);
            if (attributes.size() != saved.sourceSize() || attributes.lastModifiedTime().toMillis() != saved.sourceModified()
                    || !(saved.summary().get("pipelineVersion") instanceof String version)
                    || !DocumentIngestionService.isCurrentStructuredPipeline(version))
                return Optional.empty();
            Map<String,Object> result = saved.summary();
            if (!Boolean.TRUE.equals(result.get("canResumeCharacterLimit"))
                    && result.get("report") instanceof Map<?,?> report && report.get("warnings") instanceof List<?> warnings
                    && warnings.stream().anyMatch(warning -> warning instanceof String message && DocumentExtractionLimits.isDocumentCapacity(message))) {
                // Older progress records froze a false flag at the old capacity. Only those records need a full read.
                var pendingAttributes = Files.readAttributes(pending, BasicFileAttributes.class);
                var cached = legacyPendingSummaries.get(pending);
                if (cached != null && sameFile(cached.attributes(), pendingAttributes)) return Optional.of(cached.summary());
                var refreshed = readPendingScan(id, source).map(DocumentExtractionStore::summary);
                if (refreshed.isPresent()) {
                    result = refreshed.get();
                    legacyPendingSummaries.put(pending, new CachedPendingSummary(pendingAttributes, result));
                }
            }
            return Optional.of(result);
        } catch (Exception invalid) { return Optional.empty(); }
    }

    @FunctionalInterface
    private interface StagedWrite { void write(Path staged) throws IOException; }

    private static void atomicWrite(Path destination, StagedWrite write) throws IOException {
        Files.createDirectories(destination.getParent());
        Path staged = Files.createTempFile(destination.getParent(), "ingestion-", ".tmp");
        try {
            write.write(staged);
            try { Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(staged, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(staged); }
    }

    /** A report from another source revision or another indexed text is never used for navigation. */
    public Optional<DocumentIngestionService.Extraction> read(Long id, Path source, String indexedText) {
        String textSha256 = digest(indexedText);
        Path legacy = target(source, id);
        Path path = legacy.resolveSibling("ingestion-" + textSha256 + ".json");
        try {
            if (!Files.isRegularFile(path)) path = legacy; // Adopt the first OCR pipeline's report without rewriting it on GET.
            FileStamp reportStamp = stamp(path);
            FileStamp sourceStamp = stamp(source);
            var cached = cachedArtifact(path, source, sourceStamp, reportStamp, textSha256);
            if (cached != null) return Optional.of(cached.extraction);
            Saved saved = JSON.readValue(path.toFile(), Saved.class);
            if (saved.extraction() == null || !textSha256.equals(saved.textSha256())
                    || !hash(source, sourceStamp).equals(saved.sourceSha256())
                    || !saved.sourceSha256().equals(saved.extraction().sourceSha256()) || !validOffsets(saved.extraction()))
                return Optional.empty();
            Path md = null;
            FileStamp mdStamp = null;
            if (saved.markdownFile() != null) {
                if (!saved.markdownFile().matches("document-[a-f0-9]{64}\\.md")) return Optional.empty();
                md = path.resolveSibling(saved.markdownFile());
                mdStamp = stamp(md);
                String markdown = saved.extraction().markdown() == null ? saved.extraction().text() : saved.extraction().markdown();
                if (!hash(md, mdStamp).equals(digest(markdown)) || !mdStamp.equals(stamp(md)))
                    return Optional.empty();
            }
            if (!reportStamp.equals(stamp(path)) || !sourceStamp.equals(stamp(source))) return Optional.empty();
            var immutable = readOnly(saved.extraction());
            rememberArtifact(path, new CachedArtifact(source, sourceStamp, reportStamp, md, mdStamp, textSha256, immutable));
            return Optional.of(immutable);
        } catch (Exception invalid) { return Optional.empty(); }
    }

    /** Same SHA-256 as hashing the serialized extraction, without building a second full JSON byte array. */
    public String artifactRevision(DocumentIngestionService.Extraction extraction) {
        var cached = cachedArtifact(extraction);
        return cached == null ? encodeRevision(extraction) : cached.revision();
    }

    private static String encodeRevision(DocumentIngestionService.Extraction extraction) {
        MessageDigest hash = sha256Digest();
        try (var output = new DigestOutputStream(OutputStream.nullOutputStream(), hash)) { JSON.writeValue(output, extraction); }
        catch (IOException invalid) { throw new IllegalStateException("无法校验 Markdown 版本", invalid); }
        return HexFormat.of().formatHex(hash.digest());
    }

    /** List metadata only. Original bytes and Markdown are verified by the full reader, not during pagination. */
    Optional<Coverage> readCoverage(Long id, Path source, long expectedSize, String indexedText) {
        String expectedDigest = digest(indexedText);
        Path legacy = target(source, id);
        Path report = legacy.resolveSibling("ingestion-" + expectedDigest + ".json");
        if (!Files.isRegularFile(report)) report = legacy;
        try {
            var attrs = Files.readAttributes(report, BasicFileAttributes.class);
            if (!attrs.isRegularFile()) return Optional.empty();
            var original = Files.readAttributes(source, BasicFileAttributes.class);
            if (!original.isRegularFile() || (expectedSize > 0 && expectedSize != original.size())
                    || original.lastModifiedTime().compareTo(attrs.lastModifiedTime()) > 0) return Optional.empty();
            Path assets = report.resolveSibling("assets");
            var cached = coverageCache.get(report);
            if (cached != null && cached.matches(attrs, expectedDigest)
                    && (!cached.checksAssets() || Objects.equals(cached.assetsModified(), modifiedTime(assets))))
                return Optional.ofNullable(cached.coverage());
            ParsedCoverage parsed = parseCoverage(report, expectedDigest);
            if (parsed == null) return Optional.empty();
            Coverage coverage = parsed.coverage();
            FileTime assetsModified = parsed.mayClearPartial() ? modifiedTime(assets) : null;
            if (parsed.mayClearPartial()) {
                // Only legacy reports with a possibly stale flag need their blocks inspected on a cache miss.
                // Leave the source and the original report untouched, including its revision used by review requests.
                Saved saved = JSON.readValue(report.toFile(), Saved.class);
                if (expectedDigest.equals(saved.textSha256()) && saved.extraction() != null
                        && !currentReport(id, source, saved.extraction()).partial()) {
                    coverage = new Coverage(coverage.totalPages(), coverage.processedPages(), false,
                            coverage.truncated(), coverage.completedPages(), coverage.limitReasons());
                }
            }
            if (sameFile(attrs, Files.readAttributes(report, BasicFileAttributes.class)))
                coverageCache.put(report, new CachedCoverage(attrs, expectedDigest, coverage, parsed.mayClearPartial(), assetsModified));
            return Optional.ofNullable(coverage);
        } catch (IOException | RuntimeException invalid) { return Optional.empty(); }
    }

    private static FileTime modifiedTime(Path directory) {
        try { return Files.getLastModifiedTime(directory); }
        catch (IOException unavailable) { return null; }
    }

    DocumentIngestionService.QualityReport currentReport(Long id, Path source, DocumentIngestionService.Extraction extraction) {
        return DocumentCleaningStatus.currentReport(extraction, name -> {
            var matcher = ASSET.matcher(name);
            if (!matcher.matches()) return false;
            try {
                checkedAsset(id, source, matcher.group(1));
                return true;
            } catch (IOException unavailable) { return false; }
        });
    }

    private static ParsedCoverage parseCoverage(Path report, String expectedDigest) throws IOException {
        try (JsonParser parser = JSON.getFactory().createParser(report.toFile())) {
            if (parser.nextToken() != JsonToken.START_OBJECT) return null;
            boolean matchingText = false;
            ParsedCoverage coverage = null;
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = parser.currentName();
                parser.nextToken();
                if ("textSha256".equals(field)) {
                    if (!expectedDigest.equals(parser.getValueAsString())) return null;
                    matchingText = true;
                } else if ("extraction".equals(field) && parser.currentToken() == JsonToken.START_OBJECT) {
                    coverage = parseExtractionCoverage(parser, matchingText);
                } else parser.skipChildren();
                if (matchingText && coverage != null) return coverage;
            }
            return null;
        }
    }

    private static ParsedCoverage parseExtractionCoverage(JsonParser parser, boolean textAlreadyMatched) throws IOException {
        DocumentIngestionService.QualityReport quality = null;
        Integer completed = null;
        Set<Integer> completedLegacyPages = null;
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            String field = parser.currentName();
            parser.nextToken();
            if ("report".equals(field) && parser.currentToken() == JsonToken.START_OBJECT) {
                JsonNode report = JSON.readTree(parser);
                int total = report.path("totalPages").asInt(-1), processed = report.path("processedPages").asInt(-1);
                if (total >= 0 && processed >= 0 && processed <= total
                        && report.path("partial").isBoolean() && report.path("truncated").isBoolean()) {
                    List<String> warnings = new ArrayList<>();
                    report.path("warnings").forEach(warning -> {
                        if (warning.isTextual()) warnings.add(warning.textValue());
                    });
                    quality = new DocumentIngestionService.QualityReport(total, processed, 0,
                            report.path("rejectedPages").asInt(-1), null, warnings, report.path("truncated").asBoolean(),
                            report.path("partial").asBoolean());
                }
            } else if ("completedPages".equals(field) && parser.currentToken() == JsonToken.VALUE_NUMBER_INT) {
                completed = parser.getIntValue();
            } else if ("pages".equals(field) && parser.currentToken() == JsonToken.START_ARRAY) {
                completedLegacyPages = parseCompletedPages(parser);
            } else parser.skipChildren();
            if (textAlreadyMatched && quality != null && completed != null && completed >= 0 && completed <= quality.totalPages()) break;
        }
        if (quality == null) return null;
        int total = quality.totalPages();
        if (completed == null || completed < 0 || completed > total) {
            completed = completedLegacyPages == null ? null
                    : (int) completedLegacyPages.stream().filter(page -> page <= total).count();
        }
        var coverage = new Coverage(total, quality.processedPages(), quality.partial(), quality.truncated(), completed,
                DocumentExtractionLimits.fromWarnings(quality.warnings()));
        return new ParsedCoverage(coverage, completed != null && DocumentCleaningStatus.mayClearPartial(quality, completed));
    }

    /** Older reports only counted attempted pages. Stream the fields used by isCompletedPage without loading page text. */
    private static Set<Integer> parseCompletedPages(JsonParser parser) throws IOException {
        Set<Integer> completed = new HashSet<>();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            if (parser.currentToken() != JsonToken.START_OBJECT) throw new IOException("抽取报告页结构无效");
            int page = 0;
            boolean blank = false;
            boolean usableBlocks = false;
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = parser.currentName();
                parser.nextToken();
                if ("page".equals(field)) page = parser.getValueAsInt();
                else if ("method".equals(field)) blank = "blank".equals(parser.getValueAsString());
                else if ("blocks".equals(field) && parser.currentToken() == JsonToken.START_ARRAY)
                    usableBlocks = hasUsableBlocks(parser);
                parser.skipChildren();
            }
            if (parser.currentToken() != JsonToken.END_OBJECT) throw new IOException("抽取报告页结构无效");
            if (page > 0 && (blank || usableBlocks)) completed.add(page);
        }
        return completed;
    }

    private static boolean hasUsableBlocks(JsonParser parser) throws IOException {
        boolean indexed = false;
        int count = 0;
        boolean onlyFurniture = true;
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            if (parser.currentToken() != JsonToken.START_OBJECT) throw new IOException("抽取报告块结构无效");
            if (indexed) {
                parser.skipChildren();
                continue;
            }
            count++;
            boolean furniture = false;
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = parser.currentName();
                parser.nextToken();
                if ("indexed".equals(field)) indexed = parser.currentToken() == JsonToken.VALUE_TRUE;
                else if ("quality".equals(field)) furniture = "page_furniture".equals(parser.getValueAsString());
                parser.skipChildren();
            }
            if (parser.currentToken() != JsonToken.END_OBJECT) throw new IOException("抽取报告块结构无效");
            onlyFurniture &= furniture;
        }
        return indexed || (count > 0 && onlyFurniture);
    }

    public static Map<String, Object> summary(DocumentIngestionService.Extraction extraction) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", extraction.status());
        result.put("sourceSha256", extraction.sourceSha256());
        result.put("pipelineVersion", extraction.pipelineVersion());
        result.put("format", extraction.format() == null ? "plain" : extraction.format());
        result.put("report", extraction.report());
        result.put("completedPages", extraction.completedPages());
        result.put("limitReasons", DocumentExtractionLimits.fromWarnings(extraction.report().warnings()));
        result.put("canResumeCharacterLimit", DocumentIngestionService.canResumeCharacterLimit(extraction));
        var localScan=DocumentMediaProcessor.localScanProgress(extraction);
        if (localScan.requested()) result.put("localScanProgress",localScan);
        return result;
    }

    public static Map<String, Object> notProcessed() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "not_processed");
        result.put("error", "尚无与当前原件和检索正文一致的抽取报告，可重新抽取生成");
        result.put("pages", List.of());
        result.put("report", null);
        return result;
    }

    public List<Asset> assets(Long id, Path source, DocumentIngestionService.Extraction extraction) {
        List<Asset> result = new ArrayList<>();
        for (String hash : assetHashes(extraction)) {
            try { result.add(checkedAsset(id,source,hash)); }
            catch (IOException missing) { /* Unavailable images are excluded from the preview manifest. */ }
        }
        return List.copyOf(result);
    }

    private Set<String> assetHashes(DocumentIngestionService.Extraction extraction) {
        var cached = cachedArtifact(extraction);
        return cached == null ? collectAssetHashes(extraction) : cached.assets();
    }

    private static Set<String> collectAssetHashes(DocumentIngestionService.Extraction extraction) {
        if (extraction == null) return java.util.Set.of();
        String document = extraction.markdown() == null ? "" : extraction.markdown();
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<>();
        org.commonmark.parser.Parser.builder().build().parse(document).accept(new org.commonmark.node.AbstractVisitor() {
            @Override public void visit(org.commonmark.node.Image image) {
                var matcher=ASSET.matcher(image.getDestination());
                if (matcher.matches()) names.add(matcher.group(1));
            }
            @Override public void visit(org.commonmark.node.HtmlInline html) { collectHtmlImages(html.getLiteral(),names); }
            @Override public void visit(org.commonmark.node.HtmlBlock html) { collectHtmlImages(html.getLiteral(),names); }
        });
        for (var page : extraction.pages()) for (var block : page.blocks()) {
            var src = ASSET.matcher(block.src() == null ? "" : block.src());
            if (src.matches()) names.add(src.group(1));
        }
        return names;
    }

    private static void collectHtmlImages(String html,java.util.Set<String> names) {
        String visible=html.replaceAll("(?s)<!--.*?-->","");
        var tags=java.util.regex.Pattern.compile("(?is)<img\\b(?:\"[^\"]*\"|'[^']*'|[^'\">])*>").matcher(visible);
        var source=java.util.regex.Pattern.compile("(?i)\\bsrc\\s*=\\s*(?:\"(assets/([a-f0-9]{64})\\.png)\"|'(assets/([a-f0-9]{64})\\.png)')");
        while(tags.find()) {
            var attr=source.matcher(tags.group());
            if(attr.find()) names.add((attr.group(2)!=null?attr.group(2):attr.group(4)).toLowerCase(java.util.Locale.ROOT));
        }
    }

    /** An export must contain every referenced local image, rather than silently produce a broken bundle. */
    public List<Asset> exportAssets(Long id, Path source, DocumentIngestionService.Extraction extraction) throws IOException {
        List<Asset> result = new ArrayList<>();
        for (String hash : assetHashes(extraction)) result.add(checkedAsset(id,source,hash));
        return List.copyOf(result);
    }

    /** Stream a manifest entry already authorized by exportAssets without reparsing the document for each image. */
    void writeExportAsset(Long id, Path source, Asset asset, OutputStream output) throws IOException {
        String hash = asset.sha256();
        if (hash == null || !hash.matches("[a-f0-9]{64}") || !checkedAsset(id, source, hash).equals(asset))
            throw new IOException("原图资产不属于当前导出清单");
        Files.copy(target(source, id).getParent().resolve("assets").resolve(hash + ".png"), output);
    }

    private Asset checkedAsset(Long id,Path source,String hash) throws IOException {
        Path directory=target(source,id).getParent().resolve("assets"), asset=directory.resolve(hash+".png");
        if (Files.isSymbolicLink(directory)) throw new IOException("原图资产缺失或损坏");
        var assetStamp = assetStamp(asset);
        var verified = verifiedAssets.get(asset);
        if (verified != null && verified.stamp().equals(assetStamp)) return verified.asset();
        if (!hash(asset, assetStamp).equals(hash) || !assetStamp.equals(assetStamp(asset)))
            throw new IOException("原图资产缺失或损坏");
        var result = new Asset("assets/"+hash+".png",hash,assetStamp.size(),"image/png");
        verifiedAssets.put(asset, new VerifiedAsset(assetStamp, result));
        return result;
    }

    private static FileStamp assetStamp(Path asset) throws IOException {
        // One no-follow stat checks type, size and revision for each illustration in a large book.
        try { return stamp(asset, MAX_ASSET_BYTES, LinkOption.NOFOLLOW_LINKS); }
        catch (IOException invalid) { throw new IOException("原图资产缺失或损坏", invalid); }
    }

    public byte[] asset(Long id, Path source, DocumentIngestionService.Extraction extraction, String hash) throws IOException {
        verifyAsset(id, source, extraction, hash);
        return Files.readAllBytes(target(source, id).getParent().resolve("assets").resolve(hash + ".png"));
    }

    void verifyAsset(Long id, Path source, DocumentIngestionService.Extraction extraction, String hash) throws IOException {
        if (hash == null || !hash.matches("[a-f0-9]{64}") || !assetHashes(extraction).contains(hash))
            throw new IllegalArgumentException("图片不属于当前资料版本，请重新加载抽取报告");
        checkedAsset(id,source,hash);
    }

    /** Match returned evidence against accepted text ranges, never against rejected OCR candidates. */
    public static List<SourceLocation> locate(DocumentIngestionService.Extraction extraction, String evidence) {
        return locate(extraction, evidence, "");
    }

    public static List<SourceLocation> locate(DocumentIngestionService.Extraction extraction, String evidence, String question) {
        if (extraction == null || evidence == null || evidence.isBlank() || extraction.text() == null) return List.of();
        String body = extraction.text();
        String query = evidence.strip();
        if (query.length() > 32_000) query = query.substring(0, 32_000);
        List<int[]> ranges = new ArrayList<>();
        addRanges(body, query, ranges);
        if (ranges.isEmpty()) {
            // Chunking removes heading markup and excerpts may contain an omission marker.
            // Use literal content anchors, preserving mathematical symbols and source spelling.
            String[] anchors = query.split("(?:\\r?\\n|…|\\.\\.\\.)+");
            for (String value : anchors) {
                String anchor = value.strip().replaceFirst("^#{1,6}\\s+", "");
                if (anchor.codePoints().filter(Character::isLetterOrDigit).count() < 8) continue;
                addRanges(body, anchor, ranges);
                if (ranges.size() >= 24) break;
            }
        }
        record Candidate(SourceLocation location, double relevance) { }
        List<Candidate> result = new ArrayList<>();
        String visibleEvidence = visibleText(query);
        List<String> visibleAnchors = java.util.Arrays.stream(visibleEvidence.split("(?:\\r?\\n|…|\\.\\.\\.)+"))
                .map(String::strip).filter(value -> value.codePoints().filter(Character::isLetterOrDigit).count() >= 8).limit(24).toList();
        for (var page : extraction.pages()) for (var block : page.blocks()) {
            if (!block.indexed() || block.start() < 0 || block.end() <= block.start()) continue;
            boolean overlaps = ranges.stream().anyMatch(range -> block.start() < range[1] && block.end() > range[0]);
            if (!overlaps && block.end() <= body.length()) {
                // A deterministic Markdown projection handles escaped punctuation, links and table entities.
                // Coordinates still come from the original indexed block, never from a semantic/fuzzy guess.
                String visibleBlock = visibleText(body.substring(block.start(), block.end()));
                long letters = visibleBlock.codePoints().filter(Character::isLetterOrDigit).count();
                overlaps = letters >= 2 && visibleBlock.equals(visibleEvidence)
                        || letters >= 8 && visibleEvidence.contains(visibleBlock)
                        || visibleAnchors.stream().anyMatch(anchor -> visibleBlock.contains(anchor));
            }
            if (overlaps) {
                var location = new SourceLocation(page.page(), block.rect(), page.width(), page.height(), page.coordinateUnit(),
                        block.id(), block.confidence(), sourceMethod(page, block), extraction.sourceSha256(),extraction.pipelineVersion());
                double relevance = question == null || question.isBlank() ? 0
                        : org.dyh.learnhub.service.rerank.QueryAwareExcerpt.relevance(question, block.cleanText(), "").total();
                result.add(new Candidate(location, relevance));
            }
        }
        return result.stream().sorted(java.util.Comparator.comparingDouble(Candidate::relevance).reversed())
                .limit(12).map(Candidate::location).toList();
    }

    private static String sourceMethod(DocumentIngestionService.Page page, DocumentIngestionService.Block block) {
        String id = block.id();
        if (id != null && id.endsWith("-reused-published")) return "reused_published";
        if (id != null && id.endsWith("-vision-fallback")) return "vision_fallback";
        return "recognized".equals(block.quality()) ? "vision" : page.method();
    }

    static String visibleText(String markdown) {
        StringBuilder result=new StringBuilder();
        org.commonmark.node.Node parsed=org.commonmark.parser.Parser.builder().build().parse(markdown == null ? "" : markdown);
        parsed.accept(new org.commonmark.node.AbstractVisitor() {
            @Override public void visit(org.commonmark.node.Text node) { result.append(node.getLiteral()); }
            @Override public void visit(org.commonmark.node.Code node) { result.append(node.getLiteral()); }
            @Override public void visit(org.commonmark.node.FencedCodeBlock node) { result.append(node.getLiteral()).append('\n'); }
            @Override public void visit(org.commonmark.node.IndentedCodeBlock node) { result.append(node.getLiteral()).append('\n'); }
            @Override public void visit(org.commonmark.node.SoftLineBreak node) { result.append('\n'); }
            @Override public void visit(org.commonmark.node.HardLineBreak node) { result.append('\n'); }
            @Override public void visit(org.commonmark.node.Paragraph node) { visitChildren(node); result.append('\n'); }
            @Override public void visit(org.commonmark.node.Heading node) { visitChildren(node); result.append('\n'); }
            @Override public void visit(org.commonmark.node.HtmlBlock node) { html(node.getLiteral()); }
            @Override public void visit(org.commonmark.node.HtmlInline node) { html(node.getLiteral()); }
            private void html(String literal) {
                result.append(literal.replaceAll("<[^>]*>"," ").replace("&amp;","&").replace("&lt;","<")
                        .replace("&gt;",">").replace("&quot;","\"").replace("&#39;","'").replace("&nbsp;"," "));
            }
        });
        return result.toString().replaceAll("[ \\t]+"," ").replaceAll(" *\\n *","\n").strip();
    }

    private static void addRanges(String body, String anchor, List<int[]> ranges) {
        int from = 0;
        while (ranges.size() < 24) {
            int start = body.indexOf(anchor, from);
            if (start < 0) return;
            ranges.add(new int[]{start, start + anchor.length()});
            from = start + Math.max(1, anchor.length());
        }
    }

    private static String digest(String text) {
        MessageDigest hash = sha256Digest();
        try { writeUtf8(new DigestOutputStream(OutputStream.nullOutputStream(), hash), text); }
        catch (IOException impossible) { throw new IllegalStateException(impossible); }
        return HexFormat.of().formatHex(hash.digest());
    }

    private static void writeUtf8(OutputStream stream, String text) throws IOException {
        try (var writer = new OutputStreamWriter(stream, StandardCharsets.UTF_8)) {
            if (text == null) return;
            int length = text.length();
            for (int start = 0; start < length;) {
                int size = Math.min(8192, length - start);
                writer.write(text, start, size);
                start += size;
            }
        }
    }

    private static String sha256(Path source) throws IOException {
        MessageDigest hash = sha256Digest();
        try (var input = Files.newInputStream(source)) {
            byte[] buffer = new byte[65536];
            for (int length; (length = input.read(buffer)) >= 0;) if (length > 0) hash.update(buffer, 0, length);
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private static MessageDigest sha256Digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
