package org.dyh.learnhub.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.dyh.learnhub.service.FileStorageService.CleaningMethod;
import org.dyh.learnhub.service.FileStorageService.CloudFormulaReviewScan;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DocumentProcessingJobsTest {
    private static final String SOURCE = "a".repeat(64);
    private static final String ARTIFACT = "b".repeat(64);
    @TempDir Path work;
    String priorDirectory;
    FileStorageService files;
    VectorIndexService vectors;
    DocumentBlockRecognitionJobs formulaJobs;
    DocumentProcessingJobs jobs;
    @BeforeEach void setup() {
        priorDirectory=System.getProperty("user.dir"); System.setProperty("user.dir",work.toString());
        files=mock(FileStorageService.class); vectors=mock(VectorIndexService.class);
        formulaJobs=mock(DocumentBlockRecognitionJobs.class);
        when(vectors.reindexChanged()).thenReturn(Map.of("configured",false,"reason","未配置嵌入，关键词与结构分块可用"));
        jobs=new DocumentProcessingJobs(files,vectors,formulaJobs);
    }
    @AfterEach void cleanup() { jobs.close(); System.setProperty("user.dir",priorDirectory); }
    private Map<String,Object> completed(String id,String kind) throws Exception {
        long deadline=System.nanoTime()+Duration.ofSeconds(5).toNanos();
        Map<String,Object> state;
        do {
            state=jobs.status(id,kind);
            if (!List.of("queued","running","pausing").contains(state.get("status"))) return state;
            Thread.sleep(10);
        } while(System.nanoTime()<deadline);
        throw new AssertionError("synthetic job did not finish");
    }

    private static DocumentBlockRecognitionJobs.Status queuedFormulaReview(String version) {
        return new DocumentBlockRecognitionJobs.Status("synthetic-review", "queued", 0, 1, 0, 0, 0, 0, 0,
                "cloud_formula_review", null, version, SOURCE, ARTIFACT, null, null, false);
    }

    @Test void resetRetiresOnlyTheSelectedPausedScanIncludingItsResumeRecord() throws Exception {
        String pausedId = java.util.UUID.randomUUID().toString();
        Path directory = Files.createDirectories(work.resolve("uploads/.derived/document-jobs"));
        Files.writeString(directory.resolve(pausedId + ".json"), """
                {"id":"%s","fileId":"17","kind":"extraction","status":"paused","resume":false,"resumeAfterPause":true}
                """.formatted(pausedId));
        when(files.resetScanResults(17L, "stale")).thenThrow(new IllegalStateException("扫描结果已变化"));
        when(files.resetScanResults(17L, ARTIFACT)).thenReturn(Map.of("reset", true));
        assertThrows(IllegalStateException.class, () -> jobs.resetScanResults(17L, "stale"));
        assertEquals("paused", jobs.status(pausedId, "extraction").get("status"));
        jobs.close();
        jobs = new DocumentProcessingJobs(files, vectors, formulaJobs);
        assertEquals(1, jobs.activeCleaningJobs().size());
        assertEquals(Map.of("reset", true), jobs.resetScanResults(17L, ARTIFACT));
        assertTrue(jobs.activeCleaningJobs().isEmpty());
        assertEquals(false, jobs.resume(pausedId, "extraction").get("canResume"));
        jobs.close();
        jobs = new DocumentProcessingJobs(files, vectors, formulaJobs);
        assertTrue(jobs.activeCleaningJobs().isEmpty());
        assertEquals("cancelled", jobs.resume(pausedId, "extraction").get("status"));
        verify(files, never()).extractInBackground(eq(17L), anyBoolean(), anyBoolean(), any(), anyBoolean(), any());
    }

    @Test void resetRejectsPendingMembersOfABatchButAllowsUnrelatedFiles() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(files.markdownCandidates(false, false)).thenReturn(List.of(11L, 12L));
        when(files.reextract(11L, false)).thenAnswer(call -> {
            started.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return Map.of("textStatus", "ok");
        });
        when(files.reextract(12L, false)).thenReturn(Map.of("textStatus", "ok"));
        when(files.resetScanResults(13L, ARTIFACT)).thenReturn(Map.of("reset", true));
        var migration = jobs.startMigration(false, false);
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, () -> jobs.resetScanResults(11L, ARTIFACT));
            assertThrows(IllegalStateException.class, () -> jobs.resetScanResults(12L, ARTIFACT));
            assertEquals(Map.of("reset", true), jobs.resetScanResults(13L, ARTIFACT));
            verify(files, never()).resetScanResults(12L, ARTIFACT);
        } finally { release.countDown(); }
        assertEquals("completed", completed(migration.get("id").toString(), "migration").get("status"));
    }

    @Test void deepSeekReportsHalfPageRepairWithoutReplayingAnUnfinishedCloudJob() throws Exception {
        var coverage = Map.of("totalPages", 2, "processedPages", 2, "partial", true);
        var candidate = Map.of("pipelineVersion", DocumentIngestionService.DEEPSEEK_OCR_PIPELINE_VERSION,
                "status", "ok", "completedPages", 1, "report", coverage);
        var repairing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(files.extractInBackground(eq(8L), eq(true), anyBoolean(), any(), eq(false), eq(CleaningMethod.DEEPSEEK_OCR)))
                .thenAnswer(call -> {
                    java.util.function.Consumer<DocumentIngestionService.Progress> progress = call.getArgument(3);
                    progress.accept(new DocumentIngestionService.Progress("repairing", 1, 2, 2));
                    repairing.countDown();
                    assertTrue(release.await(3, TimeUnit.SECONDS));
                    return Map.of("textStatus", "empty", "pendingUpgrade", true, "scanProgress", candidate);
                });

        String id = jobs.startCleaning(8L, false, false, CleaningMethod.DEEPSEEK_OCR).get("id").toString();
        try {
            assertTrue(repairing.await(3, TimeUnit.SECONDS));
            assertEquals("DeepSeek OCR 正在分区补扫", jobs.status(id, "extraction").get("stage"));
        } finally { release.countDown(); }
        var state = completed(id, "extraction");
        assertEquals("deepseek_ocr", state.get("method"));
        assertEquals("partial", state.get("status"));
        assertEquals(true, state.get("pendingUpgrade"));
        verify(files).extractInBackground(eq(8L), eq(true), eq(false), any(), eq(false), eq(CleaningMethod.DEEPSEEK_OCR));
        verify(files, never()).extractInBackground(eq(8L), eq(true), eq(true), any(), eq(false), eq(CleaningMethod.DEEPSEEK_OCR));
        verify(vectors, never()).reindexChanged();
        verifyNoInteractions(formulaJobs);
    }

    @Test void completeCloudScanSchedulesTheExactSavedCandidateEvenWhileAwaitingPublication() throws Exception {
        var queued = queuedFormulaReview("candidate");
        when(formulaJobs.startAutomaticCloudFormulaReview(8L, "candidate", SOURCE, ARTIFACT)).thenReturn(queued);
        var scan = Map.of("pipelineVersion", DocumentIngestionService.DEEPSEEK_OCR_PIPELINE_VERSION,
                "status", "ok", "completedPages", 2, "report", Map.of("totalPages", 2, "processedPages", 2, "partial", false));
        when(files.extractInBackground(eq(8L), eq(true), eq(false), any(), eq(false), eq(CleaningMethod.DEEPSEEK_OCR)))
                .thenReturn(Map.of("textStatus", "failed", "pendingUpgrade", true,
                        "scanProgress", scan, "pendingFormulas",1L,
                        "cloudFormulaReviewScan", new CloudFormulaReviewScan("candidate", SOURCE, ARTIFACT)));

        var task = jobs.startCleaning(8L, false, false, CleaningMethod.DEEPSEEK_OCR);
        var id = task.get("id").toString();
        var state = completed(id, "extraction");
        assertEquals("partial", state.get("status"));
        assertEquals(queued, state.get("formulaReview"));
        assertEquals(queued, jobs.status(id, "extraction").get("formulaReview"));
        assertEquals(queued, jobs.pause(id, "extraction").get("formulaReview"));
        assertEquals(queued, jobs.resume(id, "extraction").get("formulaReview"));
        jobs.close();
        jobs = new DocumentProcessingJobs(files, vectors, formulaJobs);
        var saved = (Map<?, ?>) jobs.status(id, "extraction").get("formulaReview");
        assertEquals("candidate", saved.get("version"));
        assertEquals(SOURCE, saved.get("sourceRevision"));
        assertEquals(ARTIFACT, saved.get("artifactRevision"));
        verify(formulaJobs, times(1)).startAutomaticCloudFormulaReview(8L, "candidate", SOURCE, ARTIFACT);
        verifyNoInteractions(vectors);
    }

    @Test void unavailableFormulaFollowUpLeavesTheSavedScanSuccessfulAndUnchangedResumeStartsNothing() throws Exception {
        when(files.extractInBackground(eq(18L), eq(true), eq(false), any())).thenReturn(
                Map.of("textStatus", "ok", "extraction", scanSummary(2,2,2,false),
                        "cloudFormulaReviewScan", new CloudFormulaReviewScan("published", SOURCE, ARTIFACT)));
        when(formulaJobs.startAutomaticCloudFormulaReview(18L, "published", SOURCE, ARTIFACT))
                .thenThrow(new IllegalStateException("synthetic enqueue unavailable"));
        var first = completed(jobs.startStructure(18L, false).get("id").toString(), "structure");
        assertEquals("completed", first.get("status"));
        assertFalse(first.containsKey("formulaReview"));

        when(files.extractInBackground(eq(18L), eq(true), eq(true), any())).thenReturn(
                Map.of("textStatus", "ok", "extraction", scanSummary(2,2,2,false), "noProgress", true));
        var reused = completed(jobs.startStructure(18L, true).get("id").toString(), "structure");
        assertEquals("partial", reused.get("status"));
        assertFalse(reused.containsKey("formulaReview"));
        verify(formulaJobs, times(1)).startAutomaticCloudFormulaReview(18L, "published", SOURCE, ARTIFACT);
    }

    @Test void duplicateMigrationRejoinsAndAFileFailureDoesNotDiscardOtherResults() throws Exception {
        var started=new CountDownLatch(1); var release=new CountDownLatch(1);
        when(files.markdownCandidates(false,true)).thenReturn(List.of(11L,12L));
        when(files.reextract(11L,true)).thenAnswer(call -> {
            started.countDown(); assertTrue(release.await(2,TimeUnit.SECONDS));
            return Map.of("textStatus","ok","extraction",Map.of("report",Map.of("partial",false)));
        });
        when(files.reextract(12L,true)).thenThrow(new IllegalStateException("合成转换失败，旧版本保留"));
        String id=jobs.startMigration(false,true).get("id").toString();
        assertTrue(started.await(2,TimeUnit.SECONDS));
        try {
            assertEquals(id,jobs.startMigration(false,true).get("id"));
            assertThrows(IllegalStateException.class,() -> jobs.startMigration(false,true,CleaningMethod.OCR,List.of(11L)));
            assertThrows(IllegalArgumentException.class,() -> jobs.startMigration(false,true,CleaningMethod.DEEPSEEK_OCR,null));
        } finally { release.countDown(); }
        var state=completed(id,"migration");
        assertEquals("partial",state.get("status")); assertEquals(2,state.get("done")); assertEquals(1,state.get("failed"));
        verify(vectors,times(1)).reindexChanged();
        var index=(Map<?,?>)state.get("index"); assertEquals(false,index.get("configured"));
        jobs.close(); jobs=new DocumentProcessingJobs(files,vectors,formulaJobs);
        assertEquals("partial",jobs.status(id,"migration").get("status"),"progress survives a process restart");
    }

    @Test void alreadyConvertedMediaUsesRetainedRegionsAndReportsPendingWork() throws Exception {
        when(files.markdownCandidates(false,true)).thenReturn(List.of(8L)); when(files.isCurrentMarkdown(8L)).thenReturn(true);
        when(files.processMedia(eq(8L),eq(false),eq(false),any(DocumentMediaProcessor.LocalScanSession.class))).thenReturn(Map.of("textStatus","ok","extraction",Map.of("report",Map.of("partial",true))));
        String id=jobs.startMigration(false,true).get("id").toString();
        assertEquals("partial",completed(id,"migration").get("status"));
        verify(files).processMedia(eq(8L),eq(false),eq(false),any(DocumentMediaProcessor.LocalScanSession.class)); verify(files,never()).reextract(anyLong(),anyBoolean());
    }

    @Test void deepSeekMigrationUsesIndependentFileAttemptsAndRetainsExistingDrafts() throws Exception {
        var method = CleaningMethod.DEEPSEEK_OCR;
        for (long id : List.of(41L,42L,43L)) when(files.supportsMigrationPageScan(id)).thenReturn(true);
        when(files.hasUnfinishedCloudMigrationScan(42L,method)).thenReturn(true);
        when(files.hasPendingScan(43L)).thenReturn(true);
        var candidate = Map.of("status","ok","pipelineVersion",DocumentIngestionService.DEEPSEEK_OCR_PIPELINE_VERSION,
                "completedPages",2,"report",Map.of("totalPages",2,"processedPages",2,"partial",false));
        when(files.extractInBackground(eq(41L),eq(true),eq(false),any(),eq(false),eq(method))).thenAnswer(call -> {
            FileStorageService.PauseAwareProgress listener = call.getArgument(3);
            listener.recordDeepSeekRetry(1,1);
            assertEquals(Map.of(1,1),listener.deepSeekRetryAttempts());
            return Map.of("textStatus","pending","pendingUpgrade",true,"scanProgress",candidate);
        });
        when(files.extractInBackground(eq(42L),eq(true),eq(true),any(),eq(false),eq(method))).thenAnswer(call -> {
            FileStorageService.PauseAwareProgress listener = call.getArgument(3);
            assertTrue(listener.deepSeekRetryAttempts().isEmpty(),"retry counts must not cross file boundaries");
            throw new IllegalStateException("DeepSeek OCR 账户余额不足");
        });
        when(files.reextract(44L,true)).thenReturn(Map.of("textStatus","ok"));
        when(files.isCurrentMarkdown(45L)).thenReturn(true);
        when(files.processMedia(eq(45L),eq(false),eq(false),any(DocumentMediaProcessor.LocalScanSession.class)))
                .thenReturn(Map.of("textStatus","ok"));

        var selected = List.of(41L,42L,43L,44L,45L);
        assertThrows(IllegalArgumentException.class,() -> jobs.startMigration(false,true,method,List.of()));
        assertThrows(IllegalArgumentException.class,() -> jobs.startMigration(false,true,method,List.of(0L)));
        var job=completed(jobs.startMigration(false,true,method,List.of(41L,42L,42L,43L,44L,45L))
                .get("id").toString(),"migration");
        assertEquals("deepseek_ocr",job.get("method"));
        assertEquals(selected,job.get("fileIds"));
        assertEquals("partial",job.get("status"));
        assertEquals(2,job.get("partial"));
        assertEquals(1,job.get("failed"));
        var items=(List<?>)job.get("items");
        assertEquals(true,((Map<?,?>)items.get(0)).get("pendingUpgrade"));
        assertEquals("DeepSeek OCR 账户余额不足",((Map<?,?>)items.get(1)).get("error"));
        assertEquals("已有待审核清洗结果，请在资料内核对",((Map<?,?>)items.get(2)).get("error"));
        verify(files,never()).extractInBackground(longThat(id -> id>=43),anyBoolean(),anyBoolean(),any(),anyBoolean(),any());
        verify(files,never()).markdownCandidates(anyBoolean(),anyBoolean());
        verify(files).reextract(44L,true);
        verify(files).processMedia(eq(45L),eq(false),eq(false),any(DocumentMediaProcessor.LocalScanSession.class));
    }

    @Test void localAndMultimodalMigrationUseTheSelectedPageRecognition() throws Exception {
        var candidate = Map.of("status","ok","pipelineVersion",DocumentIngestionService.VISION_PIPELINE_VERSION,
                "completedPages",1,"report",Map.of("totalPages",1,"processedPages",1,"partial",false));
        when(files.supportsMigrationPageScan(46L)).thenReturn(true);
        when(files.extractInBackground(eq(46L),eq(true),eq(false),any(),eq(false),eq(CleaningMethod.VISION)))
                .thenReturn(Map.of("textStatus","ok","pendingUpgrade",true,"scanProgress",candidate));
        var vision=completed(jobs.startMigration(false,true,CleaningMethod.VISION,List.of(46L)).get("id").toString(),"migration");
        assertEquals("vision",vision.get("method"));
        assertEquals("partial",vision.get("status"));

        when(files.prefersScan(47L)).thenReturn(true);
        when(files.supportsMigrationPageScan(47L)).thenReturn(true);
        when(files.extractInBackground(eq(47L),eq(true),eq(false),any(),eq(false),eq(CleaningMethod.OCR)))
                .thenReturn(Map.of("textStatus","ok","extraction",scanSummary(1,1,1,false)));
        var local=completed(jobs.startMigration(false,true,CleaningMethod.OCR,List.of(47L)).get("id").toString(),"migration");
        assertEquals("ocr",local.get("method"));
        assertEquals("completed",local.get("status"));
        verify(files).extractInBackground(eq(47L),eq(true),eq(false),any(),eq(false),eq(CleaningMethod.OCR));
        verify(files).extractInBackground(eq(46L),eq(true),eq(false),any(),eq(false),eq(CleaningMethod.VISION));
    }

    @Test void epubCleaningContinuesAcrossImageBatchesAndExposesTheFinalCounts() throws Exception {
        long id = 73L;
        when(files.supportsEpubImageScan(id)).thenReturn(true);
        var partial = Map.of("requested", true, "regions", 3, "unattempted", 1, "actualAttempted", 2);
        var done = Map.of("requested", true, "regions", 3, "unattempted", 0, "actualAttempted", 3);
        when(files.processMedia(eq(id), eq(false), eq(true), any(DocumentMediaProcessor.LocalScanSession.class)))
                .thenReturn(Map.of("textStatus", "ok", "extraction", Map.of("localScanProgress", partial)),
                        Map.of("textStatus", "ok", "extraction", Map.of("localScanProgress", done)));
        when(files.pendingMediaRegions(id)).thenReturn(1, 0);
        var result = completed(jobs.startExtraction(id, false).get("id").toString(), "extraction");
        assertEquals("completed", result.get("status"));
        assertEquals(done, ((Map<?,?>) result.get("scanProgress")).get("localScanProgress"));
        verify(files, times(2)).processMedia(eq(id), eq(false), eq(true), any(DocumentMediaProcessor.LocalScanSession.class));
    }

    @Test void explicitJobsContinuePendingRegionsAndReuseTheSuccessfulResults() throws Exception {
        when(files.markdownCandidates(false,true)).thenReturn(List.of(8L)); when(files.isCurrentMarkdown(8L)).thenReturn(true);
        var partial=Map.<String,Object>of("textStatus","ok","extraction",Map.of("report",Map.of("partial",true)));
        var finished=Map.<String,Object>of("textStatus","ok","extraction",Map.of("report",Map.of("partial",false)));
        when(files.processMedia(eq(8L),eq(false),eq(false),any(DocumentMediaProcessor.LocalScanSession.class))).thenReturn(partial,partial,finished);
        when(files.pendingMediaRegions(8L)).thenReturn(25,13,0);
        String id=jobs.startMigration(false,true).get("id").toString();
        assertEquals("completed",completed(id,"migration").get("status"));
        verify(files,times(3)).processMedia(eq(8L),eq(false),eq(false),any(DocumentMediaProcessor.LocalScanSession.class)); verify(vectors,times(1)).reindexChanged();
    }

    @Test void localScanCannotSilentlyRejoinAnOrdinaryMediaJobButDuplicateLocalRequestsRejoin() throws Exception {
        var ordinaryStarted=new CountDownLatch(1); var ordinaryRelease=new CountDownLatch(1);
        var result=Map.<String,Object>of("textStatus","ok","extraction",Map.of("report",Map.of("partial",false)));
        when(files.processMedia(eq(8L),eq(false),eq(false),any(DocumentMediaProcessor.LocalScanSession.class))).thenAnswer(call -> {
            ordinaryStarted.countDown(); assertTrue(ordinaryRelease.await(5,TimeUnit.SECONDS)); return result;
        });
        String ordinary=jobs.startMedia(8L,false).get("id").toString();
        try {
            assertTrue(ordinaryStarted.await(5,TimeUnit.SECONDS));
            assertThrows(IllegalArgumentException.class,() -> jobs.startMedia(8L,false,true));
            assertEquals(ordinary,jobs.startMedia(8L,false).get("id"));
        } finally { ordinaryRelease.countDown(); }
        assertEquals("completed",completed(ordinary,"media").get("status"));

        var localStarted=new CountDownLatch(1); var localRelease=new CountDownLatch(1);
        when(files.processMedia(eq(8L),eq(false),eq(true),any(DocumentMediaProcessor.LocalScanSession.class))).thenAnswer(call -> {
            localStarted.countDown(); assertTrue(localRelease.await(5,TimeUnit.SECONDS)); return result;
        });
        String local=jobs.startMedia(8L,false,true).get("id").toString();
        try {
            assertTrue(localStarted.await(5,TimeUnit.SECONDS));
            assertEquals(local,jobs.startMedia(8L,false,true).get("id"));
            assertThrows(IllegalArgumentException.class,() -> jobs.startMedia(8L,false));
        } finally { localRelease.countDown(); }
        assertEquals("completed",completed(local,"media").get("status"));
        verify(files,times(1)).processMedia(eq(8L),eq(false),eq(false),any(DocumentMediaProcessor.LocalScanSession.class));
        verify(files,times(1)).processMedia(eq(8L),eq(false),eq(true),any(DocumentMediaProcessor.LocalScanSession.class));
    }

    @Test void targetedLocalScanKeepsItsFlagAcrossAllMediaRoundsWithoutExternalForce() throws Exception {
        var partial=Map.<String,Object>of("textStatus","ok","extraction",Map.of("report",Map.of("partial",true)));
        var finished=Map.<String,Object>of("textStatus","ok","extraction",Map.of("report",Map.of("partial",false)));
        when(files.processMedia(eq(8L),eq(false),eq(true),any(DocumentMediaProcessor.LocalScanSession.class))).thenReturn(partial,partial,finished);
        when(files.pendingMediaRegions(8L)).thenReturn(24,12,0);
        String id=jobs.startMedia(8L,false,true).get("id").toString();
        assertEquals("completed",completed(id,"media").get("status"));
        verify(files,times(3)).processMedia(eq(8L),eq(false),eq(true),any(DocumentMediaProcessor.LocalScanSession.class));
        verify(files,never()).processMedia(anyLong(),anyBoolean());
        verify(files,never()).processMedia(anyLong(),eq(true),anyBoolean());
        verify(files,never()).processMedia(anyLong(),eq(true),anyBoolean(),any(DocumentMediaProcessor.LocalScanSession.class));
        verify(files,never()).reextract(anyLong(),anyBoolean(),anyBoolean());
        verify(vectors,times(1)).reindexChanged();
    }

    @Test void twoBatchesOfQualityFailuresStillAdvanceFreshCoverageAndDoNotStarveLaterImages() throws Exception {
        when(files.processMedia(eq(45L),eq(false),eq(true),any(DocumentMediaProcessor.LocalScanSession.class))).thenReturn(localDetail(26,0,12,14,12,0,0),
                localDetail(26,0,24,2,24,0,0),localDetail(26,2,26,0,24,0,0));
        when(files.pendingMediaRegions(45L)).thenReturn(26,26,24);
        var state=completed(jobs.startMedia(45L,false,true).get("id").toString(),"media");
        assertEquals("partial",state.get("status")); assertEquals(0,state.get("failed"));
        verify(files,times(3)).processMedia(eq(45L),eq(false),eq(true),any(DocumentMediaProcessor.LocalScanSession.class));
        var progress=(Map<?,?>)((Map<?,?>)((List<?>)state.get("items")).getFirst()).get("localScanProgress");
        assertEquals(26,progress.get("actualAttempted")); assertEquals(0,progress.get("unattempted"));
        assertEquals(24,progress.get("needsReview"));
    }

    @Test void boundedRequestRetriesCountAsProgressWithoutCallingAReviewOrExhaustedFailureAgain() throws Exception {
        when(files.processMedia(eq(46L),eq(false),eq(true),any(DocumentMediaProcessor.LocalScanSession.class))).thenReturn(localDetail(13,1,13,0,0,12,12),localDetail(13,1,13,0,0,12,0));
        when(files.pendingMediaRegions(46L)).thenReturn(12);
        assertEquals("partial",completed(jobs.startMedia(46L,false,true).get("id").toString(),"media").get("status"));
        verify(files,times(2)).processMedia(eq(46L),eq(false),eq(true),any(DocumentMediaProcessor.LocalScanSession.class));
    }

    private static Map<String,Object> localDetail(int regions,int completed,int attempted,int fresh,int review,int failed,int retryable) {
        return Map.of("textStatus","ok","extraction",Map.of("report",Map.of("partial",true),"localScanProgress",
                new DocumentMediaProcessor.LocalScanProgress(true,regions,completed,attempted,fresh,review,failed,retryable)));
    }

    @Test void newTaskSharesOneRetryBudgetAndFailedRequestsStillAdvanceAcrossSeveralOldFailureBatches() throws Exception {
        var sessions=new java.util.ArrayList<DocumentMediaProcessor.LocalScanSession>();
        when(files.processMedia(eq(47L),eq(false),eq(true),any(DocumentMediaProcessor.LocalScanSession.class))).thenAnswer(call -> {
            DocumentMediaProcessor.LocalScanSession session=call.getArgument(3); sessions.add(session);
            session.attempted("synthetic-image-"+sessions.size());
            int retryable=sessions.size()<3?26:sessions.size()==3?14:0;
            return localDetail(26,0,26,0,0,26,retryable);
        });
        when(files.pendingMediaRegions(47L)).thenReturn(26);
        var state=completed(jobs.startMedia(47L,false,true).get("id").toString(),"media");
        assertEquals("partial",state.get("status")); assertEquals(4,sessions.size());
        assertTrue(sessions.stream().allMatch(session -> session==sessions.getFirst()));
        assertEquals(4,sessions.getFirst().totalCalls());
        verify(files,times(4)).processMedia(eq(47L),eq(false),eq(true),any(DocumentMediaProcessor.LocalScanSession.class));
    }

    @Test void continuationStopsIfTheRoundCannotReducePendingWork() throws Exception {
        when(files.processMedia(eq(8L),eq(false),eq(false),any(DocumentMediaProcessor.LocalScanSession.class))).thenReturn(Map.of("textStatus","ok","extraction",Map.of("report",Map.of("partial",true))));
        when(files.pendingMediaRegions(8L)).thenReturn(2);
        String id=jobs.startMedia(8L,false).get("id").toString();
        assertEquals("partial",completed(id,"media").get("status"));
        verify(files,times(2)).processMedia(eq(8L),eq(false),eq(false),any(DocumentMediaProcessor.LocalScanSession.class));
    }

    @Test void duplicateStructureRequestRejoinsAndReportsUnreviewedFormulas() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(files.extractInBackground(eq(8L),eq(true),eq(false),any())).thenAnswer(call -> {
            started.countDown();
            assertTrue(release.await(2, TimeUnit.SECONDS));
            return Map.of("textStatus", "ok", "pendingFormulas", 1,
                    "extraction", Map.of("report", Map.of("partial", false)));
        });
        var task = jobs.startStructure(8L);
        String id = task.get("id").toString();
        assertEquals("8", task.get("fileId"));
        assertTrue(started.await(2, TimeUnit.SECONDS));
        assertEquals(id, jobs.startStructure(8L).get("id"));
        release.countDown();
        var finished = completed(id, "structure");
        assertEquals("partial", finished.get("status"));
        assertEquals(1, finished.get("done"));
        assertTrue(finished.get("stage").toString().contains("1 处公式待核对"));
        verify(files).extractInBackground(eq(8L),eq(true),eq(false),any());
        verify(files, never()).processMedia(anyLong(), anyBoolean());
        verify(vectors).reindexChanged();
    }

    @Test void resumeReportsLivePageProgressAndRejectsConflictingWorkForTheSameFile() throws Exception {
        var started=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        when(files.extractInBackground(eq(22L),eq(false),eq(true),any())).thenAnswer(call -> {
            Consumer<DocumentIngestionService.Progress> progress=call.getArgument(3);
            progress.accept(new DocumentIngestionService.Progress("extracting",9,431,10));
            progress.accept(new DocumentIngestionService.Progress("preparing",0,0,0));
            started.countDown();
            assertTrue(release.await(3,TimeUnit.SECONDS));
            progress.accept(new DocumentIngestionService.Progress("saving",21,431,0));
            progress.accept(new DocumentIngestionService.Progress("extracting",20,431,21));
            return Map.of("textStatus","ok","extraction",Map.of("report",Map.of("partial",true,
                    "warnings",List.of("已达到 120 秒任务预算；再次继续抽取可处理剩余页"))));
        });
        var task=jobs.startExtraction(22L,true);
        String id=task.get("id").toString();
        try {
            assertEquals("22",task.get("fileId"));
            assertEquals(true,task.get("resume"));
            assertTrue(started.await(3,TimeUnit.SECONDS));
            var running=jobs.status(id,"extraction");
            assertEquals("running",running.get("status"));
            assertEquals(0,running.get("done"));
            assertEquals(1,running.get("total"));
            assertEquals("正在识别第 10 页",running.get("stage"));
            assertEquals(Map.of("stage","extracting","completedPages",9,"totalPages",431,"currentPage",10),running.get("pageProgress"));
            assertEquals(id,jobs.startExtraction(22L,true).get("id"));
            assertThrows(IllegalArgumentException.class,() -> jobs.startExtraction(22L,false));
            assertThrows(IllegalArgumentException.class,() -> jobs.startStructure(22L,true));
            assertThrows(IllegalArgumentException.class,() -> jobs.startMedia(22L,false));
        } finally {
            release.countDown();
        }
        var finished=completed(id,"extraction");
        assertEquals("partial",finished.get("status"));
        assertEquals("本批达到 120 秒预算，可继续抽取剩余页",finished.get("stage"));
        assertEquals(1,finished.get("done"));
        assertEquals(Map.of("stage","saving","completedPages",21,"totalPages",431,"currentPage",0),finished.get("pageProgress"));
        verify(files).extractInBackground(eq(22L),eq(false),eq(true),any());
        verify(vectors).reindexChanged();
        jobs.close();
        jobs=new DocumentProcessingJobs(files,vectors,formulaJobs);
        assertEquals(finished.get("pageProgress"),jobs.status(id,"extraction").get("pageProgress"));
    }

    @Test void noGainKeepsPriorResultAndDoesNotRefreshTheIndex() throws Exception {
        String reason="本批未增加通过质量校验的页面。已保留上次正文和定位";
        when(files.extractInBackground(eq(23L),eq(false),eq(true),any())).thenReturn(
                Map.of("textStatus","ok","noProgress",true,"resumeMessage",reason));
        String id=jobs.startExtraction(23L,true).get("id").toString();
        var finished=completed(id,"extraction");
        assertEquals("partial",finished.get("status"));
        assertEquals(reason,finished.get("stage"));
        var item=(Map<?,?>)((List<?>)finished.get("items")).getFirst();
        assertEquals(true,item.get("noProgress"));
        verify(files).extractInBackground(eq(23L),eq(false),eq(true),any());
        verifyNoInteractions(vectors);
    }

    private Map<String,Object> scanSummary(int completed,int processed,int total,boolean partial) {
        return Map.of("pipelineVersion",DocumentIngestionService.STRUCTURED_PIPELINE_VERSION,"completedPages",completed,
                "report",Map.of("totalPages",total,"processedPages",processed,"partial",partial));
    }

    @Test void configuredDefaultScanContinuesCandidateBatchesAndClearsPendingStatusAfterPromotion() throws Exception {
        when(files.prefersScan(31L)).thenReturn(true);
        when(files.extractInBackground(eq(31L),eq(false),eq(false),any())).thenReturn(Map.of("textStatus","ok",
                "pendingUpgrade",true,"scanProgress",scanSummary(20,20,25,true),
                "extraction",Map.of("completedPages",25,"report",Map.of("totalPages",25,"partial",false))));
        when(files.extractInBackground(eq(31L),eq(false),eq(true),any())).thenReturn(Map.of("textStatus","ok",
                "extraction",scanSummary(25,25,25,false)));
        var task=jobs.startExtraction(31L,false);
        assertEquals(true,task.get("scanMode"));
        var state=completed(task.get("id").toString(),"extraction");
        assertEquals("completed",state.get("status"));
        assertEquals(false,state.get("pendingUpgrade"));
        assertEquals(25,((Map<?,?>)state.get("scanProgress")).get("completedPages"));
        verify(files).extractInBackground(eq(31L),eq(false),eq(false),any());
        verify(files).extractInBackground(eq(31L),eq(false),eq(true),any());
        verify(vectors).reindexChanged();
    }

    @Test void stalledCandidateDoesNotSpinOrReindexTheOldPublishedVersion() throws Exception {
        var pending=Map.<String,Object>of("textStatus","ok","pendingUpgrade",true,
                "scanProgress",scanSummary(20,21,25,true),"resumeMessage","扫描候选已保留");
        when(files.extractInBackground(eq(32L),eq(true),anyBoolean(),any())).thenReturn(pending);
        var state=completed(jobs.startStructure(32L,false).get("id").toString(),"structure");
        assertEquals("partial",state.get("status"));
        assertEquals(true,state.get("pendingUpgrade"));
        verify(files,times(2)).extractInBackground(eq(32L),eq(true),anyBoolean(),any());
        verifyNoInteractions(vectors);
    }

    @Test void migrationResumesPersistedScanCandidateAndDoesNotIssueAnExternalMediaRound() throws Exception {
        when(files.markdownCandidates(true,true)).thenReturn(List.of(33L));
        when(files.prefersScan(33L)).thenReturn(true);
        when(files.hasPendingLocalScan(33L)).thenReturn(true);
        when(files.extractInBackground(eq(33L),eq(true),eq(true),any(),eq(true))).thenReturn(Map.of("textStatus","ok",
                "extraction",scanSummary(25,25,25,false)));
        var state=completed(jobs.startMigration(true,true).get("id").toString(),"migration");
        assertEquals("completed",state.get("status"));
        verify(files).extractInBackground(eq(33L),eq(true),eq(true),any(),eq(true));
        verify(files,never()).processMedia(anyLong(),anyBoolean());
        verify(files,never()).pendingMediaRegions(anyLong());
    }

    @Test void migrationReportsFormulaReviewEvenWhenAllScannedTextPagesAreComplete() throws Exception {
        when(files.markdownCandidates(true,true)).thenReturn(List.of(34L));
        when(files.prefersScan(34L)).thenReturn(true);
        when(files.extractInBackground(eq(34L),eq(true),eq(false),any(),eq(true))).thenReturn(Map.of("textStatus","ok","pendingFormulas",2L,
                "extraction",scanSummary(1,1,1,false),
                "cloudFormulaReviewScan",new CloudFormulaReviewScan("published", SOURCE, ARTIFACT)));
        var state=completed(jobs.startMigration(true,true).get("id").toString(),"migration");
        assertEquals("partial",state.get("status"));
        assertEquals(1,state.get("partial"));
        assertEquals(2L,((Map<?,?>)((List<?>)state.get("items")).getFirst()).get("pendingFormulas"));
        assertFalse(((Map<?,?>)((List<?>)state.get("items")).getFirst()).containsKey("formulaReview"));
        verify(files,times(1)).extractInBackground(eq(34L),eq(true),eq(false),any(),eq(true));
        verifyNoInteractions(formulaJobs);
    }

    @Test void visionCleaningContinuesWithTheSameEngineAndLeavesCandidatesOutOfTheIndex() throws Exception {
        var first=Map.of("pipelineVersion",DocumentIngestionService.VISION_PIPELINE_VERSION,"status","ok",
                "completedPages",1,"report",Map.of("totalPages",2,"processedPages",1,"partial",true));
        var finished=Map.of("pipelineVersion",DocumentIngestionService.VISION_PIPELINE_VERSION,"status","ok",
                "completedPages",2,"report",Map.of("totalPages",2,"processedPages",2,"partial",false));
        when(files.extractInBackground(eq(50L),eq(true),eq(false),any(),eq(true),eq(CleaningMethod.VISION)))
                .thenReturn(Map.of("textStatus","failed","pendingUpgrade",true,"scanProgress",first));
        when(files.extractInBackground(eq(50L),eq(true),eq(true),any(),eq(true),eq(CleaningMethod.VISION)))
                .thenReturn(Map.of("textStatus","failed","pendingUpgrade",true,"scanProgress",finished));

        var task=jobs.startCleaning(50L,false,true,CleaningMethod.VISION);
        var state=completed(task.get("id").toString(),"extraction");
        assertEquals("vision",state.get("method"));
        assertEquals("partial",state.get("status"));
        assertEquals(true,state.get("pendingUpgrade"));
        assertEquals(0,state.get("failed"));
        verify(files).extractInBackground(eq(50L),eq(true),eq(false),any(),eq(true),eq(CleaningMethod.VISION));
        verify(files).extractInBackground(eq(50L),eq(true),eq(true),any(),eq(true),eq(CleaningMethod.VISION));
        verifyNoInteractions(vectors);
    }

    @Test void forcedOfficeMigrationRequestsLocalScanWithoutForcingExternalMedia() throws Exception {
        when(files.markdownCandidates(true,true)).thenReturn(List.of(35L));
        when(files.reextract(eq(35L),eq(true),eq(true),any(DocumentMediaProcessor.LocalScanSession.class))).thenReturn(Map.of("textStatus","ok","extraction",Map.of("report",Map.of("partial",true))));
        when(files.pendingMediaRegions(35L)).thenReturn(1,0);
        when(files.processMedia(eq(35L),eq(false),eq(true),any(DocumentMediaProcessor.LocalScanSession.class))).thenReturn(Map.of("textStatus","ok","extraction",Map.of("report",Map.of("partial",false))));
        var state=completed(jobs.startMigration(true,true).get("id").toString(),"migration");
        assertEquals("completed",state.get("status"));
        verify(files).reextract(eq(35L),eq(true),eq(true),any(DocumentMediaProcessor.LocalScanSession.class));
        verify(files).processMedia(eq(35L),eq(false),eq(true),any(DocumentMediaProcessor.LocalScanSession.class));
        verify(files,never()).processMedia(eq(35L),eq(true),eq(false),any(DocumentMediaProcessor.LocalScanSession.class));
    }

    @Test void onlyForcedMigrationPropagatesGeneratedProseReplacementAcrossEveryPageRound() throws Exception {
        when(files.markdownCandidates(true,false)).thenReturn(List.of(36L));
        when(files.prefersScan(36L)).thenReturn(true);
        when(files.extractInBackground(eq(36L),eq(true),eq(false),any(),eq(true))).thenReturn(Map.of("textStatus","ok",
                "pendingUpgrade",true,"scanProgress",scanSummary(20,20,25,true)));
        when(files.extractInBackground(eq(36L),eq(true),eq(true),any(),eq(true))).thenReturn(Map.of("textStatus","ok",
                "extraction",scanSummary(25,25,25,true)));
        var state=completed(jobs.startMigration(true,false).get("id").toString(),"migration");
        assertEquals("partial",state.get("status"),"quality warnings remain visible after publication");
        verify(files).extractInBackground(eq(36L),eq(true),eq(false),any(),eq(true));
        verify(files).extractInBackground(eq(36L),eq(true),eq(true),any(),eq(true));
        verify(files,never()).extractInBackground(eq(36L),anyBoolean(),anyBoolean(),any());

        when(files.extractInBackground(eq(37L),eq(false),eq(true),any())).thenReturn(Map.of("textStatus","ok","noProgress",true));
        completed(jobs.startExtraction(37L,true).get("id").toString(),"extraction");
        verify(files).extractInBackground(eq(37L),eq(false),eq(true),any());
        verify(files,never()).extractInBackground(eq(37L),anyBoolean(),anyBoolean(),any(),anyBoolean());
    }

    @Test void explicitForcedResumePropagatesReplacementAcrossRoundsAndRejectsAnActiveDifferentMode() throws Exception {
        var started=new CountDownLatch(1); var release=new CountDownLatch(1);
        when(files.extractInBackground(eq(38L),eq(false),eq(true),any(),eq(true))).thenAnswer(call -> {
            started.countDown(); assertTrue(release.await(5,TimeUnit.SECONDS));
            var summary=new java.util.LinkedHashMap<String,Object>(scanSummary(20,22,25,true));
            summary.put("limitReasons",List.of(Map.of("code","document_capacity")));
            summary.put("canResumeCharacterLimit",true);
            return Map.of("textStatus","ok","pendingUpgrade",true,"scanProgress",summary);
        }).thenReturn(Map.of("textStatus","ok","extraction",scanSummary(25,25,25,false)));
        String id=jobs.startExtraction(38L,true,true).get("id").toString();
        try {
            assertTrue(started.await(5,TimeUnit.SECONDS));
            assertThrows(IllegalArgumentException.class,() -> jobs.startExtraction(38L,true));
            assertEquals(id,jobs.startExtraction(38L,true,true).get("id"));
        } finally { release.countDown(); }
        assertEquals("completed",completed(id,"extraction").get("status"));
        verify(files,times(2)).extractInBackground(eq(38L),eq(false),eq(true),any(),eq(true));
        verify(files,never()).extractInBackground(eq(38L),anyBoolean(),anyBoolean(),any());
    }

    @Test void currentCapacityStopsForcedResumeEvenWhenUnprocessedPagesRemain() throws Exception {
        var summary=new java.util.LinkedHashMap<String,Object>(scanSummary(20,21,25,true));
        summary.put("limitReasons",List.of(Map.of("code","document_capacity")));
        summary.put("canResumeCharacterLimit",false);
        when(files.extractInBackground(eq(39L),eq(false),eq(true),any(),eq(true)))
                .thenReturn(Map.of("textStatus","ok","pendingUpgrade",true,"scanProgress",summary));
        String id=jobs.startExtraction(39L,true,true).get("id").toString();
        assertEquals("partial",completed(id,"extraction").get("status"));
        verify(files,times(1)).extractInBackground(eq(39L),eq(false),eq(true),any(),eq(true));
        summary.put("canResumeCharacterLimit",true);
        when(files.extractInBackground(eq(40L),eq(false),eq(true),any(),eq(true)))
                .thenReturn(Map.of("textStatus","ok","pendingUpgrade",true,"scanProgress",summary));
        assertEquals("partial",completed(jobs.startExtraction(40L,true,true).get("id").toString(),"extraction").get("status"));
        verify(files,times(2)).extractInBackground(eq(40L),eq(false),eq(true),any(),eq(true));
    }

    @Test void ordinaryActiveResumeCannotSilentlyAcceptAnExplicitForcedRequest() throws Exception {
        var started=new CountDownLatch(1); var release=new CountDownLatch(1);
        when(files.extractInBackground(eq(41L),eq(false),eq(true),any())).thenAnswer(call -> {
            started.countDown(); assertTrue(release.await(5,TimeUnit.SECONDS));
            return Map.of("textStatus","ok","noProgress",true);
        });
        String id=jobs.startExtraction(41L,true).get("id").toString();
        try {
            assertTrue(started.await(5,TimeUnit.SECONDS));
            assertThrows(IllegalArgumentException.class,() -> jobs.startExtraction(41L,true,true));
            assertEquals(id,jobs.startExtraction(41L,true).get("id"));
        } finally { release.countDown(); }
        completed(id,"extraction");
        verify(files,never()).extractInBackground(eq(41L),anyBoolean(),anyBoolean(),any(),eq(true));
    }

    @Test void unsupportedFileAndExtractionFailureHaveDistinctOutcomes() throws Exception {
        when(files.extractInBackground(eq(24L),eq(false),eq(false),any())).thenReturn(
                Map.of("textStatus","unsupported","textError","暂不支持此格式"));
        when(files.extractInBackground(eq(25L),eq(false),eq(false),any())).thenReturn(
                Map.of("textStatus","failed","textError","无法读取文档"));
        var unsupported=completed(jobs.startExtraction(24L,false).get("id").toString(),"extraction");
        var failed=completed(jobs.startExtraction(25L,false).get("id").toString(),"extraction");
        assertEquals("completed",unsupported.get("status"));
        assertEquals("暂不支持此格式",unsupported.get("stage"));
        assertEquals("failed",failed.get("status"));
        assertEquals("无法读取文档",failed.get("error"));
        verifyNoInteractions(vectors);
    }

    @Test void staleRunningRecordIsInterruptedAndNeverSilentlyResumesModelCalls() throws Exception {
        String id="11111111-1111-1111-1111-111111111111";
        Path directory=work.resolve("uploads/.derived/document-jobs"); Files.createDirectories(directory);
        new com.fasterxml.jackson.databind.ObjectMapper().writeValue(directory.resolve(id+".json").toFile(),
                Map.of("id",id,"kind","media","status","running","done",0,"total",1));
        assertEquals("failed",jobs.status(id,"media").get("status"));
        var pages=Map.of("stage","extracting","completedPages",9,"totalPages",431,"currentPage",10);
        new com.fasterxml.jackson.databind.ObjectMapper().writeValue(directory.resolve(id+".json").toFile(),
                Map.of("id",id,"kind","extraction","status","running","pageProgress",pages));
        var interrupted=jobs.status(id,"extraction");
        assertEquals("failed",interrupted.get("status"));
        assertEquals(pages,interrupted.get("pageProgress"));
        verifyNoInteractions(files,vectors);
        assertThrows(IllegalArgumentException.class,()->jobs.status("../invalid","media"));
    }

    @Test void aQueuedPauseRemovesTheTaskAndPreservesTheOriginalSettingsAcrossRestart() throws Exception {
        var occupied=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        when(files.extractInBackground(eq(51L),eq(false),eq(false),any())).thenAnswer(call -> {
            occupied.countDown();
            assertTrue(release.await(3,TimeUnit.SECONDS));
            return Map.of("textStatus","unsupported");
        });
        when(files.extractInBackground(eq(52L),eq(false),eq(false),any(),eq(true),eq(CleaningMethod.OCR)))
                .thenReturn(Map.of("textStatus","unsupported"));
        String blocker=jobs.startExtraction(51L,false).get("id").toString();
        String id;
        try {
            assertTrue(occupied.await(3,TimeUnit.SECONDS));
            id=jobs.startCleaning(52L,false,true,CleaningMethod.OCR).get("id").toString();
            var paused=jobs.pause(id,"extraction");
            assertEquals("paused",paused.get("status"));
            assertEquals(true,paused.get("canResume"));
            assertEquals(false,paused.get("resumeAfterPause"));
            assertEquals(id,jobs.startCleaning(52L,false,true,CleaningMethod.OCR).get("id"));
        } finally { release.countDown(); }
        assertEquals("completed",completed(blocker,"extraction").get("status"));
        verify(files,never()).extractInBackground(eq(52L),anyBoolean(),anyBoolean(),any(),anyBoolean(),any());
        jobs.close();
        jobs=new DocumentProcessingJobs(files,vectors,formulaJobs);

        assertEquals(List.of(id),jobs.activeCleaningJobs().stream().map(job -> job.get("id")).toList());
        assertThrows(IllegalArgumentException.class,() -> jobs.startCleaning(52L,false,false,CleaningMethod.DEEPSEEK_OCR));
        assertEquals(id,jobs.resume(id,"extraction").get("id"));
        assertEquals("completed",completed(id,"extraction").get("status"));
        verify(files,times(1)).extractInBackground(eq(52L),eq(false),eq(false),any(),eq(true),eq(CleaningMethod.OCR));
        assertTrue(jobs.activeCleaningJobs().isEmpty());
    }

    @Test void deepSeekRunsWhileLocalOcrIsBlockedAndBothWorkersReserveTheirFile() throws Exception {
        var localStarted=new CountDownLatch(1);
        var cloudStarted=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        when(files.extractInBackground(eq(53L),eq(false),eq(false),any(),eq(false),eq(CleaningMethod.OCR))).thenAnswer(call -> {
            localStarted.countDown();
            assertTrue(release.await(3,TimeUnit.SECONDS));
            return Map.of("textStatus","unsupported");
        });
        when(files.extractInBackground(eq(54L),eq(true),eq(false),any(),eq(false),eq(CleaningMethod.DEEPSEEK_OCR))).thenAnswer(call -> {
            cloudStarted.countDown();
            assertTrue(release.await(3,TimeUnit.SECONDS));
            return Map.of("textStatus","unsupported");
        });
        String local=jobs.startCleaning(53L,false,false,CleaningMethod.OCR).get("id").toString();
        String cloud;
        try {
            assertTrue(localStarted.await(3,TimeUnit.SECONDS));
            cloud=jobs.startCleaning(54L,false,false,CleaningMethod.DEEPSEEK_OCR).get("id").toString();
            assertTrue(cloudStarted.await(2,TimeUnit.SECONDS));
            assertEquals("running",jobs.status(local,"extraction").get("status"));
            assertEquals("running",jobs.status(cloud,"extraction").get("status"));
            assertThrows(IllegalArgumentException.class,() -> jobs.startCleaning(53L,false,false,CleaningMethod.DEEPSEEK_OCR));
            assertThrows(IllegalArgumentException.class,() -> jobs.startCleaning(54L,false,false,CleaningMethod.OCR));
            assertEquals(cloud,jobs.startCleaning(54L,false,false,CleaningMethod.DEEPSEEK_OCR).get("id"));
        } finally { release.countDown(); }
        assertEquals("completed",completed(local,"extraction").get("status"));
        assertEquals("completed",completed(cloud,"extraction").get("status"));
    }
}
