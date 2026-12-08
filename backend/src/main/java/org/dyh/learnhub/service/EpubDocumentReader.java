package org.dyh.learnhub.service;

import org.springframework.web.util.HtmlUtils;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Read EPUB content in spine order without unpacking files or resolving external resources. */
final class EpubDocumentReader {
    private static final int MAX_METADATA = 2 * 1024 * 1024;
    private static final int MAX_CHAPTER = 8 * 1024 * 1024;
    private static final long MAX_EXPANDED_CHAPTERS = 64L * 1024 * 1024;
    private static final long MAX_PREVIEW_IMAGES = 12L * 1024 * 1024;
    private static final int MAX_PREVIEW_HTML = 24 * 1024 * 1024;
    private static final int MAX_PREVIEW_IMAGE = 2 * 1024 * 1024;
    private static final int MAX_ENTRIES = 8192;
    private static final int MAX_DEPTH = 120;
    private static final String CONTAINER = "META-INF/container.xml";
    private static final String CONTENT_TYPE = "application/epub+zip";
    private static final String MISSING_CHAPTER = "无法读取本节原文，文件可能损坏或受加密保护。";
    private static final Set<String> TEXT_TYPES = Set.of("application/xhtml+xml", "text/html", "image/svg+xml");
    private static final Set<String> RASTER_TYPES = Set.of("image/png", "image/jpeg", "image/gif", "image/bmp", "image/webp");
    private static final Set<String> DROP = Set.of("head", "script", "style", "noscript", "iframe", "object", "embed",
            "form", "button", "input", "video", "audio", "canvas", "template", "foreignobject");
    private static final Set<String> HTML = Set.of("p", "div", "h1", "h2", "h3", "h4", "h5", "h6",
            "strong", "b", "em", "i", "s", "u", "sub", "sup", "pre", "code", "blockquote", "ul", "ol",
            "li", "dl", "dt", "dd", "table", "thead", "tbody", "tfoot", "tr", "td", "th", "caption", "span", "ruby", "rt", "rp");
    private static final Set<String> FLOW = Set.of("body", "div", "section", "article", "main", "aside", "header",
            "footer", "figure", "blockquote", "dl", "svg", "g", "nav");
    private static final Pattern HEADING = Pattern.compile("h[1-6]");
    private static final Pattern CODE_LANGUAGE = Pattern.compile("(?:^|\\s)(?:language|lang)-([a-zA-Z0-9_+-]+)(?:\\s|$)");
    // EPUB 2 XHTML and NCX often declare public doctypes. Drop only simple named declarations
    // and use the local HTML entity map; the XML parser denies all DTDs.
    private static final Pattern XHTML_DOCTYPE = Pattern.compile(
            "(?is)\\A(\\s*(?:<\\?xml\\s+.*?\\?>\\s*)?(?:<!--.*?-->\\s*)*)"
            + "<!DOCTYPE\\s+(?:html|ncx)(?:\\s+(?:PUBLIC\\s+(?:\"[^\"]*\"|'[^']*')\\s+(?:\"[^\"]*\"|'[^']*')"
            + "|SYSTEM\\s+(?:\"[^\"]*\"|'[^']*')))?\\s*>");
    private static final Pattern XHTML_ENTITY = Pattern.compile("(?s)<!\\[CDATA\\[.*?]]>|&([a-zA-Z][a-zA-Z0-9]{0,31});");
    private static final Set<String> XML_ENTITIES = Set.of("lt", "gt", "amp", "quot", "apos");

    private EpubDocumentReader() { }

    static DocumentIngestionService.Extraction extract(Path path) throws IOException {
        try (var zip = new ZipFile(path.toFile())) {
            var book = new Book(zip, false);
            List<DocumentIngestionService.Page> pages = new ArrayList<>();
            for (Chapter chapter : book.chapters) {
                Element content = book.content(chapter);
                String title = book.title(chapter, content);
                List<DocumentIngestionService.Block> blocks = new ArrayList<>();
                if (content != null) blocks(book, chapter, content, blocks, 0);
                String method = content != null && blocks.stream().noneMatch(DocumentIngestionService.Block::indexed) ? "blank" : "text";
                pages.add(new DocumentIngestionService.Page(chapter.page(), 0, 0, "chapter", method, List.copyOf(blocks), title));
            }
            return DocumentFormatAdapter.wrap(path, pages, List.copyOf(book.warnings), false);
        } catch (java.util.zip.ZipException invalid) {
            throw new IOException("无法打开 EPUB 文件，原件已保留", invalid);
        }
    }

