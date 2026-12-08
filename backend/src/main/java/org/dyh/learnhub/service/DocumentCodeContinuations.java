package org.dyh.learnhub.service;

import org.dyh.learnhub.service.DocumentIngestionService.Block;
import org.dyh.learnhub.service.DocumentIngestionService.Page;
import org.dyh.learnhub.service.DocumentIngestionService.Presentation;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Keep source blocks separate while identifying listings split by a print page or EPUB illustration. */
final class DocumentCodeContinuations {
    private static final Pattern PYTHON_FENCE = Pattern.compile("^\\x60{3,}(python|py)\\n");
    private static final Pattern PAGE_NUMBER = Pattern.compile("(?:\\d{1,5}|[-–—]\\h*\\d{1,5}\\h*[-–—])");
    private static final Pattern PYTHON_IGNORED = Pattern.compile(
            "'''[\\s\\S]*?'''|\"\"\"[\\s\\S]*?\"\"\"|"
                    + "'(?:\\\\[^\\n]|[^'\\\\\\n])*'|\"(?:\\\\[^\\n]|[^\"\\\\\\n])*\"|#[^\\n]*");
    private static final Pattern PYTHON_SUITE = Pattern.compile(
            "(?:async\\h+)?(?:def|class|if|elif|else|for|while|with|try|except|finally|match|case)\\b.*:");
    private static final Pattern PYTHON_NEW_EXAMPLE = Pattern.compile("(?:async\\h+)?(?:def|class|from|import)\\b.*");
    private static final Pattern PYTHON_TERMINAL_STATEMENT = Pattern.compile("(?:return|raise|break|continue)\\b.*");
    private static final Pattern FENCE = Pattern.compile("^\\x60{3,}([a-zA-Z0-9_+\\-]*)\\n");
    private static final Pattern AUTOMATIC_GROUP = Pattern.compile("code-continuation-[a-f0-9]{8}-[a-f0-9]{4}-3[a-f0-9]{3}(?:-[a-f0-9]{4})-[a-f0-9]{12}");

    private DocumentCodeContinuations() { }

    static List<Page> group(List<Page> pages, String sourceRevision) {
        if (pages.size() < 2 || sourceRevision == null || sourceRevision.isBlank()) return pages;
        var grouped = new ArrayList<>(pages);
        var run = new ArrayList<Block>();
        var braceGroups = new IdentityHashMap<Block,String>();
        for (int i = 1; i < grouped.size(); i++) {
            Page before = grouped.get(i - 1);
            Page after = grouped.get(i);
            if (!adjacentPhysicalPages(before, after)) { finishRun(run, braceGroups, sourceRevision); continue; }
            Block first = edgeBlock(before, true);
            Block second = edgeBlock(after, false);
            if (first == null || second == null || !alignsAtBoundary(before, first, second)) {
                finishRun(run, braceGroups, sourceRevision);
                continue;
            }
            if (run.isEmpty() || run.getLast() != first) finishRun(run, braceGroups, sourceRevision);
            if (eligiblePhysicalCode(first) && eligiblePhysicalCode(second)) {
                if (run.isEmpty()) run.add(first);
                run.add(second);
            } else finishRun(run, braceGroups, sourceRevision);
            String language = pythonFenceLanguage(first);
            if (language == null || !language.equals(pythonFenceLanguage(second))
                    || !continuesPython(first.cleanText(), second.cleanText())) continue;

            String identity = sourceRevision + "\n" + before.page() + "\n" + first.id()
                    + "\n" + after.page() + "\n" + second.id();
            String groupId = "code-continuation-" + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
            var presentation = new Presentation(groupId, "block", null, null, null, null);
            grouped.set(i - 1, withContinuation(before, first, presentation));
            grouped.set(i, withContinuation(after, second, presentation));
        }
        finishRun(run, braceGroups, sourceRevision);
        return applyGroups(grouped, braceGroups, false);
    }

    private static boolean eligiblePhysicalCode(Block block) {
        String language = fenceLanguage(block);
        return block.indexed() && block.presentation() == null && language != null
                && !Set.of("python", "py").contains(language);
    }

