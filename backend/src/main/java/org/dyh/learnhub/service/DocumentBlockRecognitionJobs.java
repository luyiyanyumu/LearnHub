package org.dyh.learnhub.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.dyh.learnhub.service.FileStorageService.BlockRecognitionRef;
import org.dyh.learnhub.service.FileStorageService.BlockRecognitionRequest;
import org.dyh.learnhub.service.FileStorageService.BlockRecognitionRevisionChanged;
import org.dyh.learnhub.service.FileStorageService.BlockRecognitionTarget;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Generate review candidates and confirm formulas whose independent recognition agrees. */
@Service
public class DocumentBlockRecognitionJobs {
    private static final String CLOUD_FORMULA_REVIEW = "cloud_formula_review";
    private static final Set<String> ACTIVE = Set.of("queued", "running", "stopping", "finalizing");
    private static final String INTERRUPTED = "任务已停止，已生成的结果仍可核对";
    private static final String REVISION_CHANGED = "清洗报告已更新，任务已停止。可继续核对仍匹配的识别结果。";
    private static final int VISIBLE_BLOCK_LIMIT = 20;
    private static final long RESULT_FILE_LIMIT = 1_000_000;
    private static final long STATUS_FILE_LIMIT = 16_384;

    private final FileStorageService files;
    private final OcrModelRouting ocrRouting;
    private final DocumentVisionClient vision;
    private final DocumentFormulaComparison formulaComparison;
    private final ObjectMapper json = new ObjectMapper();
    private final Path storage = Path.of(System.getProperty("user.dir"), "uploads", ".derived");
    private final Map<Long, Job> active = new HashMap<>();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), runnable -> {
                var thread = new Thread(runnable, "document-block-recognition");
                thread.setDaemon(true);
                return thread;
            });

    public DocumentBlockRecognitionJobs(FileStorageService files, OcrModelRouting ocrRouting, DocumentVisionClient vision,
                                        DocumentFormulaComparison formulaComparison) {
        this.files = files;
        this.ocrRouting = ocrRouting;
        this.vision = vision;
        this.formulaComparison = formulaComparison;
    }

    public record Status(String id, String status, int done, int total, int ready, int failed, int skipped, int confirmed, int held,
                         String method, String error, String version, String sourceRevision, String artifactRevision,
                         String resultingArtifactRevision, BlockRecognitionRef target) { }

    public record Item(int page, String blockId, DocumentBlockRecognition.Preview preview, String error) { }

    private record StoredItem(String sourceRevision, String fingerprint, Item item) { }

    private record StoredCloudCheck(String jobId, String sourceRevision, String fingerprint, String note) { }

    private record AutomaticReview(String sourceRevision) { }

    private record Scope(Long id, String version, String sourceRevision) { }

    private static final class Job {
        final String id = UUID.randomUUID().toString();
        final Scope scope;
        final String artifactRevision;
        final String method;
        final BlockRecognitionRef target;
        final int total;
        final int skipped;
        int ready;
        int failed;
        int confirmed;
        int held;
        int awaitingCommit;
        String resultingArtifactRevision;
        String status = "queued";
        String error;
        Runnable runnable;

        Job(Scope scope, String artifactRevision, String method, int total, int skipped, BlockRecognitionRef target) {
            this.scope = scope;
            this.artifactRevision = artifactRevision;
            this.method = method;
            this.target = target;
            this.total = total;
            this.skipped = skipped;
        }

        Status view() {
            return new Status(id, status, ready + failed + confirmed + held + awaitingCommit, total, ready, failed, skipped, confirmed, held, method, error,
                    scope.version(), scope.sourceRevision(), artifactRevision, resultingArtifactRevision, target);
        }
    }

    public synchronized Status start(Long id, String version, String sourceRevision, String artifactRevision, String method) {
        return startJob(scope(id, version, sourceRevision), artifactRevision, DocumentBlockRecognition.validateMethod(method), false, null);
    }

    public Map<String, Object> cloudFormulaReviewCapabilities() {
        return formulaComparison.capabilities();
    }

    public synchronized Status startCloudFormulaReview(Long id, String version, String sourceRevision, String artifactRevision) {
        return startCloudFormulaReview(id, version, sourceRevision, artifactRevision, null);
    }

    public synchronized Status startCloudFormulaReview(Long id, String version, String sourceRevision, String artifactRevision,
                                                        BlockRecognitionRef target) {
        return startJob(scope(id, version, sourceRevision), artifactRevision, CLOUD_FORMULA_REVIEW, false, target);
    }

    public synchronized Status startAutomaticCloudFormulaReview(Long id, String version, String sourceRevision,
                                                                String artifactRevision) {
        Scope scope = scope(id, version, sourceRevision);
        validateRevision(artifactRevision);
        Status previous = latest(id, version, sourceRevision);
        if (previous != null && CLOUD_FORMULA_REVIEW.equals(previous.method()) && previous.target() == null
                && (artifactRevision.equals(previous.artifactRevision()) || artifactRevision.equals(previous.resultingArtifactRevision())))
            return previous;
        var automatic = read(automaticReviewPath(scope, artifactRevision), AutomaticReview.class, STATUS_FILE_LIMIT);
        if (automatic != null && sourceRevision.equals(automatic.sourceRevision())) return null;
        return startJob(scope, artifactRevision, CLOUD_FORMULA_REVIEW, true, null);
    }

    private Status startJob(Scope scope, String artifactRevision, String method, boolean automatic, BlockRecognitionRef target) {
        validateRevision(artifactRevision);
        Job previous = active.get(scope.id());
        if (previous != null) {
            if (previous.scope.equals(scope) && previous.artifactRevision.equals(artifactRevision) && previous.method.equals(method)
                    && Objects.equals(previous.target, target))
                return previous.view();
            if (automatic) return null;
            throw new IllegalArgumentException("该资料已有批量核对或重新识别任务，请等待任务结束或停止任务");
        }

        boolean cloudReview = CLOUD_FORMULA_REVIEW.equals(method);
        DocumentFormulaComparison.Pinned comparator;
        try {
            comparator = cloudReview ? formulaComparison.pin() : null;
        } catch (IllegalStateException unavailable) {
            if (automatic) return null;
            throw unavailable;
        }
        var plan = target != null ? files.planCloudFormulaReview(scope.id(), scope.version(), scope.sourceRevision(), artifactRevision, target)
                : cloudReview ? files.planCloudFormulaReview(scope.id(), scope.version(), scope.sourceRevision(), artifactRevision)
                : files.planBlockRecognition(scope.id(), scope.version(), scope.sourceRevision(), artifactRevision);
        if (automatic && plan.targets().isEmpty()) return null;
        if (target != null && plan.targets().isEmpty() && plan.skipped() == 0)
            throw new IllegalArgumentException("该公式无需核对，请刷新清洗报告");
        var job = new Job(scope, artifactRevision, method, plan.targets().size() + plan.skipped(), plan.skipped(), target);
        if (plan.targets().isEmpty()) {
            job.status = plan.skipped() == 0 ? "completed" : "partial";
            if (plan.skipped() > 0) job.error = cloudReview
                    ? "待核对公式缺少可用原文裁图或有效的 LaTeX" : "待核对内容缺少可识别的原文裁图";
            saveStatus(job);
            return job.view();
        }
        saveStatus(job);
        active.put(scope.id(), job);
        job.runnable = cloudReview ? () -> runCloudFormulaReview(job, plan.targets(), comparator) : () -> run(job, plan.targets());
        try {
            worker.execute(job.runnable);
            if (automatic) write(automaticReviewPath(scope, artifactRevision), new AutomaticReview(scope.sourceRevision()));
        } catch (RejectedExecutionException unavailable) {
            finish(job, "failed", "批量处理队列已满，请稍后重试");
        } catch (IllegalStateException unavailable) {
            worker.remove(job.runnable);
            finish(job, "failed", "暂时无法保存自动核对任务，请稍后手动核对");
        }
        return job.view();
    }

    public synchronized Status latest(Long id, String version, String sourceRevision) {
        Scope scope = scope(id, version, sourceRevision);
        Job job = active.get(id);
        if (job != null && job.scope.equals(scope)) return job.view();
        Status saved = read(directory(scope).resolve("status.json"), Status.class, STATUS_FILE_LIMIT);
        if (saved == null || saved.status() == null || !sourceRevision.equals(saved.sourceRevision())
                || !version.equals(saved.version())) return null;
        if (!ACTIVE.contains(saved.status())) return saved;
        int held = saved.done() - saved.ready() - saved.failed() - saved.confirmed();
        return new Status(saved.id(), "stopped", saved.done(), saved.total(), saved.ready(), saved.failed(), saved.skipped(), saved.confirmed(), held,
                saved.method(), INTERRUPTED, saved.version(), saved.sourceRevision(), saved.artifactRevision(), saved.resultingArtifactRevision(), saved.target());
    }

    public synchronized Status stop(Long id, String version, String sourceRevision) {
        Scope scope = scope(id, version, sourceRevision);
        Job job = active.get(id);
        if (job == null || !job.scope.equals(scope)) return latest(id, version, sourceRevision);
        if ("queued".equals(job.status)) {
            worker.remove(job.runnable);
            finish(job, "stopped", INTERRUPTED);
        } else if ("running".equals(job.status)) {
            job.status = "stopping";
            saveStatus(job);
        }
        return job.view();
    }

    public List<Item> results(Long id, String version, String sourceRevision, String artifactRevision, List<BlockRecognitionRef> blocks) {
        Scope scope = scope(id, version, sourceRevision);
        validateRevision(artifactRevision);
        if (blocks == null || blocks.size() > VISIBLE_BLOCK_LIMIT) throw new IllegalArgumentException("请指定当前页的待核对内容块");
        if (blocks.isEmpty()) return List.of();
        Status latest = latest(id, version, sourceRevision);
        if (latest == null) return List.of();
        var matching = files.blockRecognitionFingerprints(id, version, sourceRevision, artifactRevision, blocks);
        var result = new ArrayList<Item>();
        for (var ref : blocks.stream().distinct().toList()) {
            String fingerprint = matching.get(ref);
            if (fingerprint == null) continue;
            Item item = null;
            StoredItem stored = read(itemPath(scope, ref, "items"), StoredItem.class, RESULT_FILE_LIMIT);
            if (stored != null && stored.item() != null && scope.sourceRevision().equals(stored.sourceRevision())
                    && fingerprint.equals(stored.fingerprint())
                    && stored.item().page() == ref.page() && ref.blockId().equals(stored.item().blockId())) item = stored.item();
            if (CLOUD_FORMULA_REVIEW.equals(latest.method())) {
                var cloud = read(itemPath(scope, ref, "cloud-checks"), StoredCloudCheck.class, STATUS_FILE_LIMIT);
                if (cloud != null && (latest.id().equals(cloud.jobId()) || latest.target() != null && !latest.target().equals(ref))
                        && sourceRevision.equals(cloud.sourceRevision())
                        && fingerprint.equals(cloud.fingerprint()))
                    item = new Item(ref.page(), ref.blockId(), item == null ? null : item.preview(), cloud.note());
            }
            if (item != null) result.add(item);
        }
        return List.copyOf(result);
    }

    private void run(Job job, List<BlockRecognitionTarget> targets) {
        Runnable releaseVision = () -> { };
        Map<BlockRecognitionTarget, DocumentBlockRecognition.Preview> formulas = new LinkedHashMap<>();
        try (var config = ocrRouting.pinBatch()) {
            if (!begin(job)) return;
            if ("vision".equals(job.method)) releaseVision = vision.pinRecognitionTarget();
            for (var target : targets) {
                if (stopIfRequested(job)) return;
                Item item = recognize(job, target.block());
                if (Thread.currentThread().isInterrupted()) {
                    finish(job, "stopped", INTERRUPTED);
                    return;
                }
                write(itemPath(job.scope, target.block(), "items"), new StoredItem(job.scope.sourceRevision(), target.fingerprint(), item));
                if (item.preview() != null && "formula".equals(item.preview().contentType())) formulas.put(target, item.preview());
                synchronized (this) {
                    if (item.preview() == null) job.failed++;
                    else job.ready++;
                    saveStatus(job);
                }
            }
            finishRecognition(job, formulas);
        } catch (BlockRecognitionRevisionChanged outdated) {
            finish(job, "stopped", REVISION_CHANGED);
        } catch (RuntimeException unavailable) {
            finish(job, "failed", "批量重新识别任务未完成，已生成的结果仍可核对");
        } finally {
            releaseVision.run();
        }
    }

    private void runCloudFormulaReview(Job job, List<BlockRecognitionTarget> targets, DocumentFormulaComparison.Pinned comparator) {
        Map<BlockRecognitionTarget, String> matched = new LinkedHashMap<>();
        try {
            if (!begin(job)) return;
            for (var target : targets) {
                if (stopIfRequested(job)) return;
                var check = compareFormula(job, target, comparator);
                if (Thread.currentThread().isInterrupted()) {
                    finish(job, "stopped", INTERRUPTED);
                    return;
                }
                write(itemPath(job.scope, target.block(), "cloud-checks"),
                        new StoredCloudCheck(job.id, job.scope.sourceRevision(), target.fingerprint(), check.note()));
                synchronized (this) {
                    if (check.matchedLatex() != null) {
                        matched.put(target, check.matchedLatex());
                        job.awaitingCommit++;
                    } else if (check.failed()) job.failed++;
                    else job.held++;
                    saveStatus(job);
                }
            }

            if (!beginFinalizing(job, !matched.isEmpty())) return;
            var confirmed = files.confirmCloudReviewedFormulas(job.scope.id(), job.scope.version(), job.scope.sourceRevision(),
                    job.artifactRevision, matched);
            synchronized (this) {
                job.confirmed = confirmed.confirmed();
                job.awaitingCommit -= job.confirmed;
                if (job.confirmed > 0) job.resultingArtifactRevision = confirmed.artifactRevision();
                finishRecognized(job);
            }
        } catch (BlockRecognitionRevisionChanged outdated) {
            finish(job, "stopped", REVISION_CHANGED);
        } catch (RuntimeException unavailable) {
            finish(job, "partial", "云端公式核对未能完成，待核对公式与原识别结果仍保留");
        }
    }

    private record FormulaCheck(String matchedLatex, String note, boolean failed) { }

    private FormulaCheck compareFormula(Job job, BlockRecognitionTarget target, DocumentFormulaComparison.Pinned comparator) {
        try {
            var evidence = files.cloudFormulaReviewEvidence(job.scope.id(), job.scope.version(), job.scope.sourceRevision(),
                    job.artifactRevision, target);
            if (evidence.possibleClipping()) {
                return new FormulaCheck(null, "裁图可能不全，已跳过云端核对，请打开原文。", false);
            }
            return switch (comparator.compare(evidence.png(), evidence.latex())) {
                case MATCHES -> new FormulaCheck(evidence.latex(), "云端对照判定一致，尚未保存确认。", false);
                case DIFFERENT -> new FormulaCheck(null, "云端对照发现公式有差异，请核对原图。", false);
                case UNCERTAIN -> new FormulaCheck(null, "云端模型无法确认公式一致，请核对原图。", false);
            };
        } catch (BlockRecognitionRevisionChanged outdated) {
            throw outdated;
        } catch (IllegalArgumentException | IllegalStateException unavailable) {
            return new FormulaCheck(null, "云端核对失败，请对照原图或稍后重试。", true);
        }
    }

    private synchronized boolean begin(Job job) {
        if (!"queued".equals(job.status)) return false;
        job.status = "running";
        saveStatus(job);
        return true;
    }

    private synchronized boolean stopIfRequested(Job job) {
        if (!"stopping".equals(job.status) && !Thread.currentThread().isInterrupted()) return false;
        finish(job, "stopped", INTERRUPTED);
        return true;
    }

    private synchronized boolean beginFinalizing(Job job, boolean hasAgreements) {
        if (stopIfRequested(job)) return false;
        if (!hasAgreements) {
            finishRecognized(job);
            return false;
        }
        job.status = "finalizing";
        saveStatus(job);
        return true;
    }

    private void finishRecognition(Job job, Map<BlockRecognitionTarget, DocumentBlockRecognition.Preview> formulas) {
        if (!beginFinalizing(job, !formulas.isEmpty())) return;
        try {
            var confirmed = files.confirmMatchingBlockFormulas(job.scope.id(), job.scope.version(), job.scope.sourceRevision(),
                    job.artifactRevision, formulas);
            synchronized (this) {
                job.confirmed = confirmed.confirmed();
                job.ready -= job.confirmed;
                if (job.confirmed > 0) job.resultingArtifactRevision = confirmed.artifactRevision();
                finishRecognized(job);
            }
        } catch (BlockRecognitionRevisionChanged outdated) {
            throw outdated;
        } catch (IllegalStateException unavailable) {
            finish(job, "partial", "一致的公式未能自动保存，已生成的结果仍可核对");
        }
    }

    private void finishRecognized(Job job) {
        if (job.failed == 0 && job.skipped == 0) finish(job, "completed", null);
        else finish(job, job.ready == 0 && job.confirmed == 0 && job.held == 0 && job.awaitingCommit == 0 && job.skipped == 0 ? "failed" : "partial", null);
    }

    private Item recognize(Job job, BlockRecognitionRef block) {
        try {
            var candidate = files.recognizeExtractionBlock(job.scope.id(), new BlockRecognitionRequest(job.scope.version(),
                    job.scope.sourceRevision(), job.artifactRevision, block.page(), block.blockId(), job.method));
            return new Item(block.page(), block.blockId(), candidate, null);
        } catch (BlockRecognitionRevisionChanged outdated) {
            throw outdated;
        } catch (FileStorageService.IncompleteFormulaCrop incomplete) {
            return new Item(block.page(), block.blockId(), null, "裁图可能不全，请打开原文核对。");
        } catch (DocumentBlockRecognition.AmbiguousCrop ambiguous) {
            return new Item(block.page(), block.blockId(), null, ambiguous.getMessage());
        } catch (IllegalArgumentException | IllegalStateException refused) {
            String reason = "当前内容块未生成可核对的结果，可换一种识别方式或对照原图修改。";
            if (refused.getMessage() != null && refused.getMessage().contains("多模态识别结果待核对"))
                reason = "多模态模型标记为不确定，原识别结果仍可供核对。";
            return new Item(block.page(), block.blockId(), null, reason);
        }
    }

    private synchronized void finish(Job job, String status, String error) {
        job.held += job.awaitingCommit;
        job.awaitingCommit = 0;
        job.status = status;
        job.error = error;
        try {
            saveStatus(job);
        } catch (IllegalStateException unavailable) {
            // The stored candidates remain readable even if this progress checkpoint could not be saved.
        } finally {
            active.remove(job.scope.id(), job);
        }
    }

    private void saveStatus(Job job) {
        write(directory(job.scope).resolve("status.json"), job.view());
    }

    private static Scope scope(Long id, String version, String revision) {
        if (id == null || id <= 0 || !("published".equals(version) || "candidate".equals(version)))
            throw new IllegalArgumentException("清洗报告参数无效，请刷新后重试");
        validateRevision(revision);
        return new Scope(id, version, revision);
    }

    private static void validateRevision(String revision) {
        if (revision == null || !revision.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("清洗报告版本无效，请刷新后重试");
    }

    private Path directory(Scope scope) {
        return storage.resolve(scope.id().toString()).resolve("block-recognition").resolve(scope.version());
    }

    private Path automaticReviewPath(Scope scope, String artifactRevision) {
        return directory(scope).resolve("automatic").resolve(artifactRevision + ".json");
    }

    private Path itemPath(Scope scope, BlockRecognitionRef block, String kind) {
        try {
            byte[] key = MessageDigest.getInstance("SHA-256").digest((block.page() + ":" + block.blockId()).getBytes(StandardCharsets.UTF_8));
            return directory(scope).resolve(kind).resolve(HexFormat.of().formatHex(key) + ".json");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("无法计算待核对内容块的标识", unavailable);
        }
    }

    private void write(Path path, Object value) {
        try {
            Files.createDirectories(path.getParent());
            Path temporary = Files.createTempFile(path.getParent(), "review-", ".tmp");
            try {
                json.writeValue(temporary.toFile(), value);
                try {
                    Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException unavailable) {
            throw new IllegalStateException("无法保存批量识别结果，请检查资料存储", unavailable);
        }
    }

    private <T> T read(Path path, Class<T> type, long limit) {
        try {
            return Files.isRegularFile(path) && Files.size(path) <= limit ? json.readValue(path.toFile(), type) : null;
        } catch (IOException unreadable) {
            return null;
        }
    }

    @PreDestroy public void close() {
        worker.shutdownNow();
    }
}
