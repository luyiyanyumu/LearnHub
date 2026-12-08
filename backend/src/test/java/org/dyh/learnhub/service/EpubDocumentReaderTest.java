package org.dyh.learnhub.service;

import org.dyh.learnhub.entity.FileInfo;
import org.dyh.learnhub.mapper.FileInfoMapper;
import org.dyh.learnhub.service.DocumentIngestionService.Block;
import org.dyh.learnhub.service.DocumentIngestionService.Extraction;
import org.dyh.learnhub.service.DocumentIngestionService.Page;
import org.dyh.learnhub.service.DocumentIngestionService.Presentation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EpubDocumentReaderTest {
    @TempDir Path temp;

    @Test
    void opensChaptersInSpineOrderAndExtractsSafeEmbeddedImagesWithoutOcr() throws Exception {
        Path book = archive("""
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <manifest>
                    <item id="end" href="text/end.xhtml" media-type="application/xhtml+xml"/>
                    <item id="start" href="text/start%20here.xhtml" media-type="application/xhtml+xml"/>
                    <item id="cover" href="images/cover.png" media-type="image/png"/>
                    <item id="nav" href="nav.xhtml" properties="nav" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine><itemref idref="start"/><itemref idref="end"/></spine>
                </package>
                """, Map.of(
                "OPS/text/end.xhtml", bytes("<html><body><h1>结尾</h1><p>最后一节的正文。</p></body></html>"),
                "OPS/text/start here.xhtml", bytes("""
                        <html xmlns="http://www.w3.org/1999/xhtml"><body>
                        <h1>开头</h1><p>简短<strong>说明</strong>和<a href="end.xhtml#section">结尾</a>。</p>
                        <pre><code class="language-bash">echo hello
                          echo world</code></pre>
                        <figure><img src="../images/cover.png" alt="合成插图"/><figcaption>插图说明</figcaption></figure>
                        <img src="https://example.test/remote.png" alt="外部图片"/>
                        <a href="javascript:void(0)">普通文字</a><script>EXCLUDED_SCRIPT_TEXT</script>
                        <ol><li>第一条</li><li>第二条</li></ol>
                        <table><tr><th>姓名</th><th>年龄</th></tr><tr><td>例子</td><td>31</td></tr></table>
                        </body></html>
                        """),
                "OPS/nav.xhtml", bytes("""
                        <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><body>
                          <nav epub:type="toc"><ol><li><a href="text/start%20here.xhtml">导航一</a></li>
                          <li><a href="text/end.xhtml">导航二</a></li></ol></nav>
                        </body></html>
                        """),
                "OPS/images/cover.png", pixel()));

        var preview = EpubDocumentReader.preview(book);
        assertEquals("epub", preview.get("format"));
        assertEquals(List.of(
                Map.of("page", 1, "title", "导航一", "anchor", "epub-chapter-1"),
                Map.of("page", 2, "title", "导航二", "anchor", "epub-chapter-2")), preview.get("chapters"));
        String html = String.valueOf(preview.get("html"));
        assertTrue(html.indexOf(">开头<") < html.indexOf(">结尾</h1>"));
        assertTrue(html.contains("href=\"#epub-chapter-2\""));
        assertTrue(html.contains("data:image/png;base64,"));
        assertFalse(html.contains("EXCLUDED_SCRIPT_TEXT"));
        assertFalse(html.contains("remote.png"));
        assertFalse(html.contains("javascript:"));

        var extraction = DocumentFormatAdapter.extract(book, "epub");
        assertEquals(List.of("导航一", "导航二"), extraction.pages().stream().map(DocumentIngestionService.Page::label).toList());
        assertEquals("chapter", extraction.pages().getFirst().coordinateUnit());
        assertTrue(extraction.markdown().contains("简短**说明**"));
        assertTrue(extraction.markdown().contains("第二条"));
        assertTrue(extraction.markdown().contains("年龄"));
        assertFalse(extraction.text().contains("EXCLUDED_SCRIPT_TEXT"));
        var code = extraction.pages().getFirst().blocks().stream().filter(block -> "code".equals(block.type())).findFirst().orElseThrow();
        assertEquals("echo hello\n  echo world", code.cleanText());
        assertEquals(DocumentMarkdownWriter.fenced(code.cleanText(), "bash"), code.markdown());

        var vision = mock(DocumentVisionClient.class);
        var ocr = mock(DocumentOcrClient.class);
        var media = new DocumentMediaProcessor(null, ocr, vision);
        try {
            var withAssets = media.process(7L, book, "epub", extraction, false, true);
            var image = withAssets.pages().getFirst().blocks().stream().filter(block -> "figure".equals(block.type())).findFirst().orElseThrow();
            assertTrue(image.src().matches("assets/[a-f0-9]{64}\\.png"));
            assertTrue(DocumentMarkdownWriter.render(withAssets).markdown().contains(image.src()));
            assertTrue(Files.isRegularFile(temp.resolve(".derived/7").resolve(image.src())));
            verifyNoInteractions(ocr, vision);
        } finally {
            media.close();
        }
    }

    @Test
    void chapterPreviewOnlyOpensTheRequestedBodyAndDefersImageDecoding() throws Exception {
        Path book = archive("""
                <package><manifest>
                  <item id="first" href="one.xhtml" media-type="application/xhtml+xml"/>
                  <item id="second" href="two.xhtml" media-type="application/xhtml+xml"/>
                  <item id="broken" href="broken.xhtml" media-type="application/xhtml+xml"/>
                  <item id="picture" href="broken.png" media-type="image/png"/>
                </manifest><spine><itemref idref="first"/><itemref idref="second"/><itemref idref="broken"/></spine></package>
                """, Map.of("OPS/one.xhtml", bytes("<html><body><h1>第一节标题</h1><img src=\"broken.png\"/></body></html>"),
                        "OPS/two.xhtml", bytes("<html><body><h1>第二节标题</h1><p>只在第二节</p></body></html>"),
                        "OPS/broken.xhtml", bytes("broken"), "OPS/broken.png", bytes("broken")));
        var first = EpubDocumentReader.preview(book, 1, true);
        String reference = "epub:" + java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(bytes("OPS/broken.png"));
        assertEquals(1, first.get("page"));
        assertEquals("第一节标题", first.get("title"));
        assertEquals(List.of(), first.get("warnings")); // Neither the invalid later body nor the corrupt image was decoded.
        assertEquals(List.of(Map.of("page", 1, "anchor", "epub-chapter-1", "title", "第一节标题"),
                Map.of("page", 2, "anchor", "epub-chapter-2", "title", "第 2 节"),
                Map.of("page", 3, "anchor", "epub-chapter-3", "title", "第 3 节")), first.get("chapters"));
        assertTrue(first.get("html").toString().contains("src=\"" + reference + "\""));
        assertFalse(first.get("html").toString().contains("只在第二节"));
        assertThrows(IOException.class, () -> EpubDocumentReader.image(book, reference));
        var second = EpubDocumentReader.preview(book, 2, false);
        assertEquals(2, second.get("page"));
        assertEquals("第二节标题", second.get("title"));
        assertFalse(second.containsKey("chapters"));
        assertFalse(second.get("html").toString().contains("epub-chapter-1"));
        assertTrue(second.get("html").toString().contains("只在第二节"));
        assertNotEquals(List.of(), EpubDocumentReader.preview(book, 3, false).get("warnings"));
        assertEquals(1, EpubDocumentReader.preview(book, 999, true).get("page"));
        assertThrows(IllegalArgumentException.class, () -> EpubDocumentReader.preview(book, 999, false));
        assertThrows(IllegalArgumentException.class, () -> EpubDocumentReader.preview(book, 0, true));
    }

    @Test
    void reviewAnchorsMatchExtractedFigureOccurrencesEvenWhenAnImageIsReused() throws Exception {
        Path book = archive("""
                <package><manifest><item id="ch" href="chapter.xhtml" media-type="application/xhtml+xml"/>
                <item id="picture" href="illustration.png" media-type="image/png"/></manifest>
                <spine><itemref idref="ch"/><itemref idref="picture"/></spine></package>""", Map.of(
                "OPS/chapter.xhtml", bytes("""
                        <html><body><h1>合成章节</h1><p><img id="epub-image-p1-b99" src="illustration.png"/></p>
                        <p><img alt="远程插图" src="https://example.invalid/image.png"/></p>
                        <table><tr><td><strong>合成表格</strong><img src="illustration.png"/></td></tr></table></body></html>"""),
                "OPS/illustration.png", pixel()));
        var extraction = DocumentFormatAdapter.extract(book,"epub");
        for (var page : extraction.pages()) {
            var figures = page.blocks().stream().filter(DocumentBlockReview::isFigure).toList();
            assertEquals(page.page()==1 ? 2 : 1, figures.size());
            String plain = EpubDocumentReader.preview(book,page.page(),false).get("html").toString();
            assertFalse(plain.contains("id=\"epub-image-"));
            String anchored = EpubDocumentReader.preview(book,page.page(),false,true).get("html").toString();
            var matcher = java.util.regex.Pattern.compile("<img[^>]+src=\"(epub:[A-Za-z0-9_-]+)\" id=\"epub-image-([^\"]+)\"").matcher(anchored);
            for (var figure : figures) {
                assertTrue(matcher.find());
                assertEquals(figure.src(),matcher.group(1));
                assertEquals(figure.id(),matcher.group(2));
            }
            assertFalse(matcher.find());
            assertFalse(anchored.contains("p1-b99"));
        }
    }

    @Test
    void readsEpubTwoPublicDoctypeAndNcxLabelsLocally() throws Exception {
        Path book = archive("""
                <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                  <manifest>
                    <item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml"/>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                  </manifest>
                  <spine toc="ncx"><itemref idref="chapter"/></spine>
                </package>
                """, Map.of(
                "OPS/chapter.xhtml", bytes("""
                        <!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.1//EN" "http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd">
                        <html xmlns="http://www.w3.org/1999/xhtml"><body><p>文字&nbsp;和实体 &amp; 示例。</p></body></html>
                        """),
                "OPS/toc.ncx", bytes("""
                        <!DOCTYPE ncx PUBLIC "-//NISO//DTD ncx 2005-1//EN" "http://www.daisy.org/z3986/2005/ncx-2005-1.dtd">
                        <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/"><navMap>
                          <navPoint id="chapter"><navLabel><text>第一节导读</text></navLabel><content src="chapter.xhtml#start"/></navPoint>
                        </navMap></ncx>
                        """)));
        var report = DocumentFormatAdapter.extract(book, "epub");
        assertEquals("第一节导读", report.pages().getFirst().label());
        assertTrue(report.text().contains("和实体"));
        assertTrue(report.report().warnings().isEmpty());
    }

    @Test
    void scansImageOnlyChaptersAndReusesOldAssetsWithoutPublishingUnverifiedCode() throws Exception {
        Path book = archive("""
                <package><manifest><item id="ch" href="one.xhtml" media-type="application/xhtml+xml"/>
                <item id="a" href="a.png" media-type="image/png"/><item id="b" href="b.png" media-type="image/png"/>
                </manifest><spine><itemref idref="ch"/></spine></package>""", Map.of(
                "OPS/one.xhtml", bytes("<html><body><p><img src=\"a.png\"/></p><p><img src=\"b.png\"/></p></body></html>"),
                "OPS/a.png", pixel(), "OPS/b.png", pixel(3)));
        var input = DocumentFormatAdapter.extract(book, "epub");
        assertEquals("blank", input.pages().getFirst().method());
        var ocr = mock(DocumentOcrClient.class);
        var vision = mock(DocumentVisionClient.class);
        var route = new OcrModelRouting.Endpoint(java.net.URI.create("http://document-ocr:8083/"), "", "synthetic", "");
        when(ocr.localTarget()).thenReturn(route);
        String code = "int main() {\n    return 12;\n}";
        when(ocr.recognize(eq(route), any(), any(), anyBoolean())).thenAnswer(call -> {
            int width = ImageIO.read(new java.io.ByteArrayInputStream(call.getArgument(1,byte[].class))).getWidth();
            String text = width == 2 ? code : "Synthetic drawing caption";
            return new DocumentOcrClient.Result("test","1",width,2,List.of(
                    new DocumentOcrClient.Block("n","para",text,new double[]{0,0,width,2},width==2?.68:.99,3)),List.of());
        });
        var processor = new DocumentMediaProcessor(null,ocr,vision);
        try {
            var baseline = processor.process(21L,book,"epub",input,false,true);
            assertTrue(baseline.pages().getFirst().blocks().stream().filter(DocumentBlockReview::isFigure)
                    .allMatch(b -> b.src().startsWith("assets/")));
            verify(ocr,never()).recognize(any(),any(),any(),anyBoolean());
            var result = DocumentMarkdownWriter.render(processor.process(21L,book,"epub",baseline,false,false,true));
            var candidate = result.pages().getFirst().blocks().stream().filter(b -> "code".equals(b.type())).findFirst().orElseThrow();
            assertEquals(code,candidate.cleanText());
            assertFalse(candidate.indexed());
            assertTrue(DocumentMediaProcessor.localScanNeedsReview(candidate));
            assertTrue(result.markdown().contains(DocumentMarkdownWriter.fenced(code,"c")));
            assertTrue(result.markdown().contains("<img src=\"assets/"));
            assertFalse(result.text().contains("return 12;"));
            assertTrue(result.text().contains("Synthetic drawing caption"));
            var progress = DocumentMediaProcessor.localScanProgress(result);
            assertEquals(2,progress.regions());
            assertEquals(1,progress.completed());
            assertEquals(1,progress.needsReview());
            var edited = DocumentBlockReview.confirm(candidate,"code",code.replace("    return","  return"),"c",candidate.src());
            assertTrue(edited.indexed());
            assertTrue(DocumentBlockReview.hasLocalScanDecision(edited));
            assertEquals(candidate.presentation(),edited.presentation());
            assertTrue(edited.markdown().contains("\n  return"));
            var page=result.pages().getFirst();
            var acceptedPage=new DocumentIngestionService.Page(page.page(),page.width(),page.height(),page.coordinateUnit(),page.method(),
                    page.blocks().stream().map(b -> b.id().equals(candidate.id()) ? edited : b).toList(),page.label());
            var accepted=new DocumentIngestionService.Extraction(result.status(),result.text(),result.chars(),result.error(),
                    result.sourceSha256(),result.pipelineVersion(),List.of(acceptedPage),result.report());
            var resumed=DocumentMarkdownWriter.render(processor.process(21L,book,"epub",accepted,false,false,true));
            assertTrue(resumed.text().contains("return 12;"));
            assertTrue(resumed.markdown().contains("\n  return 12;"));
            assertEquals(0,DocumentMediaProcessor.localScanProgress(resumed).needsReview());
            // Fresh epub: references can reuse the same per-image OCR cache even on a clean structural re-extraction.
            processor.process(21L,book,"epub",input,false,false,true);
            processor.process(21L,book,"epub",result,false,false,true);
            // A V1 cache stored every image classified as code as pending, even with a high OCR score.
            // Drop the new evidence fields to exercise a real pre-policy JSON read on fresh extraction.
            var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
            Path legacyCache;
            try (var files=Files.list(temp.resolve(".derived/21/local-scan"))) {
                legacyCache=files.filter(f->{
                    try { return candidate.src().equals(mapper.readTree(f.toFile()).path("image").asText()); }
                    catch (IOException e) { throw new java.io.UncheckedIOException(e); }
                }).findFirst().orElseThrow();
            }
            var saved=(com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(legacyCache.toFile());
            saved.remove(List.of("assessmentVersion","reason"));
            saved.put("confidence",.96);
            mapper.writeValue(legacyCache.toFile(),saved);
            var upgraded=DocumentMarkdownWriter.render(processor.process(21L,book,"epub",input,false,false,true));
            assertEquals(0,DocumentMediaProcessor.localScanProgress(upgraded).needsReview());
            assertTrue(upgraded.text().contains("return 12;"));
            assertEquals("accepted",mapper.readTree(legacyCache.toFile()).path("outcome").asText());
            processor.process(21L,book,"epub",input,false,false,true);
            verify(ocr,times(3)).recognize(eq(route),any(),any(),anyBoolean());
            verifyNoInteractions(vision);
        } finally { processor.close(); }
    }

    @Test
    void interactiveReviewReadsOnlyPinnedEpubPixelsAndAdoptsCodeAndTextSeparately() throws Exception {
        Path archive = archive("""
                <package><manifest><item id="ch" href="one.xhtml" media-type="application/xhtml+xml"/>
                <item id="first" href="left.png" media-type="image/png"/>
                <item id="second" href="right.png" media-type="image/png"/></manifest>
                <spine><itemref idref="ch"/></spine></package>""",Map.of(
                "OPS/one.xhtml",bytes("<html><body><p>In the synthetic book.</p><img src=\"left.png\"/><img src=\"right.png\"/></body></html>"),
                "OPS/left.png",pixel(2),"OPS/right.png",pixel(3)));
        Path source = Files.copy(archive,Files.createDirectories(temp.resolve("uploads")).resolve("synthetic.epub"));
        long id=42L;
        var ocr=mock(DocumentOcrClient.class);
        var deepSeek=mock(DocumentDeepSeekOcrClient.class);
        var vision=mock(DocumentVisionClient.class);
        var media=new DocumentMediaProcessor(null,ocr,vision);
        var info=new FileInfo(); info.setId(id); info.setStoreName("synthetic.epub"); info.setExt("epub"); info.setTextStatus("ok");
        var mapper=mock(FileInfoMapper.class); when(mapper.selectById(id)).thenReturn(info);
        var files=new FileStorageService(mapper,null,null,null,null,null,null,null,null,null);
        files.setBlockRecognition(new DocumentBlockRecognition(ocr,deepSeek,vision));
        String previous=System.getProperty("user.dir");
        try {
            System.setProperty("user.dir",temp.toString());
            var input=media.process(id,source,"epub",DocumentFormatAdapter.extract(source,"epub"),false,true);
            var nativeBlocks=input.pages().getFirst().blocks();
            var first=nativeBlocks.get(1);
            var second=nativeBlocks.get(2);
            var code=reviewMarker(first,"code");
            var text=reviewMarker(second,"para");
            var report=withReviewBlocks(input,List.of(nativeBlocks.getFirst(),first,code,second,text));
            var store=new DocumentExtractionStore();
            store.save(id,source,input);
            info.setTextContent(input.text());
            store.savePendingScan(id,source,report);
            var json = new com.fasterxml.jackson.databind.ObjectMapper();
            var review = json.valueToTree(files.extractionForReview(id));
            assertFalse(review.has("localScanProgress"));
            assertEquals(2, review.path("scanCandidate").path("localScanProgress").path("needsReview").asInt(-1));
            var origin=report.sourceSha256();
            var revision=store.artifactRevision(report);
            var request=new FileStorageService.BlockRecognitionRequest("candidate",origin,revision,1,code.id(),"ocr");
            String observed="    if (ready) {\n        run();\n    }";
            var route=new OcrModelRouting.Endpoint(java.net.URI.create("http://127.0.0.1:8083"),"","synthetic","");
            when(ocr.localTarget()).thenReturn(route);
            var left=new DocumentMediaAssets(id,source).existing(first.src()).png();
            var right=new DocumentMediaAssets(id,source).existing(second.src()).png();
            when(ocr.recognize(eq(route),any(),any(),eq(true))).thenAnswer(call->{
                assertArrayEquals(left,call.getArgument(1,byte[].class));
                return new DocumentOcrClient.Result("local","1",2,2,List.of(
                        new DocumentOcrClient.Block("a","para","    if (ready) {",new double[]{0,0,2,1},.9,3),
                        new DocumentOcrClient.Block("b","para","        run();\n    }",new double[]{0,1,2,2},.9,3)),List.of());
            });
            assertTrue(files.planBlockRecognition(id,"candidate",origin,revision).targets().isEmpty());
            var codeRef = new FileStorageService.BlockRecognitionRef(1,code.id());
            var textRef = new FileStorageService.BlockRecognitionRef(1,text.id());
            var headingRef = new FileStorageService.BlockRecognitionRef(1,nativeBlocks.getFirst().id());
            var selected = files.planSelectedBlockRecognition(id,"candidate",origin,revision,Set.of(codeRef,textRef,headingRef));
            assertEquals(List.of(codeRef,textRef),selected.targets().stream().map(FileStorageService.BlockRecognitionTarget::block).toList());
            assertEquals(1,selected.skipped());
            assertEquals(selected.targets().getFirst().fingerprint(),
                    files.blockRecognitionFingerprints(id,"candidate",origin,revision,List.of(codeRef)).get(codeRef));
            assertThrows(IllegalArgumentException.class,()->files.planSelectedBlockRecognition(id,"candidate",origin,revision,
                    Set.of(codeRef,new FileStorageService.BlockRecognitionRef(2,code.id()))));
            assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class,()->files.planSelectedBlockRecognition(id,"candidate",
                    origin,"f".repeat(64),Set.of(codeRef)));
            assertThrows(IllegalArgumentException.class,()->files.recognizeExtractionBlock(id,request));
            assertThrows(IllegalStateException.class,()->files.recognizeSingleExtractionBlock(id,
                    new FileStorageService.BlockRecognitionRequest("published",origin,store.artifactRevision(input),1,code.id(),"ocr")));
            var candidate=files.recognizeSingleExtractionBlock(id,request);
            assertEquals(new DocumentBlockRecognition.Preview(observed,"code","ocr"),candidate);
            assertEquals(revision,store.artifactRevision(store.readPendingScan(id,source).orElseThrow()));
            var confirmed=files.reviewExtractionBlock(id,new FileStorageService.BlockReview("candidate",origin,revision,1,
                    code.id(),"confirm",candidate.content(),candidate.contentType(),"c"));
            var updated=(Block)confirmed.get("block");
            assertEquals(first.src(),updated.src());
            assertTrue(updated.indexed());
            assertTrue(updated.markdown().contains("\n    if (ready) {"));
            assertTrue(DocumentBlockReview.hasLocalScanDecision(updated));
            assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class,()->files.recognizeSingleExtractionBlock(id,request));
            String nextRevision=String.valueOf(confirmed.get("artifactRevision"));
            var textRequest=new FileStorageService.BlockRecognitionRequest("candidate",origin,nextRevision,1,text.id(),"ocr");
            when(ocr.recognize(any(byte[].class),any())).thenAnswer(call->{
                assertArrayEquals(right,call.getArgument(0,byte[].class));
                return new DocumentOcrClient.Result("local","1",3,2,List.of(
                        new DocumentOcrClient.Block("a","para","A transcribed synthetic label",new double[]{0,0,3,2},.95,4)),List.of());
            });
            var label=files.recognizeSingleExtractionBlock(id,textRequest);
            assertEquals("text",label.contentType());
            files.reviewExtractionBlock(id,new FileStorageService.BlockReview("candidate",origin,nextRevision,1,text.id(),"confirm",label.content(),"text",null));
            var saved=store.readPendingScan(id,source).orElseThrow();
            assertEquals(0,DocumentMediaProcessor.localScanProgress(saved).needsReview());
            assertTrue(saved.text().contains("A transcribed synthetic label"));
            assertEquals(store.artifactRevision(input),store.artifactRevision(store.read(id,source,input.text()).orElseThrow()));

            store.savePendingScan(id,source,report);
            var selectedReviews = new FileStorageService.SelectedConfirmations("candidate",origin,revision,
                    List.of(codeRef,textRef,headingRef),"synthetic-job",false);
            var accepted = files.confirmSelected(id,selectedReviews,(target,required) ->
                    new DocumentBlockRecognitionJobs.Item(1,target.block().blockId(),target.block().equals(codeRef) ? candidate : label,null));
            assertEquals(2,accepted.confirmed());
            assertEquals(2,accepted.recognized());
            assertEquals(List.of(headingRef.blockId()),accepted.skipped().stream().map(FileStorageService.ConfirmationSkip::blockId).toList());
            var acceptedReport = store.readPendingScan(id,source).orElseThrow();
            var acceptedBlocks = acceptedReport.pages().getFirst().blocks();
            assertEquals(first.src(),acceptedBlocks.get(1).src());
            assertEquals(second.src(),acceptedBlocks.get(3).src());
            var acceptedCode = acceptedBlocks.get(2);
            assertEquals(DocumentMarkdownWriter.fenced(observed,"c"),acceptedCode.markdown());
            assertEquals(first.src(),acceptedCode.src());
            assertEquals("Old reading",acceptedCode.rawText());
            assertTrue(DocumentBlockReview.hasLocalScanDecision(acceptedCode));
            assertEquals(second.src(),acceptedBlocks.get(4).src());
            assertTrue(acceptedReport.text().contains(label.content()));
            assertEquals(0,DocumentMediaProcessor.localScanProgress(acceptedReport).needsReview());
            assertEquals(store.artifactRevision(input),store.artifactRevision(store.read(id,source,input.text()).orElseThrow()));
            store.save(id,source,acceptedReport);
            info.setTextContent(acceptedReport.text());
            var completed = json.valueToTree(files.extractionForReview(id)).path("localScanProgress");
            assertEquals(2, completed.path("regions").asInt(-1));
            assertEquals(2, completed.path("completed").asInt(-1));
            assertEquals(0, completed.path("unattempted").asInt(-1));

            // Same filenames or a matching asset elsewhere in the version cannot authorize unrelated pixels.
            for (var invalid : List.of(List.of(first,first,code), List.of(second,code), List.of(first,reviewMarker(first,"code",second.src())))) {
                var broken=withReviewBlocks(input,invalid);
                store.savePendingScan(id,source,broken);
                var bad=new FileStorageService.BlockRecognitionRequest("candidate",origin,store.artifactRevision(broken),1,code.id(),"ocr");
                assertEquals(1,files.planSelectedBlockRecognition(id,"candidate",origin,store.artifactRevision(broken),Set.of(codeRef)).skipped());
                assertThrows(IllegalStateException.class,()->files.recognizeSingleExtractionBlock(id,bad));
            }
            // A version may change while the image provider works outside the file lock.
            store.savePendingScan(id,source,report);
            doAnswer(call->{
                store.savePendingScan(id,source,saved);
                return new DocumentOcrClient.Result("local","1",3,2,List.of(
                        new DocumentOcrClient.Block("a","para","Late response",new double[]{0,0,3,2},.95,3)),List.of());
            }).when(ocr).recognize(any(byte[].class),any());
            assertThrows(FileStorageService.BlockRecognitionRevisionChanged.class,()->files.recognizeSingleExtractionBlock(id,
                    new FileStorageService.BlockRecognitionRequest("candidate",origin,revision,1,text.id(),"ocr")));
            store.savePendingScan(id,source,report);
            Files.write(temp.resolve("uploads/.derived/42").resolve(first.src()),right);
            assertThrows(IllegalStateException.class,()->files.recognizeSingleExtractionBlock(id,request));
            verify(ocr,times(1)).recognize(eq(route),any(),any(),eq(true));
            verify(ocr,times(2)).recognize(any(byte[].class),any());
            verifyNoInteractions(deepSeek,vision);
        } finally {
            media.close();
            System.setProperty("user.dir",previous);
        }
    }

    private static Block reviewMarker(Block parent,String type) { return reviewMarker(parent,type,parent.src()); }
    private static Block reviewMarker(Block parent,String type,String src) {
        boolean code="code".equals(type);
        return new Block(parent.id()+"-local-scan",type,"Old reading","Old reading",1,null,0,0,.66,
                "local_scan_review",false,-1,-1,0,src,null,null,"；结果：needs_review；尝试次数：1",
                code?DocumentMarkdownWriter.fenced("Old reading","c"):null,-1,-1,
                new Presentation(null,code?"block":"annotation",null,null,null,"local-scan:"+EpubImageOcr.PROFILE+":"+src));
    }
    private static Extraction withReviewBlocks(Extraction input,List<Block> blocks) {
        return DocumentMarkdownWriter.render(new Extraction("ok","",0,null,input.sourceSha256(),DocumentIngestionService.STRUCTURED_PIPELINE_VERSION,
                List.of(new Page(1,0,0,"chapter","text",blocks)),input.report()));
    }

    @Test
    void codeReadingUsesObservedAlternativesAndLocalEndpoints() {
        var standard = new EpubImageOcr.Transcript("int main() {\nprQ(X);\nreturn 0;\n}",.7,"c",0,1);
        var basic = new EpubImageOcr.Transcript("int main() {\n    printf(\"%d\", val);\n    return  0;\n}",.91,"c",0,1);
        var layout = new EpubImageOcr.Transcript("int main() {\nprintf(\"%d\"， val);\nreturn O;\n}",.95,"c",0,1);
        assertEquals("int main() {\n    printf(\"%d\", val);\n    return 0;\n}",EpubCodeImage.combine(standard,basic,layout).text());
        var route = new OcrModelRouting.Endpoint(java.net.URI.create("https://outside.example.test/"),"","","");
        assertFalse(route.isLocalSidecar("document-ocr"));
        assertNull(EpubImageOcr.classify(List.of(new EpubImageOcr.Piece("Power and data connections",.96,"para",""))).language());
        assertEquals("c",EpubImageOcr.classify(List.of(new EpubImageOcr.Piece("#include <stdint.h>\nint main(void) {\nreturn number++;\n}",.68,"para",""))).language());
    }

    @Test
    void sparseBasicOcrGetsOneAlternatePassBeforeAnImageIsMarkedEmpty() {
        var ocr=mock(DocumentOcrClient.class);
        var route=new OcrModelRouting.Endpoint(java.net.URI.create("http://127.0.0.1:8083/"),"","","");
        when(ocr.localTarget()).thenReturn(route);
        when(ocr.recognize(eq(route),any(),any(),eq(false))).thenReturn(
                new DocumentOcrClient.Result("test","1",5,3,List.of(),List.of()));
        when(ocr.recognize(eq(route),any(),any(),eq(true))).thenReturn(
                new DocumentOcrClient.Result("test","1",5,3,List.of(
                        new DocumentOcrClient.Block("n","para","int main() { return 0; }",new double[]{0,0,5,3},.99,5)),List.of()));
        var sparse=EpubImageOcr.configured(ocr,null).recognize(new byte[]{0},java.time.Duration.ofSeconds(3));
        assertEquals("c",sparse.language());
        assertEquals(1,sparse.accepted());
        assertEquals(0,sparse.rejected());
    }

    @Test
    void unsafeChapterAndOutOfArchiveReferencesAreIgnored() throws Exception {
        Path book = archive("""
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <manifest>
                    <item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml"/>
                    <item id="outside" href="../../outside.xhtml" media-type="application/xhtml+xml"/>
                  </manifest><spine><itemref idref="chapter"/><itemref idref="outside"/></spine>
                </package>
                """, Map.of("OPS/chapter.xhtml", bytes("""
                <!DOCTYPE html []>
                <html xmlns="http://www.w3.org/1999/xhtml"><body><p>DO_NOT_INGEST</p></body></html>
                """), "outside.xhtml", bytes("<html><body>OUTSIDE</body></html>")));
        var report = DocumentFormatAdapter.extract(book, "epub");
        assertFalse(report.text().contains("DO_NOT_INGEST"));
        assertFalse(report.text().contains("OUTSIDE"));
        assertTrue(report.report().partial());
        assertTrue(report.report().warnings().stream().anyMatch(message -> message.contains("无法读取")));
        assertThrows(IOException.class, () -> EpubDocumentReader.image(book, "epub:Li4vZXhhbXBsZS5wbmc"));
    }

    private Path archive(String packageXml, Map<String, byte[]> content) throws IOException {
        var files = new LinkedHashMap<String, byte[]>();
        files.put("mimetype", bytes("application/epub+zip"));
        files.put("META-INF/container.xml", bytes("""
                <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles>
                  <rootfile full-path="OPS/package.opf" media-type="application/oebps-package+xml"/>
                </rootfiles></container>
                """));
        files.put("OPS/package.opf", bytes(packageXml));
        files.putAll(content);
        Path target = Files.createTempFile(temp, "synthetic-book-", ".epub");
        try (var archive = new ZipOutputStream(Files.newOutputStream(target))) {
            for (var file : files.entrySet()) {
                archive.putNextEntry(new ZipEntry(file.getKey()));
                archive.write(file.getValue());
                archive.closeEntry();
            }
        }
        return target;
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static byte[] pixel() throws IOException {
        return pixel(2);
    }
    private static byte[] pixel(int width) throws IOException {
        var output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, 2, BufferedImage.TYPE_INT_RGB), "png", output);
        return output.toByteArray();
    }
}
