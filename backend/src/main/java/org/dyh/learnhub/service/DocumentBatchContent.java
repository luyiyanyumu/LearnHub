package org.dyh.learnhub.service;

import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import static org.dyh.learnhub.service.DocumentIngestionService.Block;
import static org.dyh.learnhub.service.DocumentIngestionService.Extraction;
import static org.dyh.learnhub.service.DocumentIngestionService.Page;
import static org.dyh.learnhub.service.FileStorageService.BatchContentBlock;
import static org.dyh.learnhub.service.FileStorageService.BatchContentChange;
import static org.dyh.learnhub.service.FileStorageService.BatchContentDifference;

/** Pure planning over a saved report. Every replacement retains the original block identity and geometry. */
final class DocumentBatchContent {
    private static final int MAX_PAGES = 20;
    private static final int MAX_SNAPSHOT_BLOCKS = 1_200;
    private static final int MAX_CHANGES = 80;
    private static final int MAX_BLOCK_ID = 250;
    private static final int MAX_CONTENT_CHARS = 32_000;
    private static final Pattern HEADING = Pattern.compile("heading[1-6]");
    private static final Pattern FENCED_LANGUAGE = Pattern.compile("^(?:`{3,}|~{3,})([A-Za-z0-9_+-]{0,32})[ \\t]*(?:\\R|$)");
    private static final Set<String> CONTENT_TYPES = Set.of("text", "code", "table", "formula", "markdown");
    private static final Set<String> EDITABLE_TYPES = Set.of("para", "paragraph", "text", "markdown", "heading", "title",
            "list", "list_item", "bullet", "quote", "blockquote", "caption", "code", "codeblock", "table", "formula");
    private static final Set<String> COVERAGE_MARKERS = Set.of("character_limit", "ocr_required", "deepseek_ocr_truncated",
            "page_furniture", "superseded_by_formula");

    private DocumentBatchContent() {}

    record BlockKey(int page, String blockId) {}

    record Plan(List<Page> pages, List<BatchContentDifference> differences) {}

    static List<BatchContentBlock> snapshot(Extraction input, List<Integer> pages) {
        if (pages == null || pages.isEmpty() || pages.size() > MAX_PAGES)
            throw new IllegalArgumentException("请选择 1 至 20 个原文页");
        var wanted = new HashSet<Integer>();
        for (Integer page : pages) {
            if (page == null || page < 1 || !wanted.add(page))
                throw new IllegalArgumentException("原文页必须为互不重复的正整数");
        }
        var selection = selectedPages(input, wanted);
        var result = new ArrayList<BatchContentBlock>();
        for (int pageNumber : pages) {
            var page = selection.get(pageNumber);
            var ids = new HashSet<String>();
            for (var block : page.blocks()) {
                if (!editable(page, block)) continue;
                if (!ids.add(block.id())) throw new IllegalStateException("内容块标识重复，请重新清洗该页");
                if (result.size() >= MAX_SNAPSHOT_BLOCKS)
                    throw new IllegalArgumentException("选定页的内容块过多，请缩小页码范围");
                result.add(new BatchContentBlock(pageNumber, block.id(), block.type(), content(block), language(block), block.indexed()));
            }
        }
        return List.copyOf(result);
    }

