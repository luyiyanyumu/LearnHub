package org.dyh.learnhub.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.dyh.learnhub.service.*;
import org.dyh.learnhub.service.FileStorageService.CleaningMethod;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentExtractionControllerTest {
    private final DocumentBlockRecognitionJobs blockJobs = mock(DocumentBlockRecognitionJobs.class);

    @Test void acceptsAnExplicitSelectionWithoutTreatingAnInvalidScopeAsTheWholeReport() throws Exception {
        var json = new ObjectMapper();
        var type = DocumentExtractionController.BlockRecognitionJobRequest.class;
        var request = json.readValue("{\"method\":\"vision\",\"blocks\":[{\"page\":8,\"blockId\":\"abc\"}]}", type);
        assertEquals(List.of(new FileStorageService.BlockRecognitionRef(8, "abc")), request.blocks());
        assertNull(json.readValue("{\"method\":\"vision\"}", type).blocks());
        assertTrue(json.readValue("{\"method\":\"vision\",\"blocks\":null}", type).blocks().isEmpty());
    }

    @Test void ambiguousSingleCropReturnsAnActionableReviewMessage() {
        var files = mock(FileStorageService.class);
        var controller = new DocumentExtractionController(files, mock(DocumentOcrClient.class), mock(DocumentVisionClient.class),
                mock(DocumentProcessingJobs.class), mock(DocumentStructureClient.class), mock(DocumentDeepSeekOcrClient.class), blockJobs);
        var request = new FileStorageService.BlockRecognitionRequest("candidate", "a".repeat(64), "b".repeat(64),
                1, "synthetic-formula", "vision");
        when(files.recognizeSingleExtractionBlock(8L, request)).thenThrow(new DocumentBlockRecognition.AmbiguousCrop());
        var result = controller.recognizeExtractionBlock(8L, request);
        assertEquals(422, result.getCode());
        assertTrue(result.getMsg().contains("请对照原图手动核对"));
        assertFalse(result.getMsg().contains("服务器内部错误"));
        assertNull(result.getData());
        verify(files).recognizeSingleExtractionBlock(8L, request);
        verifyNoMoreInteractions(files);
    }

    @Test void cloudFormulaReviewRequiresItsExplicitEndpointAndPinsTheRequestedArtifact() {
        var files = mock(FileStorageService.class);
        var controller = new DocumentExtractionController(files, mock(DocumentOcrClient.class), mock(DocumentVisionClient.class),
                mock(DocumentProcessingJobs.class), mock(DocumentStructureClient.class), mock(DocumentDeepSeekOcrClient.class), blockJobs);
        assertThrows(IllegalArgumentException.class, () -> controller.startBlockRecognitionJob(8L,
                new DocumentExtractionController.BlockRecognitionJobRequest("candidate", "source", "artifact", "cloud_formula_review")));
        verifyNoInteractions(blockJobs);
        controller.startCloudFormulaReview(8L,
                new DocumentExtractionController.CloudFormulaReviewJobRequest("candidate", "source", "artifact", null, null));
        verify(blockJobs).startCloudFormulaReview(8L, "candidate", "source", "artifact");
        controller.startCloudFormulaReview(8L,
                new DocumentExtractionController.CloudFormulaReviewJobRequest("candidate", "source", "artifact", 9, "formula-1"));
        verify(blockJobs).startCloudFormulaReview(8L, "candidate", "source", "artifact",
                new FileStorageService.BlockRecognitionRef(9, "formula-1"));
        assertThrows(IllegalArgumentException.class, () -> controller.startCloudFormulaReview(8L,
                new DocumentExtractionController.CloudFormulaReviewJobRequest("candidate", "source", "artifact", null, "formula-1")));
        verifyNoMoreInteractions(blockJobs);
        verifyNoInteractions(files);
    }

    @Test void batchRecognitionStartsOnlyWithAnExplicitAvailableMethodAndDoesNotSaveAnyBlocks() {
        var files = mock(FileStorageService.class);
        var vision = mock(DocumentVisionClient.class);
        var controller = new DocumentExtractionController(files, mock(DocumentOcrClient.class), vision,
                mock(DocumentProcessingJobs.class), mock(DocumentStructureClient.class), mock(DocumentDeepSeekOcrClient.class),
                blockJobs);
        var request = new DocumentExtractionController.BlockRecognitionJobRequest("candidate", "source", "artifact", "vision");
        when(vision.capabilities()).thenReturn(Map.of("available", false));
        assertThrows(IllegalArgumentException.class, () -> controller.startBlockRecognitionJob(8L, request));
        assertThrows(IllegalArgumentException.class, () -> controller.startBlockRecognitionJob(8L,
                new DocumentExtractionController.BlockRecognitionJobRequest("candidate", "source", "artifact", "auto")));
        verifyNoInteractions(blockJobs, files);

        when(vision.capabilities()).thenReturn(Map.of("available", true));
        controller.startBlockRecognitionJob(8L, request);
        controller.blockRecognitionJob(8L, "candidate", "source");
        var visible = List.of(new FileStorageService.BlockRecognitionRef(27, "fixture-block"));
        controller.blockRecognitionResults(8L, new DocumentExtractionController.BlockRecognitionResultsRequest(
                "candidate", "source", "new-artifact", visible));
        controller.stopBlockRecognitionJob(8L, new DocumentExtractionController.BlockRecognitionJobScope("candidate", "source"));
        verify(blockJobs).start(8L, "candidate", "source", "artifact", "vision");
        verify(blockJobs).latest(8L, "candidate", "source");
        verify(blockJobs).results(8L, "candidate", "source", "new-artifact", visible);
        verify(blockJobs).stop(8L, "candidate", "source");
        verifyNoInteractions(files);
    }

    @Test void reviewDraftPreviewValidatesAndSerializesWithoutAccessingAnyService() {
        var files = mock(FileStorageService.class);
        var ocr = mock(DocumentOcrClient.class);
        var vision = mock(DocumentVisionClient.class);
        var jobs = mock(DocumentProcessingJobs.class);
        var structure = mock(DocumentStructureClient.class);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        var controller = new DocumentExtractionController(files, ocr, vision, jobs, structure, cloud, blockJobs);

        var formula = new DocumentBlockReview.Draft("formula", 0, true, "formula", "x_1+\\alpha", null);
        assertEquals("\\(x_1+\\alpha\\)", controller.previewReviewDraft(formula).getData().get("markdown"));
        var code = new DocumentBlockReview.Draft("formula", 0, false, "code", "<sample>```</sample>", "xml");
        assertEquals("````xml\n<sample>```</sample>\n````", controller.previewReviewDraft(code).getData().get("markdown"));
        var table = new DocumentBlockReview.Draft("table", 0, false, "table", "| 字段 |\n| --- |\n| <sample> |", null);
        assertEquals("| 字段 |\n| --- |\n| &lt;sample&gt; |", controller.previewReviewDraft(table).getData().get("markdown"));
        var brokenTable = new DocumentBlockReview.Draft("table", 0, false, "table", "| A | B |\n| --- |", null);
        assertThrows(IllegalArgumentException.class, () -> controller.previewReviewDraft(brokenTable));
        verifyNoInteractions(files, ocr, vision, jobs, structure, cloud, blockJobs);
    }

    @Test void blockImageForwardsTheOriginalArtifactAndIsServedAsAPrivatePng() {
        var files = mock(FileStorageService.class);
        var controller = new DocumentExtractionController(files, mock(DocumentOcrClient.class),
                mock(DocumentVisionClient.class), mock(DocumentProcessingJobs.class), mock(DocumentStructureClient.class),
                mock(DocumentDeepSeekOcrClient.class), blockJobs);
        var crop = new FileStorageService.BlockCrop(new byte[]{1, 2}, true, false, true, new double[]{20, 40, 420, 80}, false);
        when(files.extractionBlockCrop(8L, 189, "p189-formula", "source", "candidate", "artifact", true)).thenReturn(crop);
        var response = controller.sourceBlock(8L, 189, "p189-formula", "source", "candidate", "artifact", true);
        assertEquals(MediaType.IMAGE_PNG, response.getHeaders().getContentType());
        assertEquals("private, no-store", response.getHeaders().getCacheControl());
        assertEquals("nosniff", response.getHeaders().getFirst("X-Content-Type-Options"));
        assertEquals("complete", response.getHeaders().getFirst("X-LearnHub-Formula-Crop"));
        assertEquals(crop.revision(), response.getHeaders().getFirst("X-LearnHub-Crop-Revision"));
        assertEquals("reused-region", response.getHeaders().getFirst("X-LearnHub-Formula-Crop-Source"));
        assertArrayEquals(new byte[]{1, 2}, response.getBody());
        verify(files).extractionBlockCrop(8L, 189, "p189-formula", "source", "candidate", "artifact", true);
        verifyNoMoreInteractions(files);
    }

    @Test void markdownReadExportAndPublicationForwardTheExactSelectedRevision() throws Exception {
        var files=mock(FileStorageService.class);
        var controller=new DocumentExtractionController(files,mock(DocumentOcrClient.class),
                mock(DocumentVisionClient.class),mock(DocumentProcessingJobs.class),mock(DocumentStructureClient.class),
                mock(DocumentDeepSeekOcrClient.class), blockJobs);
        when(files.markdownBytes(8L,"candidate","source","artifact")).thenReturn(new byte[]{1});
        when(files.streamMarkdownBundle(8L,"published","source","artifact")).thenReturn(output -> output.write(2));
        controller.markdown(8L,"candidate","source","artifact",false);
        controller.markdown(8L,"candidate","source","artifact",true);
        assertArrayEquals(new byte[]{1},controller.markdownDownload(8L,"candidate","source","artifact").getBody());
        var zip = new ByteArrayOutputStream();
        controller.bundle(8L,"published","source","artifact").getBody().writeTo(zip);
        assertArrayEquals(new byte[]{2},zip.toByteArray());
        controller.publishScan(8L,new DocumentExtractionController.ScanPublication("source","artifact"));
        verify(files).markdownOf(8L,"candidate","source","artifact",false);
        verify(files).markdownOf(8L,"candidate","source","artifact",true);
        verify(files).markdownBytes(8L,"candidate","source","artifact");
        verify(files).streamMarkdownBundle(8L,"published","source","artifact");
        verify(files).publishScan(8L,"source","artifact");
        verifyNoMoreInteractions(files);
    }

    @Test void formulaRecoveryRequiresAnExplicitSelectionAndPinsBothVersions() throws Exception {
        var files = mock(FileStorageService.class);
        var controller = new DocumentExtractionController(files, mock(DocumentOcrClient.class), mock(DocumentVisionClient.class),
                mock(DocumentProcessingJobs.class), mock(DocumentStructureClient.class), mock(DocumentDeepSeekOcrClient.class), blockJobs);
        var json = new ObjectMapper();
        var one = json.readValue("""
                {"sourceRevision":"source","artifactRevision":"candidate","publishedArtifactRevision":"published",
                 "page":24,"blockId":"synthetic-formula"}
                """, DocumentExtractionController.PublishedFormulaRecovery.class);
        controller.retainPublishedFormula(8L, one);
        controller.retainPublishedFormula(8L, new DocumentExtractionController.PublishedFormulaRecovery(
                "source", "candidate", "published", null, null, true, false));
        controller.retainPublishedFormula(8L, new DocumentExtractionController.PublishedFormulaRecovery(
                "source", "candidate", "published", 24, "overlap-formula", false, true));
        assertThrows(IllegalArgumentException.class, () -> controller.retainPublishedFormula(8L,
                new DocumentExtractionController.PublishedFormulaRecovery("source", "candidate", "published", null, null, false, false)));
        assertThrows(IllegalArgumentException.class, () -> controller.retainPublishedFormula(8L,
                new DocumentExtractionController.PublishedFormulaRecovery("source", "candidate", "published", 24, "synthetic-formula", true, false)));
        assertThrows(IllegalArgumentException.class, () -> controller.retainPublishedFormula(8L,
                new DocumentExtractionController.PublishedFormulaRecovery("source", "candidate", "published", null, null, true, true)));
        verify(files).retainPublishedFormula(8L, "source", "candidate", "published", 24, "synthetic-formula", false);
        verify(files).retainPublishedFormula(8L, "source", "candidate", "published", 24, "overlap-formula", true);
        verify(files).retainPublishedFormulas(8L, "source", "candidate", "published");
        verifyNoMoreInteractions(files);
    }

    @Test void publishedFormulaRecognitionReturnsAPreviewAndResolutionUsesTheSelectedVersions() throws Exception {
        var files = mock(FileStorageService.class);
        var controller = new DocumentExtractionController(files, mock(DocumentOcrClient.class), mock(DocumentVisionClient.class),
                mock(DocumentProcessingJobs.class), mock(DocumentStructureClient.class), mock(DocumentDeepSeekOcrClient.class), blockJobs);
        var recognize = new FileStorageService.PublishedFormulaRecognition("source", "draft", "published", 23, "formula-1", "vision");
        var preview = new DocumentBlockRecognition.Preview("a+b=c\\tag{1-3}", "formula", "vision");
        when(files.recognizePublishedFormula(8L, recognize)).thenReturn(preview);
        assertEquals(preview, controller.recognizePublishedFormula(8L, recognize).getData());
        verify(files).recognizePublishedFormula(8L, recognize);
        verifyNoMoreInteractions(files);

        var resolve = new FileStorageService.PublishedFormulaResolution("source", "draft", "published", 23, "formula-1", "recognized", preview.content());
        when(files.resolvePublishedFormula(8L, resolve)).thenReturn(Map.of("artifactRevision", "updated-draft"));
        assertEquals("updated-draft", controller.resolvePublishedFormula(8L, resolve).getData().get("artifactRevision"));
        verify(files).resolvePublishedFormula(8L, resolve);
        verifyNoMoreInteractions(files);

        String mixed = "合成说明\n\n$$\nx=1\n$$\n\n$$\ny=2\n$$";
        var json = new ObjectMapper();
        var payload = Map.of("sourceRevision", "source", "artifactRevision", "draft", "publishedArtifactRevision", "published",
                "page", 23, "blockId", "formula-1", "choice", "recognized", "contentType", "markdown", "content", mixed);
        var mixedResolution = json.readValue(json.writeValueAsBytes(payload), FileStorageService.PublishedFormulaResolution.class);
        assertEquals("markdown", mixedResolution.contentType());
        assertEquals(mixed, mixedResolution.content());
        when(files.resolvePublishedFormula(8L, mixedResolution)).thenReturn(Map.of("artifactRevision", "updated-mixed-draft"));
        assertEquals("updated-mixed-draft", controller.resolvePublishedFormula(8L, mixedResolution).getData().get("artifactRevision"));
        verify(files).resolvePublishedFormula(8L, mixedResolution);
        verifyNoMoreInteractions(files);
    }

    @Test void generatedProseReplacementRequiresAnExplicitForceOptionOnSingleFileExtraction() throws Exception {
        var jobs=mock(DocumentProcessingJobs.class);
        var controller=new DocumentExtractionController(mock(FileStorageService.class),mock(DocumentOcrClient.class),
                mock(DocumentVisionClient.class),jobs,mock(DocumentStructureClient.class),mock(DocumentDeepSeekOcrClient.class), blockJobs);
        var json=new ObjectMapper();
        var ordinary=json.readValue("{\"resume\":true}",DocumentExtractionController.ExtractionRequest.class);
        assertFalse(ordinary.force());
        controller.startExtraction(8L,ordinary);
        controller.startExtraction(8L,null);
        controller.startExtraction(8L,json.readValue("{\"resume\":true,\"force\":true}",DocumentExtractionController.ExtractionRequest.class));
        verify(jobs).startExtraction(8L,true);
        verify(jobs).startExtraction(8L,false);
        verify(jobs).startExtraction(8L,true,true);
    }

    @Test void localScanIsOptionalAndNeverTurnsOnExternalForce() throws Exception {
        var jobs=mock(DocumentProcessingJobs.class);
        var controller=new DocumentExtractionController(mock(FileStorageService.class),mock(DocumentOcrClient.class),
                mock(DocumentVisionClient.class),jobs,mock(DocumentStructureClient.class),mock(DocumentDeepSeekOcrClient.class), blockJobs);
        when(jobs.startMedia(8L,false)).thenReturn(Map.of("id","legacy"));
        when(jobs.startMedia(8L,true)).thenReturn(Map.of("id","external"));
        when(jobs.startMedia(8L,false,true)).thenReturn(Map.of("id","local"));
        var json=new ObjectMapper();
        var legacy=json.readValue("{\"force\":false}",DocumentExtractionController.MediaRequest.class);
        assertFalse(legacy.localScan());
        controller.processMedia(8L,legacy);
        controller.processMedia(8L,null);
        controller.processMedia(8L,new DocumentExtractionController.MediaRequest(true));
        controller.processMedia(8L,json.readValue("{\"force\":false,\"localScan\":true}",DocumentExtractionController.MediaRequest.class));
        verify(jobs,times(2)).startMedia(8L,false);
        verify(jobs).startMedia(8L,true);
        verify(jobs).startMedia(8L,false,true);
        verify(jobs,never()).startMedia(8L,true,true);
    }

    @Test void multimodalCleaningRequiresAnExplicitMethodAndAnAvailableImageModel() throws Exception {
        var jobs=mock(DocumentProcessingJobs.class);
        var vision=mock(DocumentVisionClient.class);
        var controller=new DocumentExtractionController(mock(FileStorageService.class),mock(DocumentOcrClient.class),
                vision,jobs,mock(DocumentStructureClient.class),mock(DocumentDeepSeekOcrClient.class), blockJobs);
        var json=new ObjectMapper();
        var visionRequest=json.readValue("{\"resume\":true,\"method\":\"vision\"}",DocumentExtractionController.ExtractionRequest.class);
        var localRequest=json.readValue("{\"method\":\"ocr\"}",DocumentExtractionController.ExtractionRequest.class);
        var unknownRequest=json.readValue("{\"method\":\"unsupported\"}",DocumentExtractionController.ExtractionRequest.class);

        when(vision.capabilities()).thenReturn(Map.of("available",false,"reason","请选择支持图片输入的档案"));
        assertThrows(IllegalArgumentException.class,() -> controller.startExtraction(8L,visionRequest));
        assertThrows(IllegalArgumentException.class,() -> controller.startExtraction(8L,unknownRequest));
        verifyNoInteractions(jobs);

        when(vision.capabilities()).thenReturn(Map.of("available",true,"model","synthetic-vision"));
        assertEquals(vision.capabilities(),controller.capabilities().getData().get("multimodal"));
        controller.startExtraction(8L,localRequest);
        controller.startExtraction(8L,visionRequest);
        verify(jobs).startCleaning(8L,false,false,CleaningMethod.OCR);
        verify(jobs).startCleaning(8L,true,false,CleaningMethod.VISION);
    }

    @Test void deepSeekOcrUsesTheExplicitDedicatedMethodAndSharesItsAvailability() {
        var jobs = mock(DocumentProcessingJobs.class);
        var cloud = mock(DocumentDeepSeekOcrClient.class);
        var controller = new DocumentExtractionController(mock(FileStorageService.class), mock(DocumentOcrClient.class),
                mock(DocumentVisionClient.class), jobs, mock(DocumentStructureClient.class), cloud, blockJobs);
        var format = new DocumentExtractionController.ExtractionRequest(true, false, "deepseek_ocr");
        when(cloud.capabilities()).thenReturn(Map.of("available", false, "reason", "请配置官方模型档案"));
        assertEquals("请配置官方模型档案", assertThrows(IllegalArgumentException.class,
                () -> controller.startExtraction(8L, format)).getMessage());
        verifyNoInteractions(jobs);

        var capability = Map.<String, Object>of("available", true, "purpose", "rich_layout_recognition");
        when(cloud.capabilities()).thenReturn(capability);
        assertEquals(capability, controller.capabilities().getData().get("deepseekOcr"));
        controller.startExtraction(8L, format);
        verify(jobs).startCleaning(8L, true, false, CleaningMethod.DEEPSEEK_OCR);
    }

    @Test void migrationUsesTheSelectedCleaningMethodAndKeepsTheLegacyDefault() {
        var jobs = mock(DocumentProcessingJobs.class);
        var vision = mock(DocumentVisionClient.class);
        var deepSeek = mock(DocumentDeepSeekOcrClient.class);
        var controller = new DocumentExtractionController(mock(FileStorageService.class), mock(DocumentOcrClient.class),
                vision, jobs, mock(DocumentStructureClient.class), deepSeek, blockJobs);
        var fileIds = List.of(41L, 42L);
        var localRequest = new DocumentExtractionController.MigrationRequest(false, true, "ocr", fileIds);
        var visionRequest = new DocumentExtractionController.MigrationRequest(false, true, "vision", fileIds);
        var cloudRequest = new DocumentExtractionController.MigrationRequest(false, true, "deepseek_ocr", fileIds);
        when(vision.capabilities()).thenReturn(Map.of("available", false, "reason", "合成视觉档案未配置"));
        when(deepSeek.capabilities()).thenReturn(Map.of("available", false, "reason", "合成云端档案未配置"));
        assertEquals("合成视觉档案未配置", assertThrows(IllegalArgumentException.class, () -> controller.migrate(visionRequest)).getMessage());
        assertEquals("合成云端档案未配置", assertThrows(IllegalArgumentException.class, () -> controller.migrate(cloudRequest)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> controller.migrate(
                new DocumentExtractionController.MigrationRequest(false, true, "unknown", fileIds)));
        verifyNoInteractions(jobs);

        when(vision.capabilities()).thenReturn(Map.of("available", true));
        when(deepSeek.capabilities()).thenReturn(Map.of("available", true));
        controller.migrate(localRequest);
        controller.migrate(visionRequest);
        controller.migrate(cloudRequest);
        controller.migrate(null);
        verify(jobs).startMigration(false, true, CleaningMethod.OCR, fileIds);
        verify(jobs).startMigration(false, true, CleaningMethod.VISION, fileIds);
        verify(jobs).startMigration(false, true, CleaningMethod.DEEPSEEK_OCR, fileIds);
        verify(jobs).startMigration(false, true);
    }
}