    static Map<String, Object> preview(Path path) throws IOException {
        return preview(path, null, true);
    }

    static Map<String, Object> preview(Path path, Integer page, boolean outline) throws IOException {
        return preview(path, page, outline, false);
    }

    static Map<String, Object> preview(Path path, Integer page, boolean outline, boolean imageAnchors) throws IOException {
        checkSourceSize(path);
        try (var zip = new ZipFile(path.toFile())) {
            var book = new Book(zip, page != null);
            StringBuilder html = new StringBuilder();
            if (page != null) {
                if (outline && page > book.chapters.size()) page = 1; // A saved reading position may be stale.
                if (page < 1 || page > book.chapters.size()) throw new IllegalArgumentException("EPUB 章节不存在");
                Chapter current = book.chapters.get(page - 1);
                if (imageAnchors) book.imageBlockIds = new java.util.IdentityHashMap<>();
                String title = renderChapter(book, current, html);
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("format", "epub");
                result.put("page", page);
                result.put("title", title);
                result.put("html", html.toString());
                if (imageAnchors) result.put("imageAnchors", true);
                result.put("warnings", List.copyOf(book.warnings));
                if (outline) result.put("chapters", book.chapters.stream()
                        .map(ch -> ch.outline(ch == current ? title : book.title(ch, null))).toList());
                return result;
            }
            List<Map<String, Object>> chapters = new ArrayList<>();
            for (Chapter chapter : book.chapters) {
                chapters.add(chapter.outline(renderChapter(book, chapter, html)));
            }
            return Map.of("format", "epub", "source", "", "html", html.toString(),
                    "chapters", List.copyOf(chapters), "warnings", List.copyOf(book.warnings));
        } catch (java.util.zip.ZipException invalid) {
            throw new IOException("无法打开 EPUB 文件，请检查文件是否完整", invalid);
        }
    }

    private static String renderChapter(Book book, Chapter chapter, StringBuilder html) throws IOException {
        Element content = book.content(chapter);
        String title = book.title(chapter, content);
        html.append("<div id=\"").append(chapter.anchor()).append("\">");
        if (content == null) html.append("<p>").append(MISSING_CHAPTER).append("</p>");
        else {
            // Replay this chapter's extraction order on the same DOM. A repeated raster can have several block IDs.
            if (book.imageBlockIds != null) blocks(book, chapter, content, new ArrayList<>(), 0);
            if (RASTER_TYPES.contains(chapter.resource().mediaType()))
                originalImage(book, chapter.resource(), content, title, html);
            else original(book, chapter, content, html, 0);
        }
        html.append("</div>\n");
        return title;
    }

    private static void checkSourceSize(Path path) throws IOException {
        if (Files.size(path) > DocumentFormatAdapter.MAX_STRUCTURED_SOURCE_BYTES)
            throw new IOException("EPUB 原件超过转换上限，请下载原件阅读");
    }

    /** Resolve a parser-generated reference to a bounded raster from the same archive. */
    static byte[] image(Path path, String reference) throws IOException {
        if (reference == null || !reference.matches("epub:[A-Za-z0-9_-]{1,4096}"))
            throw new IOException("EPUB 图片引用无效");
        final String entry;
        try {
            entry = new String(Base64.getUrlDecoder().decode(reference.substring(5)), StandardCharsets.UTF_8);
            if (!safeEntryName(entry)) throw new IOException("EPUB 图片引用越界");
        } catch (IllegalArgumentException invalid) {
            throw new IOException("EPUB 图片引用无效", invalid);
        }
        checkSourceSize(path);
        try (var zip = new ZipFile(path.toFile())) {
            if (zip.size() > MAX_ENTRIES) throw new IOException("EPUB 内部对象过多");
            return DocumentMediaAssets.embeddedRasterPng(read(zip, entry, DocumentMediaAssets.MAX_BYTES));
        }
    }

