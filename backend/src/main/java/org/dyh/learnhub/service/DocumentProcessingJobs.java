package org.dyh.learnhub.service;

import org.dyh.learnhub.ai.ModelUsageRun;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.dyh.learnhub.service.FileStorageService.CleaningMethod;
import org.dyh.learnhub.service.FileStorageService.CloudFormulaReviewScan;
import org.dyh.learnhub.service.FileStorageService.PauseAwareProgress;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Explicit document processing and follow-up review for newly finished scans. */
@Service
public class DocumentProcessingJobs {
    private static final String DEEPSEEK_RETRY_CHECKPOINT = "deepSeekRetryAttempts";
    private final FileStorageService files;
    private final VectorIndexService vectors;
    private final DocumentBlockRecognitionJobs blockRecognitionJobs;
    private final ObjectMapper json = new ObjectMapper();
    private final Path jobDirectory=Path.of(System.getProperty("user.dir"),"uploads",".derived","document-jobs");
    private final ConcurrentHashMap<String, Job> jobs = new ConcurrentHashMap<>();
    private final Map<Long,Job> migrationFiles = new ConcurrentHashMap<>();
    private boolean recoveredPausedJobs;
    private final ThreadPoolExecutor worker = executor("document-markdown-jobs");
    private final ThreadPoolExecutor cloudWorker = executor("document-cloud-ocr-jobs");