    static List<Page> groupReflowablePages(List<Page> pages, String revision) {
        if (revision == null || revision.isBlank() || pages.stream().noneMatch(p -> "chapter".equals(p.coordinateUnit()))) return pages;
        var groups = new IdentityHashMap<Block,String>();
        var run = new ArrayList<Block>();
        int lastPage = 0;
        for (Page page : pages) {
            if (!"chapter".equals(page.coordinateUnit()) || page.page() != lastPage + 1 || page.blocks().isEmpty())
                finishRun(run, groups, revision);
            if (!"chapter".equals(page.coordinateUnit())) { lastPage = 0; continue; }
            lastPage = page.page();
            var blocks = page.blocks();
            for (int i = 0; i < blocks.size(); i++) {
                Block block = blocks.get(i);
                if (DocumentBlockReview.isFigure(block) && i + 1 < blocks.size()) {
                    Block marker = blocks.get(i + 1);
                    if (block.page() == page.page() && DocumentMediaProcessor.localScanBlock(marker)
                            && DocumentMediaProcessor.localScanParent(marker).equals(block.id())
                            && block.src() != null && block.src().equals(marker.src())) {
                        block = marker;
                        i++;
                    }
                }
                var view = block.presentation();
                boolean sourceCode = block.indexed() || "local_scan_review".equals(block.quality());
                if (sourceCode && block.page() == page.page() && fenceLanguage(block) != null
                        && (view == null || "block".equals(view.placement())
                        && (view.groupId() == null || automaticGroup(view)))) run.add(block);
                else finishRun(run, groups, revision);
            }
        }
        finishRun(run, groups, revision);
        return applyGroups(pages, groups, true);
    }

    private static boolean automaticGroup(Presentation view) {
        return view != null && view.groupId() != null && AUTOMATIC_GROUP.matcher(view.groupId()).matches();
    }

    private static String fenceLanguage(Block block) {
        if (!"code".equals(block.type()) || block.id() == null || block.id().isBlank() || block.cleanText() == null
                || block.cleanText().isBlank() || block.markdown() == null) return null;
        var fence = FENCE.matcher(block.markdown());
        if (!fence.find()) return null;
        String language = fence.group(1);
        return block.markdown().equals(DocumentMarkdownWriter.fenced(block.cleanText(), language)) ? language : null;
    }

    private static void finishRun(List<Block> run, Map<Block,String> groups, String revision) {
        for (int first = 0; first + 1 < run.size(); first++) {
            for (int end = first + 2; end <= Math.min(run.size(), first + 4); end++) {
                var parts = run.subList(first, end);
                Set<String> languages = new HashSet<>();
                for (Block part : parts) {
                    String language = fenceLanguage(part);
                    if (!language.isEmpty()) languages.add(language);
                }
                if (languages.size() > 1) break;
                String language = languages.stream().findFirst().orElse("");
                boolean joined = Set.of("py", "python").contains(language)
                        ? parts.size() == 2 && continuesPython(parts.getFirst().cleanText(), parts.getLast().cleanText())
                        : DocumentBraceCodeContinuation.matches(parts, language);
                if (!joined) continue;
                var identity = new StringBuilder(revision);
                for (Block part : parts) identity.append('\n').append(part.page()).append('\n').append(part.id());
                String id = "code-continuation-" + UUID.nameUUIDFromBytes(identity.toString().getBytes(StandardCharsets.UTF_8));
                parts.forEach(part -> groups.put(part, id));
                first = end - 1;
                break;
            }
        }
        run.clear();
    }

