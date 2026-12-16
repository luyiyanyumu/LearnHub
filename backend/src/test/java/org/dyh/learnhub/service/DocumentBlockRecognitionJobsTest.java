package org.dyh.learnhub.service;

import org.dyh.learnhub.ai.ModelUsageRun;
import org.dyh.learnhub.service.FileStorageService.BlockRecognitionPlan;
import org.dyh.learnhub.service.FileStorageService.BlockRecognitionRef;
import org.dyh.learnhub.service.FileStorageService.BlockRecognitionRequest;
import org.dyh.learnhub.service.FileStorageService.BlockRecognitionRevisionChanged;
import org.dyh.learnhub.service.FileStorageService.BlockRecognitionTarget;
import org.dyh.learnhub.service.FileStorageService.CloudFormulaReviewEvidence;
import org.dyh.learnhub.service.FileStorageService.FormulaRecognitionConfirmation;
import org.dyh.learnhub.service.FileStorageService.SelectedConfirmationResult;
import org.dyh.learnhub.service.FileStorageService.SelectedConfirmations;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentBlockRecognitionJobsTest {
    private static final long FILE = 71L;
    private static final String SOURCE = "a".repeat(64);
    private static final String REPORT = "b".repeat(64);
    private static final String REVIEWED = "c".repeat(64);

    @TempDir Path work;
    private String priorDirectory;
    private FileStorageService files;
    private OcrModelRouting ocrRouting;
    private DocumentVisionClient vision;
    private DocumentFormulaComparison comparison;
    private DocumentBlockRecognitionJobs jobs;

    @BeforeEach void start() {
        priorDirectory = System.getProperty("user.dir");
        System.setProperty("user.dir", work.toString());
        files = mock(FileStorageService.class);
        ocrRouting = mock(OcrModelRouting.class);
        vision = mock(DocumentVisionClient.class);
        comparison = mock(DocumentFormulaComparison.class);
        when(ocrRouting.pinBatch()).thenReturn(() -> { });
        when(vision.pinRecognitionTarget(any())).thenReturn(() -> { });
        jobs = new DocumentBlockRecognitionJobs(files, ocrRouting, vision, comparison);
    }

    @AfterEach void cleanup() {
        jobs.close();
        System.setProperty("user.dir", priorDirectory);
    }

    @Test void allBlocksShareTheirSubmittingOperationAndTheNextJobGetsItsOwnRun() throws Exception {
        var targets = List.of(target(1), target(2));
        when(files.planBlockRecognition(eq(FILE), anyString(), eq(SOURCE), eq(REPORT)))
                .thenReturn(new BlockRecognitionPlan(targets, 0));
        var observed = new java.util.concurrent.CopyOnWriteArrayList<ModelUsageRun.Run>();
        when(files.recognizeExtractionBlock(eq(FILE), any())).thenAnswer(call -> {
            observed.add(ModelUsageRun.currentOrNew("单块识别"));
            return new DocumentBlockRecognition.Preview("合成正文", "text", "ocr");
        });

        ModelUsageRun.Run request;
        try (var scope = ModelUsageRun.start("合成资料清洗")) {
            request = ModelUsageRun.currentOrNew("资料清洗");
            jobs.start(FILE, "published", SOURCE, REPORT, "ocr");
        }
        assertEquals(2, completed("published").ready());
        assertEquals(List.of(request, request), observed);

        jobs.start(FILE, "candidate", SOURCE, REPORT, "ocr");
        assertEquals(2, completed("candidate").ready());
        assertEquals(4, observed.size());
        assertEquals(observed.get(2), observed.get(3));
        assertNotEquals(request.id(), observed.get(2).id());
        assertEquals("批量重新识别", observed.get(2).label());
    }

    @Test void handlesEveryBlockAndReturnsOnlyMatchingDraftsAfterAReportUpdateAndRestart() throws Exception {
        var targets = IntStream.rangeClosed(1, 23).mapToObj(DocumentBlockRecognitionJobsTest::target).toList();
        var first = targets.getFirst();
        var failed = targets.get(1);
        var last = targets.getLast();
        when(files.planBlockRecognition(FILE, "published", SOURCE, REPORT)).thenReturn(new BlockRecognitionPlan(targets, 1));
        when(files.recognizeExtractionBlock(eq(FILE), any())).thenAnswer(call -> {
            BlockRecognitionRequest request = call.getArgument(1);
            if (request.page() == failed.block().page()) throw new IllegalStateException("合成识别失败");
            return new DocumentBlockRecognition.Preview("合成内容 " + request.page(), "text", request.method());
        });

        jobs.start(FILE, "published", SOURCE, REPORT, "ocr");
        var status = completed("published");
        assertEquals("partial", status.status());
        assertEquals(24, status.total());
        assertEquals(23, status.done());
        assertEquals(22, status.ready());
        assertEquals(1, status.failed());
        assertEquals(1, status.skipped());
        verify(ocrRouting, times(1)).pinBatch();
        verify(files, times(23)).recognizeExtractionBlock(eq(FILE), any());

        var visible = List.of(first.block(), failed.block(), last.block());
        when(files.blockRecognitionFingerprints(FILE, "published", SOURCE, REVIEWED, visible))
                .thenReturn(Map.of(first.block(), "changed", failed.block(), failed.fingerprint(), last.block(), last.fingerprint()));
        jobs.close();
        jobs = new DocumentBlockRecognitionJobs(files, ocrRouting, vision, comparison);
        assertEquals(status, jobs.latest(FILE, "published", SOURCE));
        assertNull(jobs.latest(FILE, "candidate", SOURCE));
        var visibleItems = jobs.results(FILE, "published", SOURCE, REVIEWED, visible);
        assertEquals(List.of(2, 23), visibleItems.stream().map(DocumentBlockRecognitionJobs.Item::page).toList());
        assertNotNull(visibleItems.getFirst().error());
        assertEquals("合成内容 23", visibleItems.getLast().preview().content());
        verify(files, never()).reviewExtractionBlock(anyLong(), any());
    }

    @Test void repeatedStartJoinsTheSameJobAndStopPreservesTheInFlightResult() throws Exception {
        var first = target(1);
        var entered = new CountDownLatch(1);
        var allowFinish = new CountDownLatch(1);
        var releasedVision = new CountDownLatch(1);
        when(vision.pinRecognitionTarget(any())).thenReturn(releasedVision::countDown);
        when(files.planBlockRecognition(FILE, "candidate", SOURCE, REPORT))
                .thenReturn(new BlockRecognitionPlan(List.of(first, target(2)), 0));
        when(files.recognizeExtractionBlock(eq(FILE), any())).thenAnswer(call -> {
            entered.countDown();
            assertTrue(allowFinish.await(3, TimeUnit.SECONDS));
            return new DocumentBlockRecognition.Preview("合成公式", "formula", "vision");
        });
        var started = jobs.start(FILE, "candidate", SOURCE, REPORT, "vision");
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertEquals(started.id(), jobs.start(FILE, "candidate", SOURCE, REPORT, "vision").id());
            assertThrows(IllegalArgumentException.class, () -> jobs.start(FILE, "published", SOURCE, REPORT, "ocr"));
            assertEquals("stopping", jobs.stop(FILE, "candidate", SOURCE).status());
        } finally {
            allowFinish.countDown();
        }

        var status = completed("candidate");
        assertEquals("stopped", status.status());
        assertEquals(1, status.ready());
        assertTrue(releasedVision.await(3, TimeUnit.SECONDS));
        var visible = List.of(first.block());
        when(files.blockRecognitionFingerprints(FILE, "candidate", SOURCE, REPORT, visible))
                .thenReturn(Map.of(first.block(), first.fingerprint()));
        assertEquals("合成公式", jobs.results(FILE, "candidate", SOURCE, REPORT, visible).getFirst().preview().content());
        verify(files, times(1)).recognizeExtractionBlock(eq(FILE), any());
        verify(files, never()).confirmMatchingBlockFormulas(anyLong(), anyString(), anyString(), anyString(), anyMap());
        verify(vision, times(1)).pinRecognitionTarget(any());
    }

    @Test void finalizesMatchingFormulasOnceAndKeepsOtherDraftsAcrossTheRevisionChange() throws Exception {
        var matching = target(1);
        var differing = target(2);
        var prose = target(3);
        var accepted = new DocumentBlockRecognition.Preview("x+1", "formula", "deepseek_ocr");
        var alternative = new DocumentBlockRecognition.Preview("x-1", "formula", "deepseek_ocr");
        var text = new DocumentBlockRecognition.Preview("合成正文", "text", "deepseek_ocr");
        when(files.planBlockRecognition(FILE, "candidate", SOURCE, REPORT))
                .thenReturn(new BlockRecognitionPlan(List.of(matching, differing, prose), 0));
        when(files.recognizeExtractionBlock(eq(FILE), any())).thenReturn(accepted, alternative, text);
        var formulaPreviews = Map.of(matching, accepted, differing, alternative);
        var saving = new CountDownLatch(1);
        var continueSaving = new CountDownLatch(1);
        when(files.confirmMatchingBlockFormulas(FILE, "candidate", SOURCE, REPORT, formulaPreviews)).thenAnswer(call -> {
            saving.countDown();
            assertTrue(continueSaving.await(3, TimeUnit.SECONDS));
            return new FormulaRecognitionConfirmation(1, REVIEWED);
        });

        jobs.start(FILE, "candidate", SOURCE, REPORT, "deepseek_ocr");
        try {
            assertTrue(saving.await(3, TimeUnit.SECONDS));
            assertEquals("finalizing", jobs.latest(FILE, "candidate", SOURCE).status());
            assertEquals(0, jobs.stop(FILE, "candidate", SOURCE).confirmed());
            assertEquals("finalizing", jobs.latest(FILE, "candidate", SOURCE).status());
        } finally {
            continueSaving.countDown();
        }

        var status = completed("candidate");
        assertEquals("completed", status.status());
        assertEquals(3, status.done());
        assertEquals(2, status.ready());
        assertEquals(1, status.confirmed());
        assertEquals(REPORT, status.artifactRevision());
        assertEquals(REVIEWED, status.resultingArtifactRevision());
        verify(files, times(1)).confirmMatchingBlockFormulas(FILE, "candidate", SOURCE, REPORT, formulaPreviews);

        var visible = List.of(matching.block(), differing.block(), prose.block());
        when(files.blockRecognitionFingerprints(FILE, "candidate", SOURCE, REVIEWED, visible))
                .thenReturn(Map.of(differing.block(), differing.fingerprint(), prose.block(), prose.fingerprint()));
        var remaining = jobs.results(FILE, "candidate", SOURCE, REVIEWED, visible);
        assertEquals(List.of(alternative, text), remaining.stream().map(DocumentBlockRecognitionJobs.Item::preview).toList());
        jobs.close();
        jobs = new DocumentBlockRecognitionJobs(files, ocrRouting, vision, comparison);
        assertEquals(status, jobs.latest(FILE, "candidate", SOURCE));
    }

    @Test void aCommitFailureKeepsTheFormulaAsAReviewDraft() throws Exception {
        var block = target(1);
        var preview = new DocumentBlockRecognition.Preview("x+1", "formula", "deepseek_ocr");
        when(files.planBlockRecognition(FILE, "candidate", SOURCE, REPORT)).thenReturn(new BlockRecognitionPlan(List.of(block), 0));
        when(files.recognizeExtractionBlock(eq(FILE), any())).thenReturn(preview);
        when(files.confirmMatchingBlockFormulas(FILE, "candidate", SOURCE, REPORT, Map.of(block, preview)))
                .thenThrow(new IllegalStateException("合成保存失败"));
        var visible = List.of(block.block());
        when(files.blockRecognitionFingerprints(FILE, "candidate", SOURCE, REPORT, visible))
                .thenReturn(Map.of(block.block(), block.fingerprint()));

        jobs.start(FILE, "candidate", SOURCE, REPORT, "deepseek_ocr");
        var status = completed("candidate");
        assertEquals("partial", status.status());
        assertEquals(1, status.done());
        assertEquals(1, status.ready());
        assertEquals(0, status.confirmed());
        assertNull(status.resultingArtifactRevision());
        assertEquals(preview, jobs.results(FILE, "candidate", SOURCE, REPORT, visible).getFirst().preview());
    }

    @Test void cloudReviewUsesExistingLatexAndCropsAndLeavesEarlierDraftsAvailable() throws Exception {
        var same = target(1);
        var different = target(2);
        var uncertain = target(3);
        var failed = target(4);
        when(files.planBlockRecognition(FILE, "candidate", SOURCE, REPORT))
                .thenReturn(new BlockRecognitionPlan(List.of(different), 0));
        var earlierDraft = new DocumentBlockRecognition.Preview("y-1", "formula", "deepseek_ocr");
        when(files.recognizeExtractionBlock(eq(FILE), any())).thenReturn(earlierDraft);
        when(files.confirmMatchingBlockFormulas(FILE, "candidate", SOURCE, REPORT, Map.of(different, earlierDraft)))
                .thenReturn(new FormulaRecognitionConfirmation(0, REPORT));
        jobs.start(FILE, "candidate", SOURCE, REPORT, "deepseek_ocr");
        assertEquals(1, completed("candidate").ready());

        var pinned = mock(DocumentFormulaComparison.Pinned.class);
        when(comparison.pin()).thenReturn(pinned);
        var targets = List.of(same, different, uncertain, failed);
        when(files.planCloudFormulaReview(FILE, "candidate", SOURCE, REPORT))
                .thenReturn(new BlockRecognitionPlan(targets, 1));
        var crop = new byte[]{9, 18};
        String[] sources = {"x+1", "y+1", "z+1", "k+1"};
        for (int index = 0; index < targets.size(); index++) {
            when(files.cloudFormulaReviewEvidence(FILE, "candidate", SOURCE, REPORT, targets.get(index)))
                    .thenReturn(new CloudFormulaReviewEvidence(crop, sources[index]));
        }
        when(pinned.review(eq(crop), eq("x+1"), any())).thenReturn(new DocumentFormulaComparison.Review(DocumentFormulaComparison.Verdict.MATCHES, null));
        when(pinned.review(eq(crop), eq("y+1"), any())).thenReturn(new DocumentFormulaComparison.Review(DocumentFormulaComparison.Verdict.DIFFERENT, null));
        when(pinned.review(eq(crop), eq("z+1"), any())).thenReturn(new DocumentFormulaComparison.Review(DocumentFormulaComparison.Verdict.UNCERTAIN, null));
        when(pinned.review(eq(crop), eq("k+1"), any())).thenThrow(new IllegalStateException("合成远端失败"));
        when(files.confirmCloudReviewedFormulas(FILE, "candidate", SOURCE, REPORT, Map.of(same, "x+1")))
                .thenReturn(new FormulaRecognitionConfirmation(1, REVIEWED));

        jobs.startCloudFormulaReview(FILE, "candidate", SOURCE, REPORT);
        var status = completed("candidate");
        assertEquals("cloud_formula_review", status.method());
        assertEquals("partial", status.status());
        assertEquals(5, status.total());
        assertEquals(4, status.done());
        assertEquals(0, status.ready());
        assertEquals(1, status.confirmed());
        assertEquals(2, status.held());
        assertEquals(1, status.failed());
        assertEquals(1, status.skipped());
        assertEquals(REVIEWED, status.resultingArtifactRevision());
        verify(files, times(1)).recognizeExtractionBlock(eq(FILE), any());
        verify(files).confirmCloudReviewedFormulas(FILE, "candidate", SOURCE, REPORT, Map.of(same, "x+1"));
        var visible = targets.stream().map(BlockRecognitionTarget::block).toList();
        when(files.blockRecognitionFingerprints(FILE, "candidate", SOURCE, REVIEWED, visible)).thenReturn(
                Map.of(different.block(), different.fingerprint(), uncertain.block(), uncertain.fingerprint(), failed.block(), failed.fingerprint()));
        var items = jobs.results(FILE, "candidate", SOURCE, REVIEWED, visible);
        assertEquals(3, items.size());
        assertEquals(earlierDraft, items.getFirst().preview());
        assertTrue(items.get(0).error().contains("有差异"));
        assertTrue(items.get(1).error().contains("无法确认"));
        assertTrue(items.get(2).error().contains("核对失败"));
        assertNull(jobs.latest(FILE, "published", SOURCE));
    }

    @Test void cloudCorrectionsAreVisibleForManualReviewButNeverBecomeBulkConfirmationCandidates() throws Exception {
        var target = target(1);
        var visible = List.of(target.block());
        var crop = new byte[]{1, 2, 3};
        var corrected = new DocumentBlockRecognition.Preview("a^3", "formula", "vision");
        when(files.planCloudFormulaReview(FILE, "candidate", SOURCE, REPORT))
                .thenReturn(new BlockRecognitionPlan(List.of(target), 0));
        when(files.cloudFormulaReviewEvidence(FILE, "candidate", SOURCE, REPORT, target))
                .thenReturn(new CloudFormulaReviewEvidence(crop, "a^2"));
        when(files.blockRecognitionFingerprints(FILE, "candidate", SOURCE, REPORT, visible))
                .thenReturn(Map.of(target.block(), target.fingerprint()));
        when(comparison.pin()).thenReturn((png, latex, stopping) ->
                new DocumentFormulaComparison.Review(DocumentFormulaComparison.Verdict.DIFFERENT, corrected));
        jobs.startCloudFormulaReview(FILE, "candidate", SOURCE, REPORT);
        var status = completed("candidate");
        assertEquals(1, status.held());
        assertEquals(0, status.confirmed());
        var item = jobs.results(FILE, "candidate", SOURCE, REPORT, visible).getFirst();
        assertEquals(corrected, item.preview());
        assertTrue(item.error().contains("确认替换"));
        var held = jobs.withConfirmationCandidates(FILE, "candidate", SOURCE, null, read -> read.apply(target, false));
        assertNull(held.preview());
        assertTrue(held.error().contains("单项核对"));
        verify(files, never()).confirmCloudReviewedFormulas(anyLong(), anyString(), anyString(), anyString(), anyMap());
        when(files.blockRecognitionFingerprints(FILE, "candidate", SOURCE, REPORT, visible))
                .thenReturn(Map.of(target.block(), "stale"));
        assertTrue(jobs.results(FILE, "candidate", SOURCE, REPORT, visible).isEmpty());
    }

    @Test void cloudReviewRejectsUnavailableCloudRouteBeforePlanningOrSendingImages() {
        when(comparison.pin()).thenThrow(new IllegalArgumentException("请先选择支持图片输入的云端档案"));
        assertThrows(IllegalArgumentException.class, () -> jobs.startCloudFormulaReview(FILE, "candidate", SOURCE, REPORT));
        verifyNoInteractions(files);
        assertNull(jobs.latest(FILE, "candidate", SOURCE));
    }

    @Test void targetedReviewUsesOnlyTheRequestedFormulaAndSkipsAnIncompleteCropBeforeSendingIt() throws Exception {
        var block = target(1);
        var pinned = mock(DocumentFormulaComparison.Pinned.class);
        when(comparison.pin()).thenReturn(pinned);
        when(files.planCloudFormulaReview(FILE, "candidate", SOURCE, REPORT, block.block()))
                .thenReturn(new BlockRecognitionPlan(List.of(block), 0));
        when(files.cloudFormulaReviewEvidence(FILE, "candidate", SOURCE, REPORT, block))
                .thenReturn(new CloudFormulaReviewEvidence(new byte[]{9, 18}, "x+1", true));
        when(files.blockRecognitionFingerprints(FILE, "candidate", SOURCE, REPORT, List.of(block.block())))
                .thenReturn(Map.of(block.block(), block.fingerprint()));

        var started = jobs.startCloudFormulaReview(FILE, "candidate", SOURCE, REPORT, block.block());
        assertEquals(block.block(), started.target());
        var status = completed("candidate");
        assertEquals(1, status.total());
        assertEquals(1, status.held());
        assertEquals(0, status.failed());
        assertEquals(0, status.confirmed());
        assertTrue(jobs.results(FILE, "candidate", SOURCE, REPORT, List.of(block.block())).getFirst().error().contains("裁图可能不全"));
        verifyNoInteractions(pinned);
        verify(files, never()).planCloudFormulaReview(FILE, "candidate", SOURCE, REPORT);
        verify(files, never()).confirmCloudReviewedFormulas(anyLong(), anyString(), anyString(), anyString(), anyMap());
    }

    @Test void autoReviewRunsOnceForTheSavedScanEvenAfterAnotherJobAndServiceRestart() throws Exception {
        var block = target(1);
        var pinned = mock(DocumentFormulaComparison.Pinned.class);
        when(comparison.pin()).thenReturn(pinned);
        when(files.planCloudFormulaReview(FILE, "candidate", SOURCE, REPORT)).thenReturn(new BlockRecognitionPlan(List.of(block), 0));
        var crop = new byte[]{1, 2};
        when(files.cloudFormulaReviewEvidence(FILE, "candidate", SOURCE, REPORT, block))
                .thenReturn(new CloudFormulaReviewEvidence(crop, "x+1"));
        when(pinned.review(eq(crop), eq("x+1"), any())).thenReturn(new DocumentFormulaComparison.Review(DocumentFormulaComparison.Verdict.UNCERTAIN, null));

        var started = jobs.startAutomaticCloudFormulaReview(FILE, "candidate", SOURCE, REPORT);
        var completed = completed("candidate");
        assertEquals(1, completed.held());
        assertEquals(started.id(), jobs.startAutomaticCloudFormulaReview(FILE, "candidate", SOURCE, REPORT).id());

        when(files.planBlockRecognition(FILE, "candidate", SOURCE, REPORT)).thenReturn(new BlockRecognitionPlan(List.of(block), 0));
        when(files.recognizeExtractionBlock(eq(FILE), any()))
                .thenReturn(new DocumentBlockRecognition.Preview("合成识别结果", "text", "ocr"));
        jobs.start(FILE, "candidate", SOURCE, REPORT, "ocr");
        assertEquals("ocr", completed("candidate").method());
        jobs.close();
        jobs = new DocumentBlockRecognitionJobs(files, ocrRouting, vision, comparison);

        assertNull(jobs.startAutomaticCloudFormulaReview(FILE, "candidate", SOURCE, REPORT));
        verify(pinned, times(1)).review(eq(crop), eq("x+1"), any());
    }

    @Test void skipsAutomaticReviewWhenTheCloudProfileIsUnavailableOrNoFormulaIsEligible() {
        when(comparison.pin()).thenThrow(new IllegalStateException("合成环境未配置云端档案"));
        assertNull(jobs.startAutomaticCloudFormulaReview(FILE, "candidate", SOURCE, REPORT));
        verifyNoInteractions(files);
        assertNull(jobs.latest(FILE, "candidate", SOURCE));

        var pinned = mock(DocumentFormulaComparison.Pinned.class);
        doReturn(pinned).when(comparison).pin();
        when(files.planCloudFormulaReview(FILE, "candidate", SOURCE, REPORT)).thenReturn(new BlockRecognitionPlan(List.of(), 2));
        assertNull(jobs.startAutomaticCloudFormulaReview(FILE, "candidate", SOURCE, REPORT));
        verifyNoInteractions(pinned);
        assertNull(jobs.latest(FILE, "candidate", SOURCE));
    }

    @Test void reportReplacementStopsTheJobBeforeItCanRecognizeLaterBlocks() throws Exception {
        when(files.planBlockRecognition(FILE, "published", SOURCE, REPORT))
                .thenReturn(new BlockRecognitionPlan(List.of(target(1), target(2), target(3)), 0));
        when(files.recognizeExtractionBlock(eq(FILE), any()))
                .thenReturn(new DocumentBlockRecognition.Preview("首块", "text", "ocr"))
                .thenThrow(new BlockRecognitionRevisionChanged());

        jobs.start(FILE, "published", SOURCE, REPORT, "ocr");
        var status = completed("published");
        assertEquals("stopped", status.status());
        assertEquals(1, status.ready());
        assertEquals(0, status.failed());
        assertTrue(status.error().contains("清洗报告已更新"));
        verify(files, times(2)).recognizeExtractionBlock(eq(FILE), any());
    }

    private DocumentBlockRecognitionJobs.Status completed(String version) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        do {
            var status = jobs.latest(FILE, version, SOURCE);
            if (status != null && !Set.of("queued", "running", "stopping", "finalizing").contains(status.status())) return status;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("synthetic job did not finish");
    }

    @Test void bulkConfirmationDryRunDoesNotBlockSingleRecognitionButSavingStaysExclusive() throws Exception {
        var blocks = List.of(target(1).block());
        var dryRun = new SelectedConfirmations("candidate", SOURCE, REPORT, blocks, null, true);
        var commit = new SelectedConfirmations("candidate", SOURCE, REPORT, blocks, null, false);
        var preview = new SelectedConfirmationResult("candidate", REPORT, 1, 0, 0, List.of());
        var saved = new SelectedConfirmationResult("candidate", REVIEWED, 1, 1, 0, List.of());
        var previewStarted = new CountDownLatch(1);
        var finishPreview = new CountDownLatch(1);
        when(files.confirmSelected(eq(FILE), eq(dryRun), any())).thenAnswer(call -> {
            previewStarted.countDown();
            assertTrue(finishPreview.await(5, TimeUnit.SECONDS));
            return preview;
        });
        when(files.confirmSelected(eq(FILE), eq(commit), any())).thenReturn(saved);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var pending = executor.submit(() -> jobs.confirmSelected(FILE, dryRun));
            try {
                assertTrue(previewStarted.await(5, TimeUnit.SECONDS));
                try (var recognizing = jobs.beginIndividualReview(FILE)) {
                    assertFalse(pending.isDone());
                    assertThrows(IllegalArgumentException.class, () -> jobs.confirmSelected(FILE, commit));
                    verify(files, never()).confirmSelected(eq(FILE), eq(commit), any());
                }
            } finally {
                finishPreview.countDown();
            }
            assertEquals(preview, pending.get(5, TimeUnit.SECONDS));
        }
        assertEquals(saved, jobs.confirmSelected(FILE, commit));
    }

    @Test void explicitSelectionKeepsFormulaDraftsAndRequiresTheRightJobForEverySelectedRef() throws Exception {
        var first = target(1);
        var skipped = target(2);
        var outside = target(3);
        var last = target(28);
        var refs = List.of(skipped.block(), first.block(), last.block());
        var candidate = new DocumentBlockRecognition.Preview("x + y", "formula", "vision");
        when(files.planBlockRecognition(FILE, "candidate", SOURCE, REPORT))
                .thenReturn(new BlockRecognitionPlan(List.of(skipped, outside), 0));
        when(files.recognizeExtractionBlock(eq(FILE), any()))
                .thenReturn(new DocumentBlockRecognition.Preview("合成旧候选", "text", "ocr"));
        jobs.start(FILE, "candidate", SOURCE, REPORT, "ocr");
        assertEquals(2, completed("candidate").ready());
        when(files.planSelectedBlockRecognition(FILE, "candidate", SOURCE, REPORT, Set.copyOf(refs)))
                .thenReturn(new BlockRecognitionPlan(List.of(first, last), 1));
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(files.recognizeSelectedExtractionBlock(eq(FILE), any(), anyString())).thenAnswer(call -> {
            entered.countDown();
            assertTrue(finish.await(5, TimeUnit.SECONDS));
            return candidate;
        });
        try (var saving = jobs.beginIndividualReview(FILE)) {
            assertThrows(IllegalArgumentException.class, () -> jobs.start(FILE, "candidate", SOURCE, REPORT, "vision", refs));
        }
        assertThrows(IllegalArgumentException.class, () -> jobs.start(FILE, "candidate", SOURCE, REPORT, "vision", List.of()));
        assertThrows(IllegalArgumentException.class, () -> jobs.start(FILE, "candidate", SOURCE, REPORT, "vision", List.of(first.block(), first.block())));
        var started = jobs.start(FILE, "candidate", SOURCE, REPORT, "vision", refs);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(started.explicitSelection());
            assertEquals(started.id(), jobs.start(FILE, "candidate", SOURCE, REPORT, "vision", refs.reversed()).id());
            assertThrows(IllegalArgumentException.class, () -> jobs.start(FILE, "candidate", SOURCE, REPORT, "vision", List.of(first.block())));
            assertThrows(IllegalArgumentException.class, () -> jobs.beginIndividualReview(FILE));
            assertThrows(BlockRecognitionRevisionChanged.class, () ->
                    jobs.withConfirmationCandidates(FILE, "candidate", SOURCE, started.id(), reader -> null));
        } finally { finish.countDown(); }
        var done = completed("candidate");
        assertEquals(3, done.total());
        assertEquals(2, done.ready());
        assertEquals(1, done.skipped());
        assertEquals(0, done.confirmed());
        verify(files, never()).confirmMatchingBlockFormulas(anyLong(), anyString(), anyString(), anyString(), anyMap());
        jobs.close();
        jobs = new DocumentBlockRecognitionJobs(files, ocrRouting, vision, comparison);
        when(files.blockRecognitionFingerprints(FILE, "candidate", SOURCE, REPORT, refs))
                .thenReturn(Map.of(first.block(), first.fingerprint(), skipped.block(), skipped.fingerprint(), last.block(), last.fingerprint()));
        var available = jobs.results(FILE, "candidate", SOURCE, REPORT, refs);
        assertEquals(List.of(1,28), available.stream().map(DocumentBlockRecognitionJobs.Item::page).toList());
        assertEquals(List.of(candidate, candidate), available.stream().map(DocumentBlockRecognitionJobs.Item::preview).toList());
        jobs.withConfirmationCandidates(FILE, "candidate", SOURCE, started.id(), reader -> {
            assertEquals(candidate, reader.apply(first, false).preview());
            assertNotNull(reader.apply(skipped, false).error());
            assertNull(reader.apply(skipped, false).preview());
            assertEquals("合成旧候选", reader.apply(outside, false).preview().content());
            assertNull(reader.apply(target(4), false));
            assertNotNull(reader.apply(new BlockRecognitionTarget(first.block(), "changed"), false).error());
            assertThrows(IllegalArgumentException.class, () -> jobs.beginIndividualReview(FILE));
            return null;
        });
        assertThrows(BlockRecognitionRevisionChanged.class, () ->
                jobs.withConfirmationCandidates(FILE, "candidate", SOURCE, "wrong-job", reader -> null));
    }

    private static BlockRecognitionTarget target(int page) {
        return new BlockRecognitionTarget(new BlockRecognitionRef(page, "block-" + page), "identity-" + page);
    }
}
