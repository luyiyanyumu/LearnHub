package org.dyh.learnhub.controller;

import lombok.RequiredArgsConstructor;
import org.dyh.learnhub.common.Result;
import org.dyh.learnhub.service.DocumentBlockRecognition;
import org.dyh.learnhub.service.DocumentBlockRecognitionJobs;
import org.dyh.learnhub.service.DocumentBlockReview;
import org.dyh.learnhub.service.DocumentDeepSeekOcrClient;
import org.dyh.learnhub.service.DocumentIngestionService;
import org.dyh.learnhub.service.DocumentOcrClient;
import org.dyh.learnhub.service.DocumentStructureClient;
import org.dyh.learnhub.service.FileStorageService;
import org.dyh.learnhub.service.FileStorageService.CleaningMethod;
import org.dyh.learnhub.service.DocumentVisionClient;
import org.dyh.learnhub.service.DocumentProcessingJobs;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/files")
@RequiredArgsConstructor
public class DocumentExtractionController {
    private final FileStorageService files;
    private final DocumentOcrClient ocr;
    private final DocumentVisionClient vision;
    private final DocumentProcessingJobs jobs;
    private final DocumentStructureClient structure;
    private final DocumentDeepSeekOcrClient deepSeekOcr;
    private final DocumentBlockRecognitionJobs blockRecognitionJobs;

    @GetMapping("/document-extraction/capabilities")
    public Result<Map<String, Object>> capabilities() {
        Map<String,Object> result=new java.util.LinkedHashMap<>(ocr.capabilities());
        var visionCapability = vision.capabilities();
        result.put("vision", visionCapability);
        result.put("multimodal", visionCapability);
        result.put("cloudFormulaReview", blockRecognitionJobs.cloudFormulaReviewCapabilities());
        result.put("deepseekOcr", deepSeekOcr.capabilities());
        var scan=structure.capabilities();
        result.put("structure",scan);
        result.put("defaultEngine",structure.configured()?"pp-structurev3":"tesseract");
        result.put("defaultMode",structure.configured()?"full-page-scan":"text-first");
        return Result.ok(result);
    }

    @GetMapping("/{id}/extraction")
    public Result<Object> extraction(@PathVariable Long id) { return Result.ok(files.extractionForReview(id)); }

    public record ScanResetRequest(String resetRevision) { }

    @PostMapping("/{id}/reset-scan-results")
    public Result<Map<String,Object>> resetScanResults(@PathVariable Long id, @RequestBody ScanResetRequest request) {
        try (var lease = blockRecognitionJobs.beginIndividualReview(id)) {
            return Result.ok(jobs.resetScanResults(id, request == null ? null : request.resetRevision()));
        }
    }

    @ExceptionHandler(FileStorageService.MarkdownCandidateUnavailable.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Result<Void> markdownCandidateUnavailable(FileStorageService.MarkdownCandidateUnavailable stale) {
        return Result.error(409, stale.getMessage());
    }

    @GetMapping("/{id}/markdown")
    public Result<Map<String,Object>> markdown(@PathVariable Long id, @RequestParam(defaultValue="latest") String version,
                                              @RequestParam(required=false) String sourceRevision,
                                              @RequestParam(required=false) String artifactRevision,
                                              @RequestParam(defaultValue="false") boolean reader) {
        return Result.ok(files.markdownOf(id,version,sourceRevision,artifactRevision,reader));
    }

    @GetMapping("/{id}/markdown/download")
    public ResponseEntity<byte[]> markdownDownload(@PathVariable Long id, @RequestParam(defaultValue="latest") String version,
                                                    @RequestParam(required=false) String sourceRevision,
                                                    @RequestParam(required=false) String artifactRevision) {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("text/markdown;charset=UTF-8"))
                .header("Content-Disposition","attachment; filename=\"document.md\"")
                .header("Cache-Control","no-store").body(files.markdownBytes(id,version,sourceRevision,artifactRevision));
    }

    @GetMapping("/{id}/markdown/bundle")
    public ResponseEntity<StreamingResponseBody> bundle(@PathVariable Long id, @RequestParam(defaultValue="latest") String version,
                                         @RequestParam(required=false) String sourceRevision,
                                         @RequestParam(required=false) String artifactRevision) {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip"))
                .header("Content-Disposition","attachment; filename=\"document-markdown.zip\"")
                .header("Cache-Control","no-store").body(files.streamMarkdownBundle(id,version,sourceRevision,artifactRevision));
    }