    private record Resource(String path, String mediaType, String fallback, boolean navigation) {
        String imageReference() {
            return "epub:" + Base64.getUrlEncoder().withoutPadding().encodeToString(path.getBytes(StandardCharsets.UTF_8));
        }
    }
    private record Chapter(int page, Resource resource) {
        String anchor() { return "epub-chapter-" + page; }
        Map<String, Object> outline(String title) { return Map.of("page", page, "title", title, "anchor", anchor()); }
    }
    private static final class Book {
        final ZipFile zip;
        final boolean linkImages;
        final Map<String, Resource> byPath = new HashMap<>();
        final Map<String, Chapter> byChapterPath = new HashMap<>();
        final Map<String, String> chapterTitles = new HashMap<>();
        final Map<String, byte[]> previewImages = new HashMap<>();
        Map<Element, String> imageBlockIds;
        final List<Chapter> chapters = new ArrayList<>();
        final Set<String> warnings = new LinkedHashSet<>();
        long chapterBytes;
        long previewImageBytes;
        long previewImageInputBytes;

        Book(ZipFile zip, boolean linkImages) throws IOException {
            this.zip = zip;
            this.linkImages = linkImages;
            if (zip.size() > MAX_ENTRIES) throw new IOException("EPUB 内部对象过多，原件已保留");
            if (zip.getEntry("mimetype") != null && !CONTENT_TYPE.equals(
                    new String(read(zip, "mimetype", 128), StandardCharsets.US_ASCII).strip()))
                throw new IOException("文件没有有效的 EPUB 媒体类型");
            Element container = metadata(read(zip, CONTAINER, MAX_METADATA));
            Element rootfile = children(child(container, "rootfiles"), "rootfile").stream().findFirst().orElse(null);
            String opf = rootfile == null ? "" : rootfile.getAttribute("full-path");
            if (!safeEntryName(opf) || zip.getEntry(opf) == null) opf = localLink("", opf);
            if (!safeEntryName(opf)) throw new IOException("EPUB 缺少有效的书籍目录");
            Element manifest = metadata(read(zip, opf, MAX_METADATA));
            if (!"package".equals(tag(manifest))) throw new IOException("EPUB 书籍目录格式无效");
            Map<String, Resource> byId = new HashMap<>();
            for (Element item : children(child(manifest, "manifest"), "item")) {
                String link = localLink(opf, item.getAttribute("href"));
                String id = item.getAttribute("id");
                if (link == null || id.isBlank()) continue;
                String mediaType = item.getAttribute("media-type").toLowerCase(Locale.ROOT);
                var resource = new Resource(link, mediaType, item.getAttribute("fallback"),
                        List.of(item.getAttribute("properties").split("\\s+")).contains("nav"));
                if (byId.putIfAbsent(id, resource) != null)
                    throw new IOException("EPUB 书籍目录有重复资源标识");
                byPath.putIfAbsent(resource.path(), resource);
            }
            Element spine = child(manifest, "spine");
            for (Element item : children(spine, "itemref")) {
                Resource resource = byId.get(item.getAttribute("idref"));
                Set<Resource> visited = new LinkedHashSet<>();
                while (resource != null && !readable(resource) && visited.add(resource)) resource = byId.get(resource.fallback());
                if (resource == null || !readable(resource)) {
                    warnings.add("有 EPUB 书节使用不支持的内容格式，原件已保留。");
                    continue;
                }
                var chapter = new Chapter(chapters.size() + 1, resource);
                chapters.add(chapter);
                byChapterPath.putIfAbsent(resource.path(), chapter);
            }
            if (chapters.isEmpty()) throw new IOException("EPUB 没有可阅读的书节，文件可能损坏或受加密保护");
            Resource navigation = byId.values().stream().filter(Resource::navigation).findFirst().orElse(null);
            Resource ncx = spine == null ? null : byId.get(spine.getAttribute("toc"));
            if (navigation != null) readNavigation(navigation);
            else if (ncx != null) readNavigation(ncx);
        }

