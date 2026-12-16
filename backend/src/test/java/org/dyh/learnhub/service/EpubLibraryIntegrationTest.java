package org.dyh.learnhub.service;

import org.dyh.learnhub.controller.DocumentExtractionController;
import org.dyh.learnhub.controller.FileController;
import org.dyh.learnhub.entity.FileInfo;
import org.dyh.learnhub.mapper.FileInfoMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class EpubLibraryIntegrationTest {
    @TempDir Path temp;

    @Test
    void uploadedEpubKeepsItsOriginalAndPublishesMarkdownAfterManualCleaning() throws Exception {
        var mapper = mock(FileInfoMapper.class);
        var saved = new AtomicReference<FileInfo>();
        when(mapper.insert(any(FileInfo.class))).thenAnswer(call -> {
            FileInfo row = call.getArgument(0);
            row.setId(77L);
            saved.set(row);
            return 1;
        });
        when(mapper.selectById(77L)).thenAnswer(call -> saved.get());
        when(mapper.downloadNames(77L)).thenAnswer(call -> saved.get());
        var texts = new DocumentTextService();
        var events = mock(ApplicationEventPublisher.class);
        var storage = new FileStorageService(mapper, null, texts, null, null, null,
                events, mock(LearningActivityService.class), null, mock(FolderService.class));
        var ocr = mock(DocumentOcrClient.class);
        var vision = mock(DocumentVisionClient.class);
        var media = spy(new DocumentMediaProcessor(null, ocr, vision));
        doReturn(true).when(media).epubImageOcrConfigured();
        storage.setMediaProcessor(media);
        var mvc = MockMvcBuilders.standaloneSetup(new FileController(storage, null, new DocumentPreviewService(storage)),
                new DocumentExtractionController(storage, ocr, vision, null, null, null, null)).build();
        byte[] original = book();
        var upload = new MockMultipartFile("file", "合成电子书.EPUB", "application/epub+zip", original);

        String originalDir = System.getProperty("user.dir");
        try {
            System.setProperty("user.dir", temp.toString());
            mvc.perform(multipart("/api/files/upload").file(upload)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.ext").value("epub"))
                    .andExpect(jsonPath("$.data.textStatus").value("not_processed"));
            assertNull(saved.get().getTextContent());
            assertEquals("not_processed", storage.markdownOf(77L).get("status"));
            verify(events, never()).publishEvent(any(FileStorageService.EpubIllustrationsImported.class));
            mvc.perform(get("/api/files/77/original-preview")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.html").value(containsString("供检索的合成正文")));
            assertEquals("not_processed", saved.get().getTextStatus());

            var cleaned = storage.extractInBackground(77L, false, false, ignored -> { }, false, FileStorageService.CleaningMethod.OCR);
            assertEquals("ok", cleaned.get("textStatus"));
            assertTrue(saved.get().getTextContent().contains("供检索的合成正文"));
            var artifact = storage.markdownOf(77L);
            assertEquals("published", artifact.get("selectedVersion"));
            String markdown = (String) artifact.get("markdown");
            assertTrue(markdown.contains("合成章节"));
            var asset = Pattern.compile("assets/([a-f0-9]{64})\\.png").matcher(markdown);
            assertTrue(asset.find(), markdown);
            var png = mvc.perform(get("/api/files/77/extracted-assets/{hash}.png", asset.group(1))
                            .param("sourceRevision", String.valueOf(artifact.get("sourceSha256"))))
                    .andExpect(status().isOk()).andExpect(content().contentType("image/png"))
                    .andReturn().getResponse().getContentAsByteArray();
            assertEquals(2, ImageIO.read(new ByteArrayInputStream(png)).getWidth());
            assertFalse(texts.supportsPageExtraction("epub"));
            assertFalse(DocumentIngestionService.supportsDeepSeekOcr("epub"));
            mvc.perform(get("/api/files/77/original-preview")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.format").value("epub"))
                    .andExpect(jsonPath("$.data.chapters[0].page").value(1))
                    .andExpect(jsonPath("$.data.chapters[0].title").value("合成章节"))
                    .andExpect(jsonPath("$.data.chapters[0].anchor").value("epub-chapter-1"))
                    .andExpect(jsonPath("$.data.html").value(containsString("供检索的合成正文")))
                    .andExpect(jsonPath("$.data.html").value(containsString("data:image/png;base64,")));
            String token = java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString("OPS/images/example.png".getBytes(StandardCharsets.UTF_8));
            mvc.perform(get("/api/files/77/original-preview").param("chapter", "1").param("outline", "false"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.page").value(1))
                    .andExpect(jsonPath("$.data.title").value("合成章节")).andExpect(jsonPath("$.data.chapters").doesNotExist())
                    .andExpect(jsonPath("$.data.html").value(containsString("src=\"epub:" + token + "\"")));
            var lazyImage = mvc.perform(get("/api/files/77/original-preview/image/{token}", token))
                    .andExpect(status().isOk()).andExpect(content().contentType("image/png"))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                    .andExpect(header().string("Cache-Control", containsString("private")))
                    .andReturn().getResponse().getContentAsByteArray();
            assertEquals(2, ImageIO.read(new ByteArrayInputStream(lazyImage)).getWidth());
            for (String name : new String[]{"../outside.png", "OPS/chapter.xhtml", "OPS/missing.png"}) {
                String invalid = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(name.getBytes(StandardCharsets.UTF_8));
                mvc.perform(get("/api/files/77/original-preview/image/{token}", invalid)).andExpect(status().isNotFound());
            }
            mvc.perform(get("/api/files/77/raw")).andExpect(status().isOk())
                    .andExpect(content().contentType("application/epub+zip")).andExpect(content().bytes(original))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"));
            mvc.perform(get("/api/files/77/download")).andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, containsString("attachment")))
                    .andExpect(content().bytes(original));
            verifyNoInteractions(ocr, vision);
        } finally {
            media.close();
            System.setProperty("user.dir", originalDir);
        }
    }

    private static byte[] book() throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            byte[] mime = "application/epub+zip".getBytes(StandardCharsets.US_ASCII);
            var format = new ZipEntry("mimetype");
            var checksum = new CRC32();
            checksum.update(mime);
            format.setMethod(ZipEntry.STORED);
            format.setSize(mime.length);
            format.setCompressedSize(mime.length);
            format.setCrc(checksum.getValue());
            zip.putNextEntry(format);
            zip.write(mime);
            zip.closeEntry();
            entry(zip, "META-INF/container.xml", """
                    <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
                      <rootfiles><rootfile full-path="OPS/book.opf" media-type="application/oebps-package+xml"/></rootfiles>
                    </container>
                    """);
            entry(zip, "OPS/book.opf", """
                    <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="book-id">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:identifier id="book-id">urn:test:synthetic-book</dc:identifier>
                        <dc:title>合成电子书</dc:title><dc:language>zh-CN</dc:language>
                        <meta property="dcterms:modified">2026-01-01T00:00:00Z</meta>
                      </metadata>
                      <manifest>
                        <item id="ch" href="chapter.xhtml" media-type="application/xhtml+xml"/>
                        <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
                        <item id="illustration" href="images/example.png" media-type="image/png"/>
                      </manifest>
                      <spine><itemref idref="ch"/></spine>
                    </package>
                    """);
            entry(zip, "OPS/chapter.xhtml", """
                    <html xmlns="http://www.w3.org/1999/xhtml"><head><title>合成章节</title></head>
                    <body><h1>合成章节</h1><p>供检索的合成正文。</p>
                    <img src="images/example.png" alt="合成插图"/></body></html>
                    """);
            entry(zip, "OPS/nav.xhtml", """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                    <head><title>目录</title></head><body><nav epub:type="toc"><h1>目录</h1>
                    <ol><li><a href="chapter.xhtml">合成章节</a></li></ol></nav></body></html>
                    """);
            zip.putNextEntry(new ZipEntry("OPS/images/example.png"));
            ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", zip);
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static void entry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