    @GetMapping("/{id}/extracted-assets/{hash}.png")
    public ResponseEntity<byte[]> asset(@PathVariable Long id,@PathVariable String hash,@RequestParam String sourceRevision) {
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).header("X-Content-Type-Options","nosniff")
                .header("Cache-Control","private, no-store").body(files.markdownAsset(id,hash,sourceRevision));
    }

    public record MediaRequest(boolean force,boolean localScan) {
        public MediaRequest(boolean force) { this(force,false); }
    }
    @PostMapping("/{id}/process-media")
    public Result<Map<String,Object>> processMedia(@PathVariable Long id,@RequestBody(required=false) MediaRequest request) {
        return Result.ok(request!=null && request.localScan() ? jobs.startMedia(id,request.force(),true)
                : jobs.startMedia(id,request!=null && request.force()));
    }
    @GetMapping("/media-jobs/{job}")
    public Result<Map<String,Object>> mediaStatus(@PathVariable String job) { return Result.ok(jobs.status(job,"media")); }

    public record ExtractionRequest(boolean resume,boolean force,String method) {
        public ExtractionRequest(boolean resume) { this(resume,false,null); }
        public ExtractionRequest(boolean resume,boolean force) { this(resume,force,null); }
    }

    @PostMapping("/{id}/extraction-jobs")
    public Result<Map<String,Object>> startExtraction(@PathVariable Long id,@RequestBody(required=false) ExtractionRequest request) {
        var method = cleaningMethod(request == null ? null : request.method());
        if (method != CleaningMethod.DEFAULT)
            return Result.ok(jobs.startCleaning(id, request.resume(), request.force(), method));
        return Result.ok(request!=null && request.force() ? jobs.startExtraction(id,request.resume(),true)
                : jobs.startExtraction(id,request!=null && request.resume()));
    }

    private CleaningMethod cleaningMethod(String method) {
        return switch (method) {
            case null -> CleaningMethod.DEFAULT;
            case "ocr" -> CleaningMethod.OCR;
            case "vision" -> {
                requireCleaningCapability(vision.capabilities(), "多模态大模型不可用");
                yield CleaningMethod.VISION;
            }
            case DocumentIngestionService.DEEPSEEK_OCR_METHOD -> {
                requireCleaningCapability(deepSeekOcr.capabilities(), "DeepSeek 官方 OCR 不可用");
                yield CleaningMethod.DEEPSEEK_OCR;
            }
            default -> throw new IllegalArgumentException("请选择受支持的数据清洗方式");
        };
    }

    private static void requireCleaningCapability(Map<String,Object> capability, String fallback) {
        if (!Boolean.TRUE.equals(capability.get("available")))
            throw new IllegalArgumentException(String.valueOf(capability.getOrDefault("reason", fallback)));
    }

    @GetMapping("/extraction-jobs/{job}")
    public Result<Map<String,Object>> extractionStatus(@PathVariable String job) { return Result.ok(jobs.status(job,"extraction")); }

    @GetMapping("/active-cleaning-jobs")
    public Result<List<Map<String,Object>>> activeCleaningJobs() { return Result.ok(jobs.activeCleaningJobs()); }

    @PostMapping("/extraction-jobs/{job}/pause")
    public Result<Map<String,Object>> pauseExtraction(@PathVariable String job) { return Result.ok(jobs.pause(job,"extraction")); }

    @PostMapping("/extraction-jobs/{job}/resume")
    public Result<Map<String,Object>> resumeExtraction(@PathVariable String job) { return Result.ok(jobs.resume(job,"extraction")); }

    @PostMapping("/{id}/process-structure")
    public Result<Map<String,Object>> processStructure(@PathVariable Long id,@RequestBody(required=false) ExtractionRequest request) {
        var capability=structure.capabilities();
        if (!Boolean.TRUE.equals(capability.get("available")))
            throw new IllegalArgumentException(String.valueOf(capability.getOrDefault("message","结构化识别服务不可用")));
        return Result.ok(jobs.startStructure(id,request!=null && request.resume()));
    }

    @GetMapping("/structure-jobs/{job}")
    public Result<Map<String,Object>> structureStatus(@PathVariable String job) { return Result.ok(jobs.status(job,"structure")); }

    @PostMapping("/structure-jobs/{job}/pause")
    public Result<Map<String,Object>> pauseStructure(@PathVariable String job) { return Result.ok(jobs.pause(job,"structure")); }

    @PostMapping("/structure-jobs/{job}/resume")
    public Result<Map<String,Object>> resumeStructure(@PathVariable String job) { return Result.ok(jobs.resume(job,"structure")); }

    public record FormulaReview(String blockId,String sourceRevision,String expectedLatex,String latex,Boolean pendingScan,String artifactRevision) {
        public FormulaReview(String blockId,String sourceRevision,String expectedLatex,String latex,Boolean pendingScan) {
            this(blockId,sourceRevision,expectedLatex,latex,pendingScan,null);
        }
    }
    @PostMapping("/{id}/confirm-structure-formula")
    public Result<Map<String,Object>> confirmStructureFormula(@PathVariable Long id,@RequestBody FormulaReview review) {
        return Result.ok(files.confirmStructuredFormula(id,review.blockId(),review.sourceRevision(),review.expectedLatex(),review.latex(),
                Boolean.TRUE.equals(review.pendingScan()),review.artifactRevision()));
    }

    @PostMapping("/{id}/review-extraction-block")
    public Result<Map<String, Object>> reviewExtractionBlock(@PathVariable Long id, @RequestBody FileStorageService.BlockReview review) {
        try (var lease = blockRecognitionJobs.beginIndividualReview(id)) {
            return Result.ok(files.reviewExtractionBlock(id, review));
        } catch (FileStorageService.BlockRecognitionRevisionChanged stale) {
            return Result.error(409, stale.getMessage());
        }
    }

    @PostMapping("/{id}/confirm-extraction-blocks")
    public Result<FileStorageService.SelectedConfirmationResult> confirmSelectedExtractionBlocks(@PathVariable Long id,
            @RequestBody FileStorageService.SelectedConfirmations request) {
        try {
            return Result.ok(blockRecognitionJobs.confirmSelected(id, request));
        } catch (FileStorageService.BlockRecognitionRevisionChanged stale) {
            return Result.error(409, stale.getMessage());
        }
    }

    @PostMapping("/document-extraction/review-preview")
    public Result<Map<String, String>> previewReviewDraft(@RequestBody DocumentBlockReview.Draft draft) {
        return Result.ok(Map.of("markdown", DocumentBlockReview.preview(draft)));
    }

    @PostMapping("/{id}/recognize-extraction-block")
    public Result<DocumentBlockRecognition.Preview> recognizeExtractionBlock(@PathVariable Long id,
            @RequestBody FileStorageService.BlockRecognitionRequest request) {
        try (var lease = blockRecognitionJobs.beginIndividualReview(id)) {
            return Result.ok(files.recognizeSingleExtractionBlock(id, request));
        } catch (FileStorageService.BlockRecognitionRevisionChanged stale) {
            return Result.error(409, stale.getMessage());
        } catch (DocumentBlockRecognition.AmbiguousCrop ambiguous) {
            return Result.error(422, ambiguous.getMessage());
        }
    }

    public static final class BlockRecognitionJobRequest {
        public String version, sourceRevision, artifactRevision, method;
        private List<FileStorageService.BlockRecognitionRef> blocks;

        public BlockRecognitionJobRequest() { }
        public BlockRecognitionJobRequest(String version, String sourceRevision, String artifactRevision, String method) {
            this.version = version;
            this.sourceRevision = sourceRevision;
            this.artifactRevision = artifactRevision;
            this.method = method;
        }
        // An omitted selection retains the original whole-report behavior. Explicit null must never widen the request.
        @com.fasterxml.jackson.annotation.JsonSetter("blocks")
        public void setBlocks(List<FileStorageService.BlockRecognitionRef> selection) {
            blocks = selection == null ? List.of() : selection;
        }
        public List<FileStorageService.BlockRecognitionRef> blocks() { return blocks; }
    }
    public record CloudFormulaReviewJobRequest(String version, String sourceRevision, String artifactRevision,
                                                Integer page, String blockId) { }
    public record BlockRecognitionJobScope(String version, String sourceRevision) { }
    public record BlockRecognitionResultsRequest(String version, String sourceRevision, String artifactRevision,
                                                  List<FileStorageService.BlockRecognitionRef> blocks) { }

    @PostMapping("/{id}/block-recognition-jobs")
    public Result<DocumentBlockRecognitionJobs.Status> startBlockRecognitionJob(@PathVariable Long id,
            @RequestBody BlockRecognitionJobRequest request) {
        var capability = switch (String.valueOf(request.method)) {
            case "ocr" -> ocr.capabilities();
            case "deepseek_ocr" -> deepSeekOcr.capabilities();
            case "vision" -> vision.capabilities();
            default -> throw new IllegalArgumentException("请选择支持的重新识别方式");
        };
        if (!Boolean.TRUE.equals(capability.get("available"))) {
            throw new IllegalArgumentException("所选识别方式暂不可用，请检查模型配置");
        }
        try {
            return Result.ok(request.blocks() == null
                    ? blockRecognitionJobs.start(id, request.version, request.sourceRevision, request.artifactRevision, request.method)
                    : blockRecognitionJobs.start(id, request.version, request.sourceRevision, request.artifactRevision, request.method, request.blocks()));
        } catch (FileStorageService.BlockRecognitionRevisionChanged stale) {
            return Result.error(409, stale.getMessage());
        }
    }

    @PostMapping("/{id}/block-recognition-jobs/cloud-formula-review")
    public Result<DocumentBlockRecognitionJobs.Status> startCloudFormulaReview(@PathVariable Long id,
            @RequestBody CloudFormulaReviewJobRequest request) {
        if (request.page() == null && request.blockId() == null) {
            return Result.ok(blockRecognitionJobs.startCloudFormulaReview(id, request.version(), request.sourceRevision(),
                    request.artifactRevision()));
        }
        if (request.page() == null || request.page() < 1 || request.blockId() == null || request.blockId().isBlank())
            throw new IllegalArgumentException("请指定要核对的原文页和公式");
        return Result.ok(blockRecognitionJobs.startCloudFormulaReview(id, request.version(), request.sourceRevision(),
                request.artifactRevision(), new FileStorageService.BlockRecognitionRef(request.page(), request.blockId())));
    }

    @GetMapping("/{id}/block-recognition-job")
    public Result<DocumentBlockRecognitionJobs.Status> blockRecognitionJob(@PathVariable Long id,
            @RequestParam String version, @RequestParam String sourceRevision) {
        return Result.ok(blockRecognitionJobs.latest(id, version, sourceRevision));
    }

    @PostMapping("/{id}/block-recognition-job/stop")
    public Result<DocumentBlockRecognitionJobs.Status> stopBlockRecognitionJob(@PathVariable Long id,
            @RequestBody BlockRecognitionJobScope scope) {
        return Result.ok(blockRecognitionJobs.stop(id, scope.version(), scope.sourceRevision()));
    }

    @PostMapping("/{id}/block-recognition-results")
    public Result<List<DocumentBlockRecognitionJobs.Item>> blockRecognitionResults(@PathVariable Long id,
            @RequestBody BlockRecognitionResultsRequest request) {
        return Result.ok(blockRecognitionJobs.results(id, request.version(), request.sourceRevision(),
                request.artifactRevision(), request.blocks()));
    }

    @PostMapping("/{id}/review-extraction-batch")
    public Result<Map<String, Object>> reviewExtractionBatch(@PathVariable Long id, @RequestBody FileStorageService.BatchBlockReview review) {
        return Result.ok(files.reviewExtractionBatch(id, review));
    }

    @PostMapping("/{id}/review-ocr-noise")
    public Result<Map<String, Object>> reviewOcrNoise(@PathVariable Long id, @RequestBody FileStorageService.OcrNoiseReviewRequest request) {
        return Result.ok(files.reviewSavedOcrNoise(id, request));
    }

    @PostMapping("/{id}/review-decorative-figures")
    public Result<Map<String, Object>> reviewDecorativeFigures(@PathVariable Long id,
                                                               @RequestBody FileStorageService.DecorativeFigureReview review) {
        return Result.ok(files.reviewDecorativeFigures(id, review));
    }

    @PostMapping("/{id}/retain-original-figures")
    public Result<Map<String, Object>> retainOriginalFigures(@PathVariable Long id,
                                                             @RequestBody FileStorageService.OriginalFigureRetention request) {
        return Result.ok(files.retainOriginalFigures(id, request));
    }

    public record FormulaCodeRepair(String version, String sourceRevision, String artifactRevision,
                                    List<FileStorageService.FormulaCodeCorrection> corrections) { }

    @PostMapping("/{id}/correct-formula-code")
    public Result<Map<String, Object>> correctFormulaCode(@PathVariable Long id, @RequestBody FormulaCodeRepair repair) {
        return Result.ok(files.correctFormulaCode(id, repair.version(), repair.sourceRevision(), repair.artifactRevision(),
                repair.corrections()));
    }

    public record ScanPublication(String sourceRevision,String artifactRevision) { }
    @PostMapping("/{id}/publish-scan")
    public Result<Map<String,Object>> publishScan(@PathVariable Long id,@RequestBody ScanPublication review) {
        return Result.ok(files.publishScan(id,review.sourceRevision(),review.artifactRevision()));
    }

    public record PublishedFormulaRecovery(String sourceRevision, String artifactRevision, String publishedArtifactRevision,
                                           Integer page, String blockId, boolean allRecoverable, boolean keepBoth) { }

    @PostMapping("/{id}/resolve-published-formula")
    public Result<Map<String, Object>> resolvePublishedFormula(@PathVariable Long id,
            @RequestBody FileStorageService.PublishedFormulaResolution request) {
        try {
            return Result.ok(files.resolvePublishedFormula(id, request));
        } catch (FileStorageService.BlockRecognitionRevisionChanged stale) {
            return Result.error(409, stale.getMessage());
        }
    }

    @PostMapping("/{id}/resolve-published-formulas")
    public Result<Map<String, Object>> resolveSelectedFormulas(@PathVariable Long id,
            @RequestBody FileStorageService.SelectedFormulaDecision request) {
        try {
            return Result.ok(files.resolveSelectedFormulas(id, request));
        } catch (FileStorageService.BlockRecognitionRevisionChanged stale) {
            return Result.error(409, stale.getMessage());
        }
    }

    @PostMapping("/{id}/link-code-continuation")
    public Result<Map<String, Object>> linkCodeContinuation(@PathVariable Long id,
            @RequestBody FileStorageService.CodeContinuation request) {
        try {
            return Result.ok(files.linkCodeContinuation(id, request));
        } catch (FileStorageService.BlockRecognitionRevisionChanged stale) {
            return Result.error(409, stale.getMessage());
        }
    }

    @PostMapping("/{id}/repair-code-regions")
    public Result<Map<String, Object>> repairCodeRegions(@PathVariable Long id,
            @RequestBody FileStorageService.CodeRegionRepair request) {
        try {
            return Result.ok(files.repairCodeRegions(id, request));
        } catch (FileStorageService.BlockRecognitionRevisionChanged stale) {
            return Result.error(409, stale.getMessage());
        }
    }

    @PostMapping("/{id}/repair-table-regions")
    public Result<Map<String, Object>> repairTableRegions(@PathVariable Long id,
            @RequestBody FileStorageService.TableRegionRepair request) {
        try {
            return Result.ok(files.repairTableRegions(id, request));
        } catch (FileStorageService.BlockRecognitionRevisionChanged stale) {
            return Result.error(409, stale.getMessage());
        }
    }

    @PostMapping("/{id}/recognize-published-formula")
    public Result<DocumentBlockRecognition.Preview> recognizePublishedFormula(@PathVariable Long id,
            @RequestBody FileStorageService.PublishedFormulaRecognition request) {
        try {
            return Result.ok(files.recognizePublishedFormula(id, request));
        } catch (FileStorageService.BlockRecognitionRevisionChanged stale) {
            return Result.error(409, stale.getMessage());
        } catch (DocumentBlockRecognition.AmbiguousCrop ambiguous) {
            return Result.error(422, ambiguous.getMessage());
        }
    }

    @PostMapping("/{id}/retain-published-formula")
    public Result<Map<String, Object>> retainPublishedFormula(@PathVariable Long id, @RequestBody PublishedFormulaRecovery review) {
        try {
            if (review.allRecoverable()) {
                if (review.page() != null || review.blockId() != null || review.keepBoth())
                    throw new IllegalArgumentException("批量沿用时无需指定单条公式");
                return Result.ok(files.retainPublishedFormulas(id, review.sourceRevision(), review.artifactRevision(),
                        review.publishedArtifactRevision()));
            }
            if (review.page() == null || review.page() < 1 || review.blockId() == null || review.blockId().isBlank())
                throw new IllegalArgumentException("请指定要沿用的原文页和公式");
            return Result.ok(files.retainPublishedFormula(id, review.sourceRevision(), review.artifactRevision(),
                    review.publishedArtifactRevision(), review.page(), review.blockId(), review.keepBoth()));
        } catch (FileStorageService.BlockRecognitionRevisionChanged stale) {
            return Result.error(409, stale.getMessage());
        }
    }

    public record MigrationRequest(boolean force,Boolean processMedia,String method,List<Long> fileIds) {
        public MigrationRequest(boolean force,Boolean processMedia) { this(force,processMedia,null,null); }
    }
    @PostMapping("/markdown-migrations")
    public Result<Map<String,Object>> migrate(@RequestBody(required=false) MigrationRequest request) {
        boolean force = request != null && request.force();
        boolean processMedia = request == null || !Boolean.FALSE.equals(request.processMedia());
        var method = cleaningMethod(request == null ? null : request.method());
        var fileIds = request == null ? null : request.fileIds();
        return Result.ok(method == CleaningMethod.DEFAULT && fileIds == null ? jobs.startMigration(force,processMedia)
                : jobs.startMigration(force,processMedia,method,fileIds));
    }
    @GetMapping("/markdown-migrations/{job}")
    public Result<Map<String,Object>> migrationStatus(@PathVariable String job) { return Result.ok(jobs.status(job,"migration")); }

    @GetMapping("/{id}/extraction-page-image")
    public ResponseEntity<byte[]> sourcePage(@PathVariable Long id, @RequestParam(defaultValue = "1") int page,
                                           @RequestParam(required = false) String sourceRevision) {
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG)
                .header("Cache-Control", "no-store").header("X-Content-Type-Options", "nosniff")
                .body(files.extractionPageImage(id, page, sourceRevision));
    }

    @GetMapping("/{id}/extraction-block-image")
    public ResponseEntity<byte[]> sourceBlock(@PathVariable Long id, @RequestParam int page, @RequestParam String blockId,
                                              @RequestParam String sourceRevision, @RequestParam String version,
                                              @RequestParam(required = false) String artifactRevision,
                                              @RequestParam(defaultValue = "false") boolean exact) {
        var evidence = files.extractionBlockCrop(id, page, blockId, sourceRevision, version, artifactRevision, exact);
        var response = ResponseEntity.ok().contentType(MediaType.IMAGE_PNG)
                .header("Cache-Control", "private, no-store").header("X-Content-Type-Options", "nosniff");
        if (evidence.formula()) {
            response.header("X-LearnHub-Formula-Crop", evidence.possibleClipping() ? "possible-clipping" : "complete");
            if (evidence.revision() != null) response.header("X-LearnHub-Crop-Revision", evidence.revision());
            if (evidence.manual()) response.header("X-LearnHub-Formula-Crop-Source", "manual-region");
            else if (evidence.reused()) response.header("X-LearnHub-Formula-Crop-Source", "reused-region");
        }
        return response.body(evidence.png());
    }

    @GetMapping("/{id}/extraction-block-crop")
    public ResponseEntity<Result<FileStorageService.FormulaCropRegion>> formulaCrop(@PathVariable Long id,
            @RequestParam int page, @RequestParam String blockId, @RequestParam String sourceRevision,
            @RequestParam String version, @RequestParam String artifactRevision) {
        var region = files.formulaCropRegion(id,
                new FileStorageService.FormulaCropRequest(version, sourceRevision, artifactRevision, page, blockId, null));
        return ResponseEntity.ok().header("Cache-Control", "private, no-store").body(Result.ok(region));
    }

    @PutMapping("/{id}/extraction-block-crop")
    public Result<FileStorageService.FormulaCropRegion> saveFormulaCrop(@PathVariable Long id,
            @RequestBody FileStorageService.FormulaCropRequest request) {
        return Result.ok(files.saveFormulaCropRegion(id, request));
    }

    public record LocateRequest(String text) { }

    @PostMapping("/{id}/source-locations")
    public Result<?> locate(@PathVariable Long id, @RequestBody LocateRequest input) {
        if (input.text() == null || input.text().isBlank() || input.text().length() > 32_000)
            throw new IllegalArgumentException("定位正文须为 1～32000 个字符");
        return Result.ok(files.sourceLocations(id, input.text()));
    }
}