    private static List<Page> applyGroups(List<Page> pages, Map<Block,String> groups, boolean recomputeChapters) {
        var updated = new ArrayList<>(pages);
        for (int i = 0; i < pages.size(); i++) {
            Page page = pages.get(i);
            var blocks = page.blocks();
            List<Block> changed = null;
            for (int j = 0; j < blocks.size(); j++) {
                Block block = blocks.get(j);
                var old = block.presentation();
                String id = groups.get(block);
                if (id == null && !(recomputeChapters && "chapter".equals(page.coordinateUnit()) && automaticGroup(old)
                        && "code".equals(block.type()))) continue;
                if (old != null && java.util.Objects.equals(old.groupId(), id)) continue;
                var view = old == null ? new Presentation(id, "block", null, null, null, null)
                        : new Presentation(id, old.placement(), old.widthPx(), old.heightPx(), old.align(), old.sourceRef(), old.questionText());
                if (changed == null) changed = new ArrayList<>(blocks);
                changed.set(j, presented(block, view));
            }
            if (changed != null) updated.set(i, new Page(page.page(), page.width(), page.height(), page.coordinateUnit(),
                    page.method(), List.copyOf(changed), page.label()));
        }
        return List.copyOf(updated);
    }

    private static boolean adjacentPhysicalPages(Page before, Page after) {
        String unit = before.coordinateUnit();
        return before.page() > 0 && after.page() == before.page() + 1
                && ("pt".equals(unit) || "px".equals(unit)) && unit.equals(after.coordinateUnit())
                && physicalDimensions(before) && physicalDimensions(after)
                && Math.abs(before.width() - after.width()) <= .5 && Math.abs(before.height() - after.height()) <= .5;
    }

    private static boolean physicalDimensions(Page page) {
        return Double.isFinite(page.width()) && page.width() > 0 && Double.isFinite(page.height()) && page.height() > 0;
    }

    private static Block edgeBlock(Page page, boolean bottom) {
        var blocks = page.blocks().stream().filter(block -> !canIgnore(page, block)).toList();
        if (blocks.isEmpty() || blocks.stream().anyMatch(block -> !validArea(page, block))) return null;
        Comparator<Block> byEdge = Comparator.comparingDouble(block -> block.rect()[bottom ? 3 : 1]);
        var edge = blocks.stream().min(bottom ? byEdge.reversed() : byEdge).orElseThrow();
        double edgeY = edge.rect()[bottom ? 3 : 1];
        if (blocks.stream().anyMatch(block -> block != edge && Math.abs(block.rect()[bottom ? 3 : 1] - edgeY) <= 2))
            return null;
        return edge;
    }

    private static boolean canIgnore(Page page, Block block) {
        if (block.indexed()) return false;
        if ("page_break".equals(block.type()) || DocumentBlockReview.isPublishedFormulaExclusion(block)) return true;
        if (!validArea(page, block) || block.src() != null) return false;
        var rect = block.rect();
        if (rect[3] > page.height() * .10 && rect[1] < page.height() * .90) return false;
        return "page_furniture".equals(block.quality())
                || Set.of("para", "paragraph", "page_number", "header", "footer", "meta").contains(String.valueOf(block.type()))
                && block.cleanText() != null && PAGE_NUMBER.matcher(block.cleanText().strip()).matches();
    }

    private static boolean validArea(Page page, Block block) {
        var rect = block.rect();
        return block.page() == page.page() && rect != null && rect.length == 4 && Arrays.stream(rect).allMatch(Double::isFinite)
                && rect[0] >= 0 && rect[1] >= 0 && rect[2] <= page.width() && rect[3] <= page.height()
                && rect[2] > rect[0] && rect[3] > rect[1];
    }

    private static boolean alignsAtBoundary(Page page, Block first, Block second) {
        var left = first.rect();
        var right = second.rect();
        double overlap = Math.min(left[2], right[2]) - Math.max(left[0], right[0]);
        return left[3] >= page.height() * .80 && right[1] <= page.height() * .20
                && Math.abs(left[0] - right[0]) <= page.width() * .08
                && overlap >= .80 * Math.min(left[2] - left[0], right[2] - right[0]);
    }

    private static String pythonFenceLanguage(Block block) {
        if (!"code".equals(block.type()) || !block.indexed() || block.presentation() != null
                || block.id() == null || block.id().isBlank() || block.cleanText() == null || block.cleanText().isBlank()
                || block.markdown() == null) return null;
        var fence = PYTHON_FENCE.matcher(block.markdown());
        if (!fence.find()) return null;
        String language = fence.group(1);
        return block.markdown().equals(DocumentMarkdownWriter.fenced(block.cleanText(), language)) ? language : null;
    }