        Element content(Chapter chapter) {
            Resource resource = chapter.resource();
            if (RASTER_TYPES.contains(resource.mediaType())) {
                try { return metadata("<img/>".getBytes(StandardCharsets.UTF_8)); }
                catch (IOException impossible) { throw new IllegalStateException(impossible); }
            }
            try {
                int remaining = (int) Math.min(MAX_CHAPTER, MAX_EXPANDED_CHAPTERS - chapterBytes);
                byte[] bytes = read(zip, resource.path(), remaining);
                chapterBytes += bytes.length;
                Element tree = contentXml(bytes);
                if ("svg".equals(tag(tree))) return tree;
                Element body = child(tree, "body");
                if (body == null) throw new IOException("EPUB 书节缺少正文");
                return body;
            } catch (IOException invalid) {
                warnings.add("第 " + chapter.page() + " 节无法读取，可能损坏、加密或超出安全读取范围。");
                return null;
            }
        }

        String title(Chapter chapter, Element content) {
            String label = chapterTitles.get(chapter.resource().path());
            if (label == null && content != null) {
                for (Element candidate : descendants(content, "h1", "h2", "h3", "h4", "h5", "h6")) {
                    label = visibleText(candidate);
                    if (!label.isBlank()) break;
                }
            }
            if ((label == null || label.isBlank()) && content != null && content.getParentNode() instanceof Element html) {
                Element title = child(child(html, "head"), "title");
                if (title != null) label = visibleText(title);
            }
            return label == null || label.isBlank() ? "第 " + chapter.page() + " 节" : label;
        }

        private void readNavigation(Resource resource) {
            try {
                byte[] bytes = read(zip, resource.path(), MAX_METADATA);
                if ("application/x-dtbncx+xml".equals(resource.mediaType())) {
                    for (Element point : descendants(contentXml(bytes), "navpoint")) {
                        Element content = child(point, "content"), label = child(child(point, "navlabel"), "text");
                        if (content != null && label != null) recordTitle(resource.path(), content.getAttribute("src"), label);
                    }
                } else {
                    for (Element nav : descendants(contentXml(bytes), "nav")) {
                        String type = nav.getAttributeNS("http://www.idpf.org/2007/ops", "type");
                        if (!List.of(type.split("\\s+")).contains("toc")) continue;
                        for (Element link : descendants(nav, "a")) recordTitle(resource.path(), link.getAttribute("href"), link);
                    }
                }
            } catch (IOException ignored) {
                // Navigation metadata is optional; content headings are a fallback.
            }
        }

        private void recordTitle(String source, String href, Element element) {
            String link = localLink(source, href);
            String label = visibleText(element);
            if (link != null && !label.isBlank()) chapterTitles.putIfAbsent(link, label);
        }

        Resource raster(Chapter chapter, Element element) {
            String src = "image".equals(tag(element)) ? element.getAttribute("href") : element.getAttribute("src");
            if (src.isBlank() && "image".equals(tag(element))) src = element.getAttributeNS("http://www.w3.org/1999/xlink", "href");
            if (src.isBlank() && RASTER_TYPES.contains(chapter.resource().mediaType())) return chapter.resource();
            String link = localLink(chapter.resource().path(), src);
            Resource raster = link == null ? null : byPath.get(link);
            return raster != null && RASTER_TYPES.contains(raster.mediaType()) ? raster : null;
        }
    }

    private static boolean readable(Resource resource) {
        return TEXT_TYPES.contains(resource.mediaType()) || RASTER_TYPES.contains(resource.mediaType());
    }

    private static void original(Book book, Chapter chapter, Node node, StringBuilder html, int depth) throws IOException {
        if (html.length() > MAX_PREVIEW_HTML) throw new IOException("EPUB 原文预览内容过多，请下载原件阅读");
        if (depth > MAX_DEPTH) throw new IOException("EPUB 书节的排版结构嵌套过深");
        if (!(node instanceof Element element)) {
            if (node.getNodeType() == Node.TEXT_NODE || node.getNodeType() == Node.CDATA_SECTION_NODE)
                html.append(escape(node.getNodeValue()));
            return;
        }
        String tag = tag(element);
        if (omitted(element, tag)) return;
        if (isImage(tag)) {
            originalImage(book, book.raster(chapter, element), element, imageAlt(element), html);
            return;
        }
        if ("br".equals(tag) || "hr".equals(tag)) { html.append('<').append(tag).append('>'); return; }
        String href = "a".equals(tag) ? link(book, chapter, element.getAttribute("href"), false) : "";
        String renderedTag = HTML.contains(tag) || !href.isEmpty() ? tag : FLOW.contains(tag) && !Set.of("body", "svg", "g").contains(tag) ? "div" : "";
        if (!renderedTag.isEmpty()) {
            html.append('<').append(renderedTag);
            if (!href.isEmpty()) html.append(" href=\"").append(escape(href)).append('"');
            appendCellSpans(element, tag, html);
            html.append('>');
        }
        for (Node next = node.getFirstChild(); next != null; next = next.getNextSibling()) original(book, chapter, next, html, depth + 1);
        if (!renderedTag.isEmpty()) html.append("</").append(renderedTag).append('>');
    }