    private static ThreadPoolExecutor executor(String name) {
        return new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(16),task -> {
            Thread thread=new Thread(task,name);
            thread.setDaemon(true);
            return thread;
        });
    }

    public DocumentProcessingJobs(FileStorageService files, VectorIndexService vectors,
                                  DocumentBlockRecognitionJobs blockRecognitionJobs) {
        this.files=files;
        this.vectors=vectors;
        this.blockRecognitionJobs=blockRecognitionJobs;
    }

    private static final class Job {
        final String id, kind, key;
        final Long fileId;
        final Boolean resume;
        final CleaningMethod method;
        final boolean force;
        String status="queued", stage="等待处理", error;
        int done,total,failed,partial;
        long updatedAt=System.currentTimeMillis();
        long progressPersistedAt;
        DocumentIngestionService.Progress pageProgress;
        DocumentBlockRecognitionJobs.Status formulaReview;
        Map<String,Object> scanProgress;
        boolean pendingUpgrade, scanMode;
        boolean resumeAfterPause, finishing;
        Set<Long> migrationFileIds;
        Set<Long> remainingMigrationFiles;
        long scheduledRun;
        Runnable queuedBody;
        long pageRound;
        Map<String,Object> index=Map.of();
        final List<Map<String,Object>> items=new ArrayList<>();
        final Map<Integer,Integer> deepSeekRetryAttempts=new LinkedHashMap<>();
        Job(String kind,String key) { this(kind,key,null,null); }
        Job(String kind,String key,Long fileId,Boolean resume) {
            this(UUID.randomUUID().toString(),kind,key,fileId,resume,CleaningMethod.DEFAULT,false);
        }
        Job(String id,String kind,String key,Long fileId,Boolean resume,CleaningMethod method,boolean force) {
            this.id=id; this.kind=kind; this.key=key; this.fileId=fileId; this.resume=resume; this.method=method;
            this.force=force; this.resumeAfterPause=Boolean.TRUE.equals(resume);
        }
        synchronized Map<String,Object> view() {
            Map<String,Object> result=new LinkedHashMap<>();
            result.put("id",id); result.put("kind",kind); result.put("status",status); result.put("done",done); result.put("total",total);
            if (fileId!=null) result.put("fileId",String.valueOf(fileId));
            if (migrationFileIds!=null) result.put("fileIds",List.copyOf(migrationFileIds));
            if (resume!=null) result.put("resume",resume);
            if (method == CleaningMethod.VISION) result.put("method","vision");
            if (method == CleaningMethod.OCR) result.put("method","ocr");
            if (method == CleaningMethod.DEEPSEEK_OCR) result.put("method",DocumentIngestionService.DEEPSEEK_OCR_METHOD);
            if (pausableKind(kind)) {
                result.put("pausable",true);
                result.put("canPause",canPause());
                result.put("canResume","paused".equals(status));
                result.put("force",force);
                result.put("resumeAfterPause",resumeAfterPause);
            }
            if (pageProgress!=null) result.put("pageProgress",Map.of("stage",pageProgress.stage(),
                    "completedPages",pageProgress.completedPages(),"totalPages",pageProgress.totalPages(),
                    "currentPage",pageProgress.currentPage()));
            if ("media".equals(kind) && key.endsWith(":local-scan")) result.put("localScan",true);
            if (scanMode) result.put("scanMode", true);
            if (formulaReview!=null) result.put("formulaReview",formulaReview);
            result.put("scanProgress", scanProgress);
            result.put("pendingUpgrade", pendingUpgrade);
            result.put("failed",failed); result.put("partial",partial); result.put("stage",stage); result.put("error",error);
            result.put("index",index); result.put("items",List.copyOf(items)); result.put("updatedAt",updatedAt); return result;
        }
        synchronized boolean active() {
            return "queued".equals(status) || "running".equals(status) || "pausing".equals(status);
        }
        synchronized boolean holdsFile() { return active() || "paused".equals(status); }
        synchronized boolean willProcess(Long id) {
            if (!active()) return false;
            if (!"migration".equals(kind)) return Objects.equals(fileId, id);
            var scope = remainingMigrationFiles == null ? migrationFileIds : remainingMigrationFiles;
            return scope == null || scope.contains(id);
        }
        synchronized boolean canPause() { return !finishing && ("queued".equals(status) || "running".equals(status)); }
        synchronized boolean pauseRequested() { return "pausing".equals(status); }
    }

    public synchronized Map<String,Object> startMedia(Long id,boolean force) {
        return startMedia(id,force,false);
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void recognizeImportedIllustrations(FileStorageService.EpubIllustrationsImported event) {
        startMedia(event.fileId(), false, true);
    }

    /** Local image scanning is independent from the paid visual-model force flag. */
    public synchronized Map<String,Object> startMedia(Long id,boolean force,boolean localScan) {
        String key="media:"+id+(localScan?":local-scan":"");
        Job prior=activeFileJob(id,key);
        if (prior!=null) return prior.view();
        files.detail(id);
        Job job=new Job("media",key,id,null); job.total=1;
        submit(job,() -> run(job,List.of(id),force,true,true,localScan)); return job.view();
    }

    public Map<String,Object> startMigration(boolean force,boolean processMedia) {
        return startMigration(force,processMedia,CleaningMethod.DEFAULT,null);
    }

    public synchronized Map<String,Object> startMigration(boolean force,boolean processMedia,CleaningMethod method,List<Long> fileIds) {
        if (fileIds == null ? method != CleaningMethod.DEFAULT : fileIds.isEmpty() || fileIds.stream().anyMatch(id -> id == null || id <= 0))
            throw new IllegalArgumentException("请选择要更新的资料");
        Set<Long> selected = fileIds == null ? null : Collections.unmodifiableSet(new LinkedHashSet<>(fileIds));
        Job prior=jobs.values().stream().filter(job -> job.key.equals("migration") && job.active()).findFirst().orElse(null);
        if (prior!=null) {
            if (!Objects.equals(prior.migrationFileIds,selected) || !prior.method.pageMethod().equals(method.pageMethod()))
                throw new IllegalStateException("已有不同资料范围或识别方式的批量更新，请等待当前任务结束");
            return prior.view();
        }
        Job job=new Job(UUID.randomUUID().toString(),"migration","migration",null,null,method,force);
        job.migrationFileIds=selected;
        if (selected!=null) job.total=selected.size();
        submit(job,() -> {
            try {
                var candidates = selected == null ? files.markdownCandidates(force,processMedia) : List.copyOf(selected);
                run(job,candidates,force,processMedia,false);
            }
            catch (Exception failed) { fail(job,"无法读取待转换资料，请稍后重试"); }
        }); return job.view();
    }

    public Map<String,Object> startStructure(Long id) { return startStructure(id,false); }

    public Map<String,Object> startStructure(Long id,boolean resume) { return startBody(id,"structure",resume); }

    public Map<String,Object> startExtraction(Long id,boolean resume) { return startBody(id,"extraction",resume); }

    public Map<String,Object> startExtraction(Long id,boolean resume,boolean force) { return startBody(id,"extraction",resume,force); }

    public Map<String,Object> startCleaning(Long id, boolean resume, boolean force, CleaningMethod method) {
        return startBody(id,"extraction",resume,force,method);
    }

    private Map<String,Object> startBody(Long id,String kind,boolean resume) { return startBody(id,kind,resume,false); }

    private Map<String,Object> startBody(Long id,String kind,boolean resume,boolean force) {
        return startBody(id,kind,resume,force,CleaningMethod.DEFAULT);
    }

    private synchronized Map<String,Object> startBody(Long id,String kind,boolean resume,boolean force,CleaningMethod method) {
        String key=bodyKey(id,kind,resume,force,method);
        Job prior=activeFileJob(id,key);
        if (prior!=null) return prior.view();
        files.detail(id);
        Job job=new Job(UUID.randomUUID().toString(),kind,key,id,resume,method,force);
        job.total=1;
        job.scanMode=method.cloud() || "structure".equals(kind) || files.prefersScan(id);
        scheduleBody(job,false);
        return job.view();
    }

    private static String bodyKey(Long id,String kind,boolean resume,boolean force,CleaningMethod method) {
        return kind+":"+id+":"+resume+(force?":replace-generated":"")+":"+method;
    }

    private static boolean pausableKind(String kind) { return "extraction".equals(kind) || "structure".equals(kind); }

    private Job activeFileJob(Long id,String key) {
        recoverPausedJobs();
        if (migrationFiles.containsKey(id)) throw new IllegalArgumentException("该资料已有处理任务，请等待任务结束");
        Job prior=jobs.values().stream().filter(job -> Objects.equals(job.fileId,id) && job.holdsFile()).findFirst().orElse(null);
        if (prior!=null && !prior.key.equals(key)) throw new IllegalArgumentException("该资料已有处理任务，请等待任务结束");
        return prior;
    }

    /** Request a cooperative stop. The worker owns the transition after persisting the page checkpoint. */
    public synchronized Map<String,Object> pause(String id,String kind) {
        Job job=bodyJob(id,kind);
        if (job==null) return status(id,kind);
        synchronized(job) {
            if (!job.canPause()) return job.view();
            if ("queued".equals(job.status)) {
                job.scheduledRun++;
                if (job.queuedBody!=null) executorFor(job).remove(job.queuedBody);
                job.queuedBody=null;
                setPaused(job,job.resumeAfterPause);
            } else {
                job.status="pausing";
                job.stage="正在暂停，保存当前页或识别批次后停止";
                persist(job);
            }
            return job.view();
        }
    }

    public synchronized Map<String,Object> resume(String id,String kind) {
        Job job=bodyJob(id,kind);
        if (job==null) return status(id,kind);
        synchronized(job) {
            if (!"paused".equals(job.status)) return job.view();
            boolean occupied=migrationFiles.containsKey(job.fileId) || jobs.values().stream().anyMatch(other -> other!=job
                    && Objects.equals(other.fileId,job.fileId) && other.holdsFile());
            if (occupied) throw new IllegalStateException("该资料已有处理任务，请等待任务结束");
            files.detail(job.fileId);
            scheduleBody(job,true);
            return job.view();
        }
    }

    private Job bodyJob(String id,String kind) {
        validateJobId(id);
        if (!pausableKind(kind)) throw new IllegalArgumentException("该任务不支持暂停或继续");
        recoverPausedJobs();
        Job job=jobs.get(id);
        if (job!=null && !kind.equals(job.kind)) throw new IllegalArgumentException("任务不存在");
        return job;
    }

    public synchronized List<Map<String,Object>> activeCleaningJobs() {
        recoverPausedJobs();
        return jobs.values().stream().filter(job -> (pausableKind(job.kind) || "media".equals(job.kind)) && job.holdsFile()).map(Job::view)
                .filter(view -> List.of("queued","running","pausing","paused").contains(view.get("status")))
                .sorted(java.util.Comparator.comparingLong((Map<String,Object> view) -> ((Number)view.get("updatedAt")).longValue()).reversed())
                .toList();
    }

    public synchronized Map<String,Object> resetScanResults(Long id, String resetRevision) {
        recoverPausedJobs();
        if (jobs.values().stream().anyMatch(job -> job.willProcess(id)))
            throw new IllegalStateException("该资料仍在处理，请暂停扫描或等待任务结束后重置");
        var paused = jobs.values().stream().filter(job -> Objects.equals(job.fileId, id) && job.holdsFile()).toList();
        boolean reset = false;
        try {
            // Retire resumable checkpoints on disk first so a restart cannot replay a cleared scan.
            for (Job job : paused) {
                var terminal = job.view();
                terminal.put("status", "cancelled");
                terminal.put("stage", "扫描结果已重置");
                terminal.put("canResume", false);
                terminal.put("updatedAt", System.currentTimeMillis());
                writeJobRecord(job.id, terminal);
            }
            var result = files.resetScanResults(id, resetRevision);
            reset = true;
            for (Job job : paused) synchronized (job) {
                job.status = "cancelled";
                job.stage = "扫描结果已重置";
                job.updatedAt = System.currentTimeMillis();
            }
            return result;
        } catch (IOException ex) {
            throw new IllegalStateException("无法清除暂停任务的断点，请重试", ex);
        } finally {
            if (!reset) paused.forEach(this::persist);
        }
    }

    private void scheduleBody(Job job,boolean resuming) {
        synchronized(job) {
            long run=++job.scheduledRun;
            job.status="queued";
            job.stage=resuming?"等待继续清洗":"等待处理";
            job.error=null;
            job.finishing=false;
            Runnable task=ModelUsageRun.wrap("资料数据清洗", () -> runBody(job,run));
            job.queuedBody=task;
            jobs.put(job.id,job);
            persist(job);
            try { executorFor(job).execute(task); }
            catch (RuntimeException busy) {
                job.queuedBody=null;
                String reason="文档处理队列已满，请稍后重试";
                if (resuming) {
                    job.error=reason;
                    setPaused(job,job.resumeAfterPause);
                } else fail(job,reason);
            }
        }
    }

    private ThreadPoolExecutor executorFor(Job job) { return job.method.cloud()?cloudWorker:worker; }

    private void setPaused(Job job,boolean resumeAfterPause) {
        job.resumeAfterPause=resumeAfterPause;
        job.status="paused";
        job.stage=pausedStage(resumeAfterPause);
        if (job.pageProgress!=null) job.pageProgress=new DocumentIngestionService.Progress("paused",
                job.pageProgress.completedPages(),job.pageProgress.totalPages(),0);
        persist(job);
    }

    private static String pausedStage(boolean resumeAfterPause) {
        return resumeAfterPause?"已暂停，继续清洗时接着处理剩余页面":"已暂停，继续后开始数据清洗";
    }

    private void runBody(Job job,long scheduledRun) {
        boolean structured=job.method.cloud() || "structure".equals(job.kind);
        final boolean resume;
        synchronized(job) {
            if (!"queued".equals(job.status) || scheduledRun!=job.scheduledRun) return;
            job.queuedBody=null;
            job.status="running";
            job.stage="准备数据清洗";
            resume=job.resumeAfterPause;
        }
        persist(job);
        Map<String,Object> item=new LinkedHashMap<>();
        item.put("id",job.fileId);
        try {
            var detail=runPageBatches(job,job.fileId,structured,resume,job.force);
            synchronized(job) {
                if (Boolean.TRUE.equals(detail.get("paused"))) {
                    updatePausedPageProgress(job,detail);
                    setPaused(job,Boolean.TRUE.equals(detail.get("resumeAfterPause")));
                    return;
                }
                job.finishing=true;
            }
            var summary=json.valueToTree(scanSummary(detail));
            boolean pendingReview=Boolean.TRUE.equals(detail.get("pendingUpgrade"));
            String publishedStatus=String.valueOf(detail.get("textStatus"));
            String textStatus=pendingReview ? summary.path("status").asText(publishedStatus) : publishedStatus;
            boolean noProgress=Boolean.TRUE.equals(detail.get("noProgress"));
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("数据清洗已中断，已保存的结果保留");
            if (!noProgress && DocumentTextService.STATUS_FAILED.equals(textStatus)) {
                String reason=detail.get("textError") instanceof String error && !error.isBlank() ? error : "数据清洗失败，原件已保留";
                throw new IllegalStateException(reason);
            }
            var report=summary.path("report");
            List<String> warnings = new ArrayList<>();
            report.path("warnings").forEach(warning -> { if (warning.isTextual()) warnings.add(warning.asText()); });
            String limitHint = DocumentExtractionLimits.jobHint(warnings);
            long candidates=detail.get("pendingFormulas") instanceof Number count ? count.longValue() : 0;
            boolean incomplete=report.path("partial").asBoolean() || report.path("truncated").asBoolean()
                    || candidates>0 || noProgress || pendingReview;
            String reason=(noProgress || pendingReview)
                    && detail.get("resumeMessage") instanceof String message ? message : null;
            item.put("textStatus",textStatus);
            item.put("status",incomplete?"partial":"completed");
            item.put("pendingFormulas",candidates);
            if (noProgress) item.put("noProgress",true);
            if (reason!=null) item.put("error",reason);
            if (detail.containsKey("scanProgress")) item.put("scanProgress",detail.get("scanProgress"));
            if (pendingReview) item.put("pendingUpgrade",true);
            synchronized(job) {
                job.items.add(Map.copyOf(item));
                job.done=1;
                if (incomplete) job.partial=1;
            }
            boolean usable=DocumentTextService.STATUS_OK.equals(textStatus);
            boolean indexed=!usable || noProgress || pendingReview || updateIndex(job);
            var formulaReview=startScanFormulaReview(job.fileId,detail);
            synchronized(job) {
                job.formulaReview=formulaReview;
                job.status=incomplete || !indexed?"partial":"completed";
                if (reason!=null) job.stage=reason;
                else if (incomplete && limitHint!=null) job.stage=limitHint;
                else if (candidates>0) job.stage="本批识别已结束，"+candidates+" 处公式待核对";
                else if (incomplete) job.stage="本批数据清洗已结束，请查看清洗报告";
                else if (!usable) job.stage=detail.get("textError") instanceof String message && !message.isBlank()
                        ? message : "处理已结束，未提取到可检索正文";
                else if (!indexed) job.stage="正文已保存，向量索引待更新";
                else if (Boolean.FALSE.equals(job.index.get("configured"))) job.stage="正文、Markdown 与定位已保存，可使用关键词检索";
                else job.stage="Markdown、定位与检索已更新";
                persist(job);
            }
        } catch (Exception failed) {
            String reason=safe(failed);
            synchronized(job) {
                job.failed=1; job.done=1;
                job.items.add(Map.of("id",job.fileId,"status","failed","error",reason));
            }
            fail(job,reason);
        }
    }

    private static Object scanSummary(Map<String,Object> detail) {
        return detail.containsKey("scanProgress") ? detail.get("scanProgress") : detail.get("extraction");
    }

    private DocumentBlockRecognitionJobs.Status startScanFormulaReview(Long fileId, Map<String,Object> detail) {
        if (Thread.currentThread().isInterrupted() || Boolean.TRUE.equals(detail.get("noProgress"))
                || Boolean.TRUE.equals(detail.get("paused"))
                || !(detail.get("cloudFormulaReviewScan") instanceof CloudFormulaReviewScan scan)) return null;
        try {
            // Storage records only an exact, newly saved complete scan in this handoff.
            return blockRecognitionJobs.startAutomaticCloudFormulaReview(fileId,scan.version(),
                    scan.sourceRevision(),scan.artifactRevision());
        } catch (RuntimeException unavailable) {
            // A skipped or unavailable follow-up must not turn the saved scan into a failed job.
            return null;
        }
    }

    private void updatePausedPageProgress(Job job,Map<String,Object> detail) {
        var summary=json.valueToTree(scanSummary(detail));
        int total=summary.path("report").path("totalPages").asInt();
        if (total>0 && summary.path("completedPages").isIntegralNumber())
            job.pageProgress=new DocumentIngestionService.Progress("paused",summary.path("completedPages").asInt(),total,0);
    }

    /** A background request can span bounded page batches; failed or capacity-limited pages never spin forever. */
    private Map<String,Object> runPageBatches(Job job,Long id,boolean structured,boolean resume,boolean replaceGeneratedProse) {
        if (!structured && !job.method.cloud() && files.supportsEpubImageScan(id)) {
            var session = new DocumentMediaProcessor.LocalScanSession();
            var detail = files.processMedia(id, false, true, session);
            return finishMediaRounds(job, id, detail, true, session).detail();
        }
        Map<String,Object> detail=Map.of();
        int priorCompleted=-1,priorProcessed=-1;
        boolean resumeBatch=resume;
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("扫描已中断，已保存的进度保留");
            final long revision;
            synchronized(job) {
                if (job.pauseRequested() && !detail.isEmpty()) {
                    var paused=new LinkedHashMap<>(detail);
                    paused.put("paused",true);
                    paused.put("resumeAfterPause",true);
                    return paused;
                }
                revision=++job.pageRound;
                if (priorProcessed<0 && "migration".equals(job.kind)) job.deepSeekRetryAttempts.clear();
                job.pageProgress=null;
                job.scanMode=structured || files.prefersScan(id);
            }
            PauseAwareProgress listener=new PauseAwareProgress() {
                @Override public void accept(DocumentIngestionService.Progress progress) {
                    synchronized(job) { if (job.pageRound==revision) recordPageProgress(job,progress); }
                }
                @Override public boolean pauseRequested() { return job.pauseRequested(); }
                @Override public Map<Integer, Integer> deepSeekRetryAttempts() {
                    synchronized(job) { return Map.copyOf(job.deepSeekRetryAttempts); }
                }
                @Override public void recordDeepSeekRetry(int page, int attempts) {
                    synchronized(job) {
                        if (job.pageRound != revision || job.method != CleaningMethod.DEEPSEEK_OCR
                                || page <= 0 || (!"running".equals(job.status) && !job.pauseRequested())) return;
                        if (attempts == -1) {
                            if (job.deepSeekRetryAttempts.remove(page) != null) persist(job);
                            return;
                        }
                        if (!validDeepSeekRetryAttempts(attempts)) return;
                        Integer previous = job.deepSeekRetryAttempts.get(page);
                        if (previous != null && previous >= attempts) return;
                        job.deepSeekRetryAttempts.put(page, attempts);
                        persist(job);
                    }
                }
            };
            if (job.method != CleaningMethod.DEFAULT) detail=files.extractInBackground(id,structured,resumeBatch,listener,replaceGeneratedProse,job.method);
            else if (replaceGeneratedProse) detail=files.extractInBackground(id,structured,resumeBatch,listener,true);
            else detail=files.extractInBackground(id,structured,resumeBatch,listener);
            var summary=json.valueToTree(scanSummary(detail));
            boolean scan=DocumentIngestionService.isCurrentStructuredPipeline(summary.path("pipelineVersion").asText());
            boolean paused=Boolean.TRUE.equals(detail.get("paused"));
            synchronized(job) {
                if (!paused || summary.isObject()) {
                    job.scanMode=scan || paused && summary.isObject();
                    job.pendingUpgrade=Boolean.TRUE.equals(detail.get("pendingUpgrade"));
                    job.scanProgress=job.scanMode ? json.convertValue(summary,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() { }) : null;
                }
            }
            persist(job);
            if (paused) break;
            int total=summary.path("report").path("totalPages").asInt();
            int processed=summary.path("report").path("processedPages").asInt();
            int completed=summary.path("completedPages").asInt();
            boolean capacity=false;
            for (var limit:summary.path("limitReasons")) if ("document_capacity".equals(limit.path("code").asText())) capacity=true;
            capacity &= !summary.path("canResumeCharacterLimit").asBoolean();
            boolean readyForFormulaReview = !"migration".equals(job.kind) && detail.get("cloudFormulaReviewScan") instanceof CloudFormulaReviewScan;
            // DeepSeek PDF batches run inside ingestion. Never replay a partial or uncertain cloud submission here.
            if (job.method == CleaningMethod.DEEPSEEK_OCR || !scan || total<=0 || completed>=total || capacity
                    || readyForFormulaReview || Boolean.TRUE.equals(detail.get("noProgress"))
                    || completed<=priorCompleted && processed<=priorProcessed) break;
            priorCompleted=completed; priorProcessed=processed;
            resumeBatch=true;
        }
        return detail;
    }

    private void recordPageProgress(Job job,DocumentIngestionService.Progress progress) {
        synchronized(job) {
            var previous = job.pageProgress;
            boolean retrying = "retrying".equals(progress.stage());
            if (!"running".equals(job.status) && !job.pauseRequested()
                    || (!"migration".equals(job.kind) && job.done > 0)
                    || progress.equals(previous) && (!retrying || job.pauseRequested() || retryStage(job, progress).equals(job.stage))) return;
            if (previous != null && previous.totalPages() > 0 && progress.totalPages() == 0) return;
            // An OCR callback may arrive as a timed-out batch moves on to saving.
            if (previous != null && (retrying || "extracting".equals(progress.stage()) || "repairing".equals(progress.stage()) || "fallback".equals(progress.stage()))
                    && ("media".equals(previous.stage()) || "saving".equals(previous.stage()))) return;
            boolean stageChanged=previous==null || !progress.stage().equals(previous.stage());
            boolean totalChanged=previous==null || progress.totalPages()!=previous.totalPages();
            job.pageProgress=progress;
            if (!job.pauseRequested()) job.stage=switch(progress.stage()) {
                case "extracting" -> progress.currentPage()>0 ? "正在识别第 "+progress.currentPage()+" 页"
                        : job.method == CleaningMethod.DEEPSEEK_OCR ? "正在等待 DeepSeek 官方 OCR 返回识别结果" : "正在清洗数据";
                case "retrying" -> retryStage(job, progress);
                case "repairing" -> "DeepSeek OCR 正在分区补扫";
                case "fallback" -> "正在用多模态模型补读";
                case "media" -> "正在处理公式与图片";
                case "saving" -> "正在保存正文与定位";
                default -> "准备数据清洗";
            };
            job.updatedAt=System.currentTimeMillis();
            if (stageChanged || totalChanged || job.updatedAt-job.progressPersistedAt>=1_000) {
                job.progressPersistedAt=job.updatedAt;
                persist(job);
            }
        }
    }

    private static String retryStage(Job job, DocumentIngestionService.Progress progress) {
        int page = progress.currentPage();
        int attempts = job.deepSeekRetryAttempts.getOrDefault(page, 0);
        return "正在重试第 " + page + " 页（" + attempts + "/" + DocumentIngestionService.DEEPSEEK_MAX_AUTO_RETRIES + "）";
    }

    private void submit(Job job,Runnable task) {
        jobs.put(job.id,job); persist(job);
        String operation = "migration".equals(job.kind) ? "批量更新资料" : "资料图片处理";
        try { worker.execute(ModelUsageRun.wrap(operation, task)); }
        catch (RuntimeException busy) { fail(job,"文档处理队列已满，请稍后重试"); }
    }

    private void run(Job job,List<Long> ids,boolean force,boolean processMedia,boolean mediaOnly) {
        run(job,ids,force,processMedia,mediaOnly,false);
    }

    private void run(Job job,List<Long> ids,boolean force,boolean processMedia,boolean mediaOnly,boolean forceLocalScan) {
        synchronized(job) {
            job.status="running"; job.total=ids.size(); job.stage="转换 Markdown 与处理媒体";
            if ("migration".equals(job.kind)) job.remainingMigrationFiles = new LinkedHashSet<>(ids);
        }
        persist(job);
        for (Long id:ids) {
            if (Thread.currentThread().isInterrupted()) { fail(job,"任务已中断，已完成的资料保留；重试会跳过已转换版本"); return; }
            if (!claimMigrationFile(job,id)) {
                synchronized(job) { job.partial++; }
                finishFileItem(job,Map.of("id",id,"status","partial","message","该资料已有进行中或暂停的数据清洗任务"));
                continue;
            }
            Map<String,Object> item=new LinkedHashMap<>(); item.put("id",id);
            try {
                boolean selected = job.migrationFileIds != null;
                boolean scan = !mediaOnly && (selected ? files.supportsMigrationPageScan(id) : files.prefersScan(id));
                if (selected && files.hasPendingScan(id) && (!scan || job.method.cloud() || !files.hasPendingLocalScan(id))) {
                    synchronized(job) { job.partial++; }
                    finishFileItem(job,Map.of("id",id,"status","partial","error","已有待审核清洗结果，请在资料内核对"));
                    continue;
                }
                boolean localScan=forceLocalScan || !mediaOnly && force && processMedia;
                var localSession=new DocumentMediaProcessor.LocalScanSession();
                boolean resumeScan = scan && (job.method.cloud() ? files.hasUnfinishedCloudMigrationScan(id, job.method)
                        : files.hasPendingLocalScan(id) || files.hasUnfinishedScan(id));
                boolean structured = scan && (!selected || job.method.cloud() || files.prefersScan(id));
                Map<String,Object> detail=scan ? runPageBatches(job,id,structured,resumeScan,force)
                        : (mediaOnly || !force && files.isCurrentMarkdown(id) && processMedia)
                        ? files.processMedia(id,force,localScan,localSession)
                        : localScan ? files.reextract(id,processMedia,true,localSession) : files.reextract(id,processMedia);
                var media = processMedia && !scan ? finishMediaRounds(job, id, detail, localScan, localSession) : new MediaRound(detail, 0);
                detail = media.detail();
                var summary=json.valueToTree(scanSummary(detail));
                var localProgress=summary.path("localScanProgress");
                long candidates=detail.get("pendingFormulas") instanceof Number count ? count.longValue() : 0;
                boolean incomplete=media.pending()>0 || summary.path("report").path("partial").asBoolean() || summary.path("report").path("truncated").asBoolean()
                        || candidates>0 || Boolean.TRUE.equals(detail.get("pendingUpgrade")) || Boolean.TRUE.equals(detail.get("noProgress"));
                boolean staged=Boolean.TRUE.equals(detail.get("pendingUpgrade"));
                String publishedStatus=String.valueOf(detail.get("textStatus"));
                String textStatus=staged ? summary.path("status").asText(publishedStatus) : publishedStatus;
                boolean empty=staged ? DocumentTextService.STATUS_FAILED.equals(textStatus) : !DocumentTextService.STATUS_OK.equals(textStatus);
                item.put("status",empty?"failed":incomplete?"partial":"completed");
                item.put("pendingFormulas",candidates);
                if (localProgress.path("requested").asBoolean()) item.put("localScanProgress",json.convertValue(localProgress,Map.class));
                if (detail.containsKey("scanProgress")) item.put("scanProgress",detail.get("scanProgress"));
                if (Boolean.TRUE.equals(detail.get("pendingUpgrade"))) item.put("pendingUpgrade",true);
                if (detail.get("resumeMessage") instanceof String message) item.put("message",message);
                if (empty) item.put("error",detail.get("textError") instanceof String error && !error.isBlank() ? error
                        : "尚无通过质量检查的检索正文，原件和 Markdown 候选已保留");
                synchronized(job) { if (empty) job.failed++; else if (incomplete) job.partial++; }
            } catch (Exception failed) {
                item.put("status","failed"); item.put("error",safe(failed));
                synchronized(job) { job.failed++; }
            } finally {
                if ("migration".equals(job.kind)) migrationFiles.remove(id,job);
            }
            finishFileItem(job,item);
        }
        boolean indexed=updateIndex(job);
        synchronized(job) {
            job.status=job.failed>0 || job.partial>0 || !indexed?"partial":"completed";
            job.stage=job.status.equals("completed")?"Markdown、定位与检索已更新":"转换已结束，部分资料或媒体仍需核对";
        }
        persist(job);
    }

    private record MediaRound(Map<String,Object> detail, int pending) { }

    private MediaRound finishMediaRounds(Job job, Long id, Map<String,Object> detail, boolean localScan,
                                        DocumentMediaProcessor.LocalScanSession session) {
        int pending = files.pendingMediaRegions(id);
        for (int round = 0; pending > 0 && round < 100 && !Thread.currentThread().isInterrupted(); round++) {
            var progress = json.valueToTree(scanSummary(detail)).path("localScanProgress");
            synchronized (job) {
                if (job.pauseRequested()) {
                    var paused = new LinkedHashMap<>(detail);
                    paused.put("paused", true);
                    paused.put("resumeAfterPause", true);
                    return new MediaRound(paused, pending);
                }
                if (progress.path("requested").asBoolean()) {
                    job.scanProgress = Map.of("localScanProgress", json.convertValue(progress, Map.class));
                    if (progress.path("unattempted").asInt() == 0 && progress.path("retryableFailures").asInt() == 0) break;
                }
                job.stage = "继续处理公式与图片，剩余 " + pending + " 个区域";
            }
            persist(job);
            int calls = session.totalCalls();
            detail = files.processMedia(id, false, localScan, session);
            int remaining = files.pendingMediaRegions(id);
            var next = json.valueToTree(scanSummary(detail)).path("localScanProgress");
            boolean advanced = next.path("requested").asBoolean() && progress.path("requested").asBoolean()
                    && (next.path("unattempted").asInt() < progress.path("unattempted").asInt()
                    || next.path("retryableFailures").asInt() < progress.path("retryableFailures").asInt());
            boolean stalled = remaining >= pending && !advanced && session.totalCalls() == calls;
            pending = remaining;
            if (stalled) break;
        }
        var result = json.valueToTree(scanSummary(detail)).path("localScanProgress");
        if (result.path("requested").asBoolean()) synchronized (job) {
            job.scanProgress = Map.of("localScanProgress", json.convertValue(result, Map.class));
        }
        return new MediaRound(detail, pending);
    }

    private synchronized boolean claimMigrationFile(Job job,Long id) {
        if (!"migration".equals(job.kind)) return true;
        recoverPausedJobs();
        boolean occupied=jobs.values().stream().anyMatch(other -> Objects.equals(other.fileId,id) && other.holdsFile());
        return !occupied && migrationFiles.putIfAbsent(id,job)==null;
    }

    private void finishFileItem(Job job,Map<String,Object> item) {
        synchronized(job) {
            job.items.add(Map.copyOf(item));
            if (job.remainingMigrationFiles != null) job.remainingMigrationFiles.remove(item.get("id"));
            job.done++;
            job.stage="已处理 "+job.done+" / "+job.total+" 份资料";
        }
        persist(job);
    }

    private boolean updateIndex(Job job) {
        synchronized(job) { job.stage="更新分块与索引"; }
        persist(job);
        try {
            Map<String,Object> indexed=vectors.reindexChanged();
            synchronized(job) { job.index=indexed; }
            return true;
        } catch (Exception failed) {
            synchronized(job) { job.index=Map.of("updated",false,"error","向量索引未完成，可在知识库重试索引"); }
            return false;
        }
    }

    private static String safe(Exception failed) {
        String text=failed instanceof IllegalArgumentException || failed instanceof IllegalStateException?failed.getMessage():null;
        if (text==null || text.isBlank()) return "处理失败，原文件保留，可稍后重试";
        return text.replaceAll("[\\r\\n]"," ").substring(0,Math.min(240,text.length()));
    }
    private void fail(Job job,String reason) {
        synchronized(job) {
            job.status="failed"; job.stage="任务未完成"; job.error=reason;
            persist(job);
        }
    }
    private Path directory() { return jobDirectory; }
    private void persist(Job job) {
        synchronized(job) {
            job.updatedAt=System.currentTimeMillis();
            try {
                var checkpoint = job.view();
                if (!job.deepSeekRetryAttempts.isEmpty())
                    checkpoint.put(DEEPSEEK_RETRY_CHECKPOINT, job.deepSeekRetryAttempts);
                writeJobRecord(job.id, checkpoint);
            } catch(Exception ignored) { /* Processing results themselves are versioned independently of progress. */ }
        }
    }
    private void writeJobRecord(String id, Map<String,Object> snapshot) throws IOException {
        Path dir = directory();
        Files.createDirectories(dir);
        Path target = dir.resolve(id + ".json");
        Path temporary = Files.createTempFile(dir, "job-", ".tmp");
        try {
            json.writeValue(temporary.toFile(), snapshot);
            try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException unsupported) { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }
    private static void validateJobId(String id) {
        if (id==null || !id.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException("任务不存在");
    }

    private Map<String,Object> readSavedJob(String id) {
        try {
            Path file=directory().resolve(id+".json");
            if (!Files.isRegularFile(file) || Files.size(file)>4L*1024*1024) throw new IllegalArgumentException("任务不存在");
            return json.readValue(Files.readAllBytes(file),new com.fasterxml.jackson.core.type.TypeReference<>(){});
        } catch(IllegalArgumentException missing) { throw missing; }
        catch(Exception missing) { throw new IllegalArgumentException("任务不存在或记录无法读取"); }
    }

    /** Recover reservations only when the first document action needs them, without starting any saved job. */
    private void recoverPausedJobs() {
        if (recoveredPausedJobs) return;
        recoveredPausedJobs=true;
        if (!Files.isDirectory(directory())) return;
        try (var records=Files.list(directory())) {
            records.map(path -> path.getFileName().toString()).filter(name -> name.matches("[a-f0-9-]{36}\\.json"))
                    .map(name -> name.substring(0,36)).forEach(id -> {
                        try {
                            var saved=readSavedJob(id);
                            if ("paused".equals(saved.get("status"))) restorePausedJob(id,saved);
                        } catch (IllegalArgumentException unreadable) { /* An unrelated invalid record does not block new work. */ }
                    });
        } catch (java.io.IOException unavailable) { /* Without a readable directory there are no recoverable reservations. */ }
    }

    private void restorePausedJob(String id,Map<String,Object> saved) {
        String kind=String.valueOf(saved.get("kind"));
        if (!id.equals(saved.get("id")) || !pausableKind(kind) || !(saved.get("resume") instanceof Boolean resume)
                || !(saved.get("resumeAfterPause") instanceof Boolean resumeAfterPause)) return;
        long fileId=Long.parseLong(String.valueOf(saved.get("fileId")));
        if (fileId<=0) return;
        CleaningMethod method=switch(String.valueOf(saved.get("method"))) {
            case "vision" -> CleaningMethod.VISION;
            case "ocr" -> CleaningMethod.OCR;
            case DocumentIngestionService.DEEPSEEK_OCR_METHOD -> CleaningMethod.DEEPSEEK_OCR;
            case "null" -> CleaningMethod.DEFAULT;
            default -> throw new IllegalArgumentException("无法读取暂停任务的识别方式");
        };
        boolean force=Boolean.TRUE.equals(saved.get("force"));
        Job job=new Job(id,kind,bodyKey(fileId,kind,resume,force,method),fileId,resume,method,force);
        job.status="paused";
        job.stage=pausedStage(resumeAfterPause);
        job.total=1;
        job.updatedAt=saved.get("updatedAt") instanceof Number updated ? updated.longValue() : job.updatedAt;
        job.resumeAfterPause=resumeAfterPause;
        job.scanMode=Boolean.TRUE.equals(saved.get("scanMode"));
        job.pendingUpgrade=Boolean.TRUE.equals(saved.get("pendingUpgrade"));
        if (method == CleaningMethod.DEEPSEEK_OCR) restoreDeepSeekRetryAttempts(job, saved.get(DEEPSEEK_RETRY_CHECKPOINT));
        if (saved.get("error") instanceof String error) job.error=error;
        if (saved.get("pageProgress")!=null)
            job.pageProgress=json.convertValue(saved.get("pageProgress"),DocumentIngestionService.Progress.class);
        if (saved.get("scanProgress") instanceof Map<?,?> scan)
            job.scanProgress=json.convertValue(scan,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() { });
        jobs.putIfAbsent(id,job);
    }

    private static boolean validDeepSeekRetryAttempts(int attempts) {
        return attempts >= 0 && attempts <= DocumentIngestionService.DEEPSEEK_MAX_AUTO_RETRIES;
    }

    private static void restoreDeepSeekRetryAttempts(Job job, Object checkpoint) {
        if (!(checkpoint instanceof Map<?,?> entries)) return;
        for (var entry : entries.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !(entry.getValue() instanceof Integer attempts)
                    || !validDeepSeekRetryAttempts(attempts)) continue;
            try {
                int page = Integer.parseInt(key);
                if (page > 0) job.deepSeekRetryAttempts.merge(page, attempts, Math::max);
            } catch (NumberFormatException ignored) { /* Invalid counters do not reserve unrelated pages. */ }
        }
    }

    public Map<String,Object> status(String id,String kind) {
        validateJobId(id);
        Job live=jobs.get(id);
        if (live!=null && live.kind.equals(kind)) return live.view();
        var saved=readSavedJob(id);
        if (!kind.equals(saved.get("kind"))) throw new IllegalArgumentException("任务不存在");
        saved.remove(DEEPSEEK_RETRY_CHECKPOINT);
        if (List.of("queued","running","pausing").contains(saved.get("status"))) {
            saved.put("status","failed");
            if (pausableKind(kind)) { saved.put("canPause",false); saved.put("canResume",false); }
            saved.put("error",pausableKind(kind)
                    ? "应用已重启，数据清洗中断。已保存的正文和定位保留，可继续清洗剩余页"
                    : "应用已重启，任务未完成；重试会跳过已完成版本");
        }
        return saved;
    }
    @PreDestroy public void close() { worker.shutdownNow(); cloudWorker.shutdownNow(); }
}