    private record PythonLine(int indent, String text) {
        boolean opensSuite() { return PYTHON_SUITE.matcher(text).matches(); }
    }

    private static boolean continuesPython(String leftCode, String rightCode) {
        var left = pythonLines(leftCode);
        var right = pythonLines(rightCode);
        if (left.isEmpty() || right.isEmpty()) return false;
        var first = right.getFirst();
        if (PYTHON_NEW_EXAMPLE.matcher(first.text()).matches()) return false;

        Deque<Character> delimiters = new ArrayDeque<>();
        if (!trackDelimiters(left, delimiters)) return false;
        if (!delimiters.isEmpty()) {
            boolean compatibleStart = first.indent() > 0 || first.text().charAt(0) == delimiters.peek();
            return compatibleStart && trackDelimiters(right, delimiters) && delimiters.isEmpty();
        }
        if (first.indent() == 0 || !trackDelimiters(right, delimiters) || !delimiters.isEmpty()) return false;

        Deque<Integer> suites = new ArrayDeque<>();
        var activeIndents = new HashSet<Integer>();
        for (var line : left) {
            while (!suites.isEmpty() && suites.peek() >= line.indent()) suites.pop();
            activeIndents.removeIf(indent -> indent > line.indent());
            activeIndents.add(line.indent());
            if (line.opensSuite()) suites.push(line.indent());
        }
        if (!suites.contains(0)) return false;
        var last = left.getLast();
        if (last.opensSuite()) return first.indent() > last.indent();
        return first.indent() <= last.indent() && activeIndents.contains(first.indent())
                && (first.indent() < last.indent() || !PYTHON_TERMINAL_STATEMENT.matcher(last.text()).matches());
    }

    private static List<PythonLine> pythonLines(String source) {
        String masked = PYTHON_IGNORED.matcher(source).replaceAll(match ->
                Matcher.quoteReplacement(match.group().replaceAll("[^\\n]", " ")));
        // Ambiguous quotes or tab indentation lack a reliable syntax boundary for an automatic link.
        if (masked.indexOf('\'') >= 0 || masked.indexOf('"') >= 0 || masked.indexOf('\t') >= 0) return List.of();
        var originalLines = source.split("\n", -1);
        var maskedLines = masked.split("\n", -1);
        var lines = new ArrayList<PythonLine>();
        for (int i = 0; i < maskedLines.length; i++) {
            String text = maskedLines[i].strip();
            if (text.isEmpty()) continue;
            String original = originalLines[i];
            lines.add(new PythonLine(original.length() - original.stripLeading().length(), text));
        }
        return lines;
    }

    private static boolean trackDelimiters(List<PythonLine> lines, Deque<Character> delimiters) {
        for (var line : lines) for (int i = 0; i < line.text().length(); i++) {
            char token = line.text().charAt(i);
            switch (token) {
                case '(' -> delimiters.push(')');
                case '[' -> delimiters.push(']');
                case '{' -> delimiters.push('}');
                case ')', ']', '}' -> {
                    if (delimiters.isEmpty() || delimiters.pop() != token) return false;
                }
                default -> { }
            }
        }
        return true;
    }

    private static Page withContinuation(Page page, Block part, Presentation presentation) {
        var linked = presented(part, presentation);
        var blocks = page.blocks().stream().map(block -> block == part ? linked : block).toList();
        return new Page(page.page(), page.width(), page.height(), page.coordinateUnit(), page.method(), blocks, page.label());
    }

    private static Block presented(Block part, Presentation presentation) {
        return new Block(part.id(), part.type(), part.rawText(), part.cleanText(), part.page(), part.rect(), part.width(),
                part.height(), part.confidence(), part.quality(), part.indexed(), part.start(), part.end(), part.level(),
                part.src(), part.latex(), part.latexStatus(), part.latexMessage(), part.markdown(), part.markdownStart(),
                part.markdownEnd(), presentation);
    }
}