    private static void originalImage(Book book, Resource resource, Element element, String alt, StringBuilder html) {
        try {
            if (resource == null) throw new IOException("图片没有本地内嵌资源");
            if (book.linkImages) {
                html.append("<img alt=\"").append(escape(alt)).append("\" src=\"").append(resource.imageReference()).append('"');
                String id = book.imageBlockIds == null ? null : book.imageBlockIds.get(element);
                if (id != null) html.append(" id=\"epub-image-").append(id).append('"');
                html.append('>');
                return;
            }
            if (book.previewImageBytes >= MAX_PREVIEW_IMAGES) throw new IOException("原文图片已达到预览范围");
            byte[] png = book.previewImages.get(resource.path());
            if (!book.previewImages.containsKey(resource.path())) {
                // Remember failed resources too, so an unreadable image never causes repeated decoding.
                book.previewImages.put(resource.path(), null);
                int remaining = (int) Math.min(DocumentMediaAssets.MAX_BYTES, MAX_EXPANDED_CHAPTERS - book.previewImageInputBytes);
                byte[] stored = read(book.zip, resource.path(), remaining);
                book.previewImageInputBytes += stored.length;
                png = DocumentMediaAssets.embeddedRasterPng(stored);
                if (png.length <= MAX_PREVIEW_IMAGE && png.length <= MAX_PREVIEW_IMAGES - book.previewImageBytes)
                    book.previewImages.put(resource.path(), png);
            }
            if (png == null || png.length > MAX_PREVIEW_IMAGE || png.length > MAX_PREVIEW_IMAGES - book.previewImageBytes)
                throw new IOException("原文图片无法解码或已达到预览范围");
            book.previewImageBytes += png.length;
            html.append("<img alt=\"").append(escape(alt)).append("\" src=\"data:image/png;base64,")
                    .append(Base64.getEncoder().encodeToString(png)).append("\">");
        } catch (IOException invalid) {
            book.warnings.add("部分插图无法安全预览，请参考下载的 EPUB 原件。");
            if (!alt.isBlank()) html.append("<span>").append(escape(alt)).append("</span>");
        }
    }

    private static void blocks(Book book, Chapter chapter, Node node, List<DocumentIngestionService.Block> out, int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("EPUB 书节的排版结构嵌套过深");
        if (!(node instanceof Element element)) {
            if (node.getNodeType() == Node.TEXT_NODE || node.getNodeType() == Node.CDATA_SECTION_NODE)
                add(out, chapter.page(), "paragraph", plain(node.getNodeValue()), 0, null, true, null);
            return;
        }
        String tag = tag(element);
        if (omitted(element, tag)) return;
        if (isImage(tag)) { imageBlock(book, chapter, element, out); return; }
        if ("pre".equals(tag)) {
            String code = textContent(element).replace("\r\n", "\n").replace('\r', '\n');
            Element codeElement = child(element, "code");
            Matcher language = CODE_LANGUAGE.matcher((codeElement == null ? "" : codeElement.getAttribute("class")) + " "
                    + element.getAttribute("class"));
            add(out, chapter.page(), "code", code, 0, DocumentMarkdownWriter.fenced(code, language.find() ? language.group(1) : ""), true, null);
        } else if (HEADING.matcher(tag).matches()) {
            add(out, chapter.page(), "heading", visibleText(element), tag.charAt(1) - '0', null, true, null);
        } else if ("table".equals(tag)) {
            List<List<String>> rows = descendants(element, "tr").stream()
                    .map(row -> children(row, "td", "th").stream().map(EpubDocumentReader::visibleText).toList())
                    .filter(row -> !row.isEmpty()).toList();
            if (!rows.isEmpty()) add(out, chapter.page(), "table", visibleText(element), 0,
                    WordLayoutExtractor.markdownTable(rows), true, null);
            for (Element image : descendants(element, "img", "image")) imageBlock(book, chapter, image, out);
        } else if ("ul".equals(tag) || "ol".equals(tag)) {
            int number = 0;
            for (Element item : children(element, "li")) {
                String bullet = "ol".equals(tag) ? ++number + ". " : "- ";
                flow(book, chapter, item, out, depth, "list_item", bullet);
            }
        } else {
            flow(book, chapter, element, out, depth, "paragraph", "");
        }
    }