    static Plan plan(Extraction input, List<BatchContentChange> changes) {
        if (changes == null || changes.isEmpty() || changes.size() > MAX_CHANGES)
            throw new IllegalArgumentException("每份资料须提供 1 至 80 项内容块改动");
        var byPage = new LinkedHashMap<Integer, Map<String, BatchContentChange>>();
        for (var item : changes) {
            validate(item);
            var pageChanges = byPage.computeIfAbsent(item.page(), unused -> new LinkedHashMap<>());
            if (pageChanges.putIfAbsent(item.blockId(), item) != null)
                throw new IllegalArgumentException("同一内容块不能重复修改");
        }
        if (byPage.size() > MAX_PAGES) throw new IllegalArgumentException("每份资料最多修改 20 个原文页");
        selectedPages(input, byPage.keySet());

        var differences = new ArrayList<BatchContentDifference>();
        var pages = new ArrayList<Page>(input.pages().size());
        for (var page : input.pages()) {
            var changesOnPage = byPage.get(page.page());
            if (changesOnPage == null) {
                pages.add(page);
                continue;
            }
            var blocks = new ArrayList<Block>(page.blocks().size());
            var seen = new HashSet<String>();
            for (var block : page.blocks()) {
                var item = changesOnPage.get(block.id());
                if (item == null) {
                    blocks.add(block);
                    continue;
                }
                if (!seen.add(block.id())) throw new IllegalStateException("内容块标识重复，请重新清洗该页");
                var changed = prepareReplacement(page, block, item);
                blocks.add(changed);
                if (changed != block) {
                    boolean excluded = "exclude".equals(item.action());
                    differences.add(new BatchContentDifference(page.page(), block.id(), item.action(),
                            block.type(), changed.type(), display(block), excluded ? "" : display(changed)));
                }
            }
            if (seen.size() != changesOnPage.size()) throw new IllegalStateException("内容块已变化，请刷新清洗报告");
            pages.add(new Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                    page.method(), List.copyOf(blocks), page.label()));
        }
        return new Plan(List.copyOf(pages), List.copyOf(differences));
    }

    private static Map<Integer, Page> selectedPages(Extraction input, Set<Integer> pageNumbers) {
        int legacyBoundary = DocumentIngestionService.legacyDeepSeekCapacityBoundary(input);
        int total = input.report().totalPages();
        var selected = new LinkedHashMap<Integer, Page>();
        for (var page : input.pages()) {
            if (!pageNumbers.contains(page.page())) continue;
            if (page.page() > total || page.page() == legacyBoundary || !DocumentIngestionService.isCompletedPage(page))
                throw new IllegalStateException("第 " + page.page() + " 页尚未完整清洗");
            if (selected.putIfAbsent(page.page(), page) != null)
                throw new IllegalStateException("原文页码重复，请重新清洗该页");
        }
        if (selected.size() != pageNumbers.size()) throw new IllegalStateException("指定原文页未保存，请刷新清洗报告");
        return selected;
    }

    private static void validate(BatchContentChange item) {
        if (item == null || item.page() < 1 || !StringUtils.hasText(item.blockId()) || item.blockId().length() > MAX_BLOCK_ID)
            throw new IllegalArgumentException("需要有效的内容块页码和标识");
        switch (String.valueOf(item.action())) {
            case "replace" -> {
                if (!CONTENT_TYPES.contains(String.valueOf(item.contentType())) || !StringUtils.hasText(item.content())
                        || item.content().length() > MAX_CONTENT_CHARS
                        || (item.language() != null && !"code".equals(item.contentType())))
                    throw new IllegalArgumentException("内容块替换需要有效的类型和内容");
            }
            case "exclude" -> {
                if (item.contentType() != null || item.content() != null || item.language() != null)
                    throw new IllegalArgumentException("排除内容块时只需提供页码和标识");
            }
            default -> throw new IllegalArgumentException("仅支持替换或排除指定内容块");
        }
    }

    private static boolean editable(Page page, Block block) {
        var type = String.valueOf(block.type());
        var presentation = block.presentation();
        return page.page() == block.page() && StringUtils.hasText(block.id()) && block.id().length() <= MAX_BLOCK_ID
                && (EDITABLE_TYPES.contains(type) || HEADING.matcher(type).matches())
                && !COVERAGE_MARKERS.contains(String.valueOf(block.quality()))
                && (presentation == null || !Set.of("annotation", "resolver_only").contains(String.valueOf(presentation.placement())))
                && !DocumentMediaProcessor.localScanNeedsReview(block)
                && (block.indexed() || !DocumentBlockReview.isResolved(block));
    }

    private static Block prepareReplacement(Page page, Block block, BatchContentChange item) {
        if (!editable(page, block)) throw new IllegalArgumentException("此内容块不支持批量改动");
        if ("exclude".equals(item.action())) {
            if (block.indexed()) throw new IllegalArgumentException("已经收录的内容块须提供修正内容");
            return DocumentBlockReview.exclude(block, block.src());
        }
        var replacement = DocumentBlockReview.confirm(block, item.contentType(), item.content(), item.language(), null);
        boolean same = block.indexed() && block.type().equals(replacement.type())
                && Objects.equals(block.cleanText(), replacement.cleanText())
                && Objects.equals(block.latex(), replacement.latex())
                && Objects.equals(block.presentation(), replacement.presentation())
                && DocumentMarkdownWriter.contentMarkdown(block).equals(DocumentMarkdownWriter.contentMarkdown(replacement));
        return same ? block : replacement;
    }

    private static String content(Block block) {
        if ("formula".equals(block.type()) && StringUtils.hasText(block.latex())) return block.latex();
        if ("table".equals(block.type()) && StringUtils.hasText(block.markdown())) return block.markdown();
        if ("markdown".equals(block.type()) && StringUtils.hasText(block.markdown())) return block.markdown();
        return StringUtils.hasText(block.cleanText()) ? block.cleanText() : Objects.toString(block.rawText(), "");
    }

    private static String language(Block block) {
        if (!Set.of("code", "codeblock").contains(String.valueOf(block.type())) || block.markdown() == null) return null;
        var match = FENCED_LANGUAGE.matcher(block.markdown());
        return match.find() && !match.group(1).isEmpty() ? match.group(1) : null;
    }

    private static String display(Block block) {
        return Set.of("code", "codeblock").contains(String.valueOf(block.type()))
                ? DocumentMarkdownWriter.contentMarkdown(block) : content(block);
    }
}