    private static void flow(Book book, Chapter chapter, Element element, List<DocumentIngestionService.Block> out,
                             int depth, String type, String prefix) throws IOException {
        List<Node> inline = new ArrayList<>();
        for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element next && (FLOW.contains(tag(next)) || HEADING.matcher(tag(next)).matches()
                    || Set.of("p", "pre", "table", "ul", "ol", "figcaption", "dt", "dd").contains(tag(next))
                    || isImage(tag(next)))) {
                flush(book, chapter, inline, out, depth, type, prefix);
                blocks(book, chapter, node, out, depth + 1);
            } else inline.add(node);
        }
        flush(book, chapter, inline, out, depth, type, prefix);
    }

    private static void flush(Book book, Chapter chapter, List<Node> nodes, List<DocumentIngestionService.Block> out,
                              int depth, String type, String prefix) throws IOException {
        if (nodes.isEmpty()) return;
        StringBuilder markdown = new StringBuilder();
        for (Node node : nodes) markdown.append(inline(book, chapter, node, depth + 1));
        String rendered = markdown.toString().strip();
        if (!rendered.isBlank()) {
            String text = DocumentMarkdownWriter.projectForIndex(rendered);
            add(out, chapter.page(), type, text, 0, prefix + rendered, true, null);
        }
        for (Node node : nodes) if (node instanceof Element element)
            for (Element image : descendants(element, "img", "image")) imageBlock(book, chapter, image, out);
        nodes.clear();
    }

    private static String inline(Book book, Chapter chapter, Node node, int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("EPUB 书节的排版结构嵌套过深");
        if (!(node instanceof Element element))
            return node.getNodeType() == Node.TEXT_NODE || node.getNodeType() == Node.CDATA_SECTION_NODE
                    ? literalInline(node.getNodeValue()) : "";
        String tag = tag(element);
        if (omitted(element, tag) || isImage(tag)) return "";
        if ("br".equals(tag)) return "  \n";
        if ("code".equals(tag)) {
            String code = visibleText(element);
            if (code.isEmpty()) return "";
            int longest = 0, run = 0;
            for (int i = 0; i < code.length(); i++) {
                run = code.charAt(i) == 96 ? run + 1 : 0;
                longest = Math.max(longest, run);
            }
            String delimiter = "\u0060".repeat(longest + 1);
            return delimiter + " " + code + " " + delimiter;
        }
        StringBuilder text = new StringBuilder();
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling())
            text.append(inline(book, chapter, child, depth + 1));
        String raw = text.toString(), content = raw.strip();
        if (content.isEmpty()) return raw;
        String formatted = switch (tag) {
            case "b", "strong" -> "**" + content + "**";
            case "i", "em" -> "*" + content + "*";
            case "s", "del" -> "~~" + content + "~~";
            case "sub", "sup" -> "<" + tag + ">" + content + "</" + tag + ">";
            case "a" -> {
                String href = link(book, chapter, element.getAttribute("href"), true);
                yield href.isEmpty() ? content : "[" + content + "](<" + href + ">)";
            }
            default -> content;
        };
        return (Character.isWhitespace(raw.charAt(0)) ? " " : "") + formatted
                + (Character.isWhitespace(raw.charAt(raw.length() - 1)) ? " " : "");
    }

    private static String literalInline(String value) {
        String text = value.replaceAll("[\\t\\r\\n ]+", " ");
        if (text.isBlank()) return text;
        return (text.startsWith(" ") ? " " : "") + DocumentMarkdownWriter.literalText(text) + (text.endsWith(" ") ? " " : "");
    }

    private static void imageBlock(Book book, Chapter chapter, Element element, List<DocumentIngestionService.Block> out) {
        Resource image = book.raster(chapter, element);
        String alt = imageAlt(element);
        if (image == null) {
            book.warnings.add("部分 EPUB 插图属于外部或不支持的资源，已保留原件。");
            add(out, chapter.page(), "paragraph", alt, 0, null, true, null);
            return;
        }
        add(out, chapter.page(), "figure", alt, 0, null, !alt.isBlank(), image.imageReference());
        if (book.imageBlockIds != null) book.imageBlockIds.put(element, out.getLast().id());
    }

    private static String imageAlt(Element image) {
        return plain(image.hasAttribute("alt") ? image.getAttribute("alt") : image.getAttribute("aria-label"));
    }

    private static void add(List<DocumentIngestionService.Block> blocks, int page, String type, String text,
                            int level, String markdown, boolean indexed, String src) {
        if (!text.isBlank() || src != null)
            blocks.add(DocumentFormatAdapter.block(page, blocks.size() + 1, type, text, level, markdown, indexed, src));
    }

    private static void appendCellSpans(Element element, String tag, StringBuilder html) {
        if (!Set.of("td", "th").contains(tag)) return;
        for (String attr : List.of("colspan", "rowspan")) {
            String value = element.getAttribute(attr);
            if (value.matches("[1-9][0-9]{0,2}")) html.append(' ').append(attr).append("=\"").append(value).append('"');
        }
    }

    private static String link(Book book, Chapter chapter, String href, boolean markdown) {
        if (href.isBlank()) return "";
        String local = localLink(chapter.resource().path(), href);
        Chapter target = local == null ? null : book.byChapterPath.get(local);
        if (target != null) return "#" + (markdown ? "source-page-" + target.page() : target.anchor());
        try {
            URI absolute = URI.create(href.strip());
            if (Set.of("http", "https").contains(String.valueOf(absolute.getScheme()).toLowerCase(Locale.ROOT))
                    && absolute.getHost() != null && absolute.getUserInfo() == null) return absolute.toASCIIString();
        } catch (IllegalArgumentException ignored) { }
        return "";
    }

    private static String localLink(String base, String href) {
        try {
            URI uri = URI.create(href.strip().replace(" ", "%20"));
            String path = uri.getPath();
            if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getRawQuery() != null || path == null
                    || path.startsWith("/") || path.contains("\\") || path.codePoints().anyMatch(Character::isISOControl)) return null;
            if (path.isEmpty()) return safeEntryName(base) ? base : null;
            int slash = base.lastIndexOf('/');
            String combined = (slash < 0 ? "" : base.substring(0, slash + 1)) + path;
            List<String> parts = new ArrayList<>();
            for (String part : combined.split("/")) {
                if (part.isEmpty() || ".".equals(part)) continue;
                if ("..".equals(part)) {
                    if (parts.isEmpty()) return null;
                    parts.removeLast();
                } else parts.add(part);
            }
            String resolved = String.join("/", parts);
            return safeEntryName(resolved) ? resolved : null;
        } catch (IllegalArgumentException invalid) { return null; }
    }

    private static boolean safeEntryName(String name) {
        return name != null && !name.isBlank() && name.length() <= 2048 && !name.contains("\\") && !name.contains(":")
                && name.codePoints().noneMatch(Character::isISOControl)
                && java.util.Arrays.stream(name.split("/", -1)).noneMatch(part -> part.isEmpty() || ".".equals(part) || "..".equals(part));
    }

    private static byte[] read(ZipFile zip, String name, int limit) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null || entry.isDirectory() || entry.getSize() < 0 || entry.getSize() > limit)
            throw new IOException("EPUB 资源不存在或超出安全读取范围");
        try (var input = zip.getInputStream(entry)) {
            byte[] data = input.readNBytes(limit + 1);
            if (data.length > limit) throw new IOException("EPUB 解压后的资源超出安全读取范围");
            return data;
        }
    }

    private static Element metadata(byte[] bytes) throws IOException {
        return xml(new InputSource(new ByteArrayInputStream(bytes)));
    }

    private static Element contentXml(byte[] bytes) throws IOException {
        boolean utf16 = bytes.length >= 2 && (bytes[0] == 0 || bytes[1] == 0
                || bytes[0] == (byte) 0xfe && bytes[1] == (byte) 0xff || bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe);
        var encoding = !utf16 ? StandardCharsets.UTF_8 : bytes[1] == 0 ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_16;
        String html = encoding.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        if (html.startsWith("\uFEFF")) html = html.substring(1);
        String compatible = XHTML_DOCTYPE.matcher(html).replaceFirst("$1");
        compatible = XHTML_ENTITY.matcher(compatible).replaceAll(match -> {
            if (match.group(1) == null || XML_ENTITIES.contains(match.group(1))) return Matcher.quoteReplacement(match.group());
            String decoded = HtmlUtils.htmlUnescape(match.group());
            if (decoded.equals(match.group())) return Matcher.quoteReplacement("&amp;" + match.group().substring(1));
            return decoded.codePoints().collect(StringBuilder::new,
                    (text, cp) -> text.append("&#").append(cp).append(';'), StringBuilder::append).toString();
        });
        return xml(new InputSource(new StringReader(compatible)));
    }

    private static Element xml(InputSource source) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setAttribute("http://www.oracle.com/xml/jaxp/properties/maxElementDepth", MAX_DEPTH);
            var parser = factory.newDocumentBuilder();
            parser.setErrorHandler(new DefaultHandler() {
                @Override public void error(SAXParseException invalid) throws SAXException { throw invalid; }
                @Override public void fatalError(SAXParseException invalid) throws SAXException { throw invalid; }
            });
            return parser.parse(source).getDocumentElement();
        } catch (ParserConfigurationException | SAXException invalid) {
            throw new IOException("EPUB 书节或目录的 XML 无法安全读取", invalid);
        }
    }

    private static boolean isImage(String tag) { return "img".equals(tag) || "image".equals(tag); }
    private static boolean omitted(Element element, String tag) {
        return DROP.contains(tag) || element.hasAttribute("hidden") || "true".equalsIgnoreCase(element.getAttribute("aria-hidden"));
    }
    private static String tag(Element element) {
        return (element.getLocalName() == null ? element.getTagName() : element.getLocalName()).toLowerCase(Locale.ROOT);
    }
    private static Element child(Element parent, String tag) {
        List<Element> matches = children(parent, tag);
        return matches.isEmpty() ? null : matches.getFirst();
    }
    private static List<Element> children(Element parent, String... tags) {
        List<Element> out = new ArrayList<>();
        if (parent != null) for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling())
            if (node instanceof Element element && List.of(tags).contains(tag(element))) out.add(element);
        return out;
    }
    private static List<Element> descendants(Element parent, String... tags) {
        Set<String> accepted = Set.of(tags);
        List<Element> out = new ArrayList<>();
        var nodes = parent.getElementsByTagName("*");
        for (int i = 0; i < nodes.getLength(); i++) if (nodes.item(i) instanceof Element element && accepted.contains(tag(element))) {
            Node current = element;
            while (current != parent && current instanceof Element child && !omitted(child, tag(child))) current = current.getParentNode();
            if (current == parent) out.add(element);
        }
        return out;
    }
    private static String visibleText(Element element) { return plain(textContent(element)); }
    private static String textContent(Element element) {
        var out = new StringBuilder();
        appendText(element, out);
        return out.toString();
    }
    private static void appendText(Node node, StringBuilder out) {
        if (node instanceof Element element) {
            String tag = tag(element);
            if (omitted(element, tag)) return;
            if ("br".equals(tag)) { out.append('\n'); return; }
            for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) appendText(child, out);
        } else if (node.getNodeType() == Node.TEXT_NODE || node.getNodeType() == Node.CDATA_SECTION_NODE) out.append(node.getNodeValue());
    }
    private static String plain(String value) { return value.replaceAll("\\s+", " ").strip(); }
    private static String escape(String value) { return HtmlUtils.htmlEscape(value, "UTF-8"); }
}
