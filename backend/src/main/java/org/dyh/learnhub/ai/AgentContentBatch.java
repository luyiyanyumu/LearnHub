package org.dyh.learnhub.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dyh.learnhub.dto.NoteEditRequest;
import org.dyh.learnhub.service.FileStorageService;
import org.dyh.learnhub.service.FileStorageService.BatchContentBlock;
import org.dyh.learnhub.service.FileStorageService.BatchContentChange;
import org.dyh.learnhub.service.FileStorageService.BatchContentRequest;
import org.dyh.learnhub.service.FileStorageService.BatchContentSnapshot;
import org.dyh.learnhub.service.NoteService;
import org.dyh.learnhub.vo.NoteVO;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The runner calculates edits. Only server-owned, version-pinned data can cross the approval boundary. */
@Service
@RequiredArgsConstructor
@Slf4j
public class AgentContentBatch {
    public static final String TOOL = "prepare_content_batch";
    public static final int MAX_NOTES = 12;
    public static final int MAX_DOCUMENTS = 5;
    public static final int MAX_PAGES = 20;
    public static final int MAX_CHANGES = 80;
    private static final int MAX_NOTE_CHARS = 180_000;
    private static final int MAX_INPUT_BYTES = 200_000;
    private static final Set<String> DOCUMENT_VERSIONS = Set.of("published", "candidate", "latest");
    private static final Set<String> NOTE_OPERATIONS = Set.of("replace", "delete", "insert_before", "insert_after", "format", "insert_toc");
    private static final Set<String> CONTENT_TYPES = Set.of("text", "code", "formula", "table", "markdown");

    private final NoteService notes;
    private final FileStorageService files;
    private final CodeExecutionService runner;
    private final ObjectMapper json;

    private record DocumentScope(long id, String version, List<Integer> pages) {}
    private record Draft(String source, Set<Long> noteIds, List<DocumentScope> documents) {}
    private record BlockKey(int page, String id) {}
    private record NoteWrite(long id, String title, NoteEditRequest request, String nextHash) {}
    private record DocumentWrite(long id, String title, BatchContentRequest request, String nextRevision) {}
    private record Plan(List<NoteWrite> notes, List<DocumentWrite> documents) {}

    public ObjectNode prepare(JsonNode args, Long dirtyNoteId) {
        Draft draft = draft(args);
        if (dirtyNoteId != null && draft.noteIds().contains(dirtyNoteId))
            throw new IllegalArgumentException("选中的笔记有未保存草稿，请保存后重新生成批量预览");
        if (!runner.available())
            return json.createObjectNode().put("ok", false).put("code", "code_runner_unavailable")
                    .put("error", "隔离代码执行环境暂不可用，本次未生成改动");

        Map<Long, NoteVO> selectedNotes = new LinkedHashMap<>();
        Map<Long, BatchContentSnapshot> selectedDocuments = new LinkedHashMap<>();
        ObjectNode input = json.createObjectNode();
        ArrayNode inputNotes = input.putArray("notes");
        ArrayNode inputDocuments = input.putArray("documents");
        int inputBytes = 40;
        for (long id : draft.noteIds()) {
            NoteVO note = notes.detail(id);
            selectedNotes.put(id, note);
            ObjectNode item = json.createObjectNode().put("id", id).put("title", note.getTitle())
                    .put("content", note.getContent() == null ? "" : note.getContent());
            inputBytes = addInput(inputNotes, item, inputBytes);
        }
        for (DocumentScope scope : draft.documents()) {
            var snapshot = files.readBatchContent(scope.id(), scope.version(), scope.pages());
            selectedDocuments.put(scope.id(), snapshot);
            ObjectNode item = inputDocuments.addObject().put("id", snapshot.id()).put("title", snapshot.title())
                    .put("version", snapshot.version());
            inputBytes = inputSize(inputBytes, item);
            ArrayNode blocks = item.putArray("blocks");
            for (BatchContentBlock block : snapshot.blocks())
                inputBytes = addInput(blocks, json.valueToTree(block), inputBytes);
        }
        if (bytes(input.toString()) > MAX_INPUT_BYTES)
            throw new IllegalArgumentException("这批正文超过隔离执行的输入上限，请减少笔记或资料页数");
        JsonNode execution = runner.execute(draft.source(), input);
        if (!execution.path("ok").asBoolean()) {
            return json.createObjectNode().put("ok", false)
                    .put("code", execution.path("code").asText("code_failed"))
                    .put("error", "处理脚本未完成，本次未生成改动")
                    .put("diagnostic", limit(execution.path("error").asText(), 400));
        }

        JsonNode output = execution.path("output");
        shape(output, "notes", "documents");
        var changes = json.createArrayNode();
        List<NoteWrite> noteWrites = prepareNotes(list(output, "notes", MAX_NOTES), selectedNotes, changes);
        List<DocumentWrite> documentWrites = prepareDocuments(list(output, "documents", MAX_DOCUMENTS), selectedDocuments, changes);
        if (changes.isEmpty()) return json.createObjectNode().put("ok", true).put("changed", false)
                .put("message", "脚本处理完成，选定内容没有需要写回的变化");

        String summary = "批量修改 " + changes.size() + " 项内容"
                + "（" + noteWrites.size() + " 篇笔记、" + documentWrites.size() + " 份资料）";
        var result = json.createObjectNode().put("ok", true).put("changed", true).put("summary", summary);
        result.set("plan", json.valueToTree(new Plan(noteWrites, documentWrites)));
        result.putObject("preview").put("kind", "content_batch").set("items", changes);
        return result;
    }

    private List<NoteWrite> prepareNotes(JsonNode items, Map<Long, NoteVO> selected, ArrayNode changes) {
        List<NoteWrite> result = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (JsonNode item : items) {
            shape(item, "id", "operations");
            long id = id(item.path("id"));
            NoteVO note = selected.get(id);
            if (note == null || !seen.add(id)) throw new IllegalArgumentException("脚本返回了范围之外或重复的笔记");
            List<NoteEditRequest.Operation> operations = new ArrayList<>();
            for (JsonNode op : list(item, "operations", 50)) operations.add(noteOperation(op));
            if (operations.isEmpty()) continue;
            var request = new NoteEditRequest(note.getContentHash(), operations);
            var preview = notes.previewEdit(id, request, MAX_NOTE_CHARS);
            if (!preview.changed()) continue;
            requireChangeBudget(changes.size(), preview.changes().size());
            for (var change : preview.changes()) {
                changes.addObject().put("kind", "note").put("id", id).put("title", preview.title())
                        .put("action", change.action()).put("label", change.label()).put("count", change.count())
                        .put("before", change.before()).put("after", change.after());
            }
            result.add(new NoteWrite(id, preview.title(), request, preview.afterHash()));
        }
        return result;
    }

    private List<DocumentWrite> prepareDocuments(JsonNode items, Map<Long, BatchContentSnapshot> selected, ArrayNode changes) {
        List<DocumentWrite> result = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (JsonNode item : items) {
            shape(item, "id", "changes");
            long id = id(item.path("id"));
            BatchContentSnapshot snapshot = selected.get(id);
            if (snapshot == null || !seen.add(id)) throw new IllegalArgumentException("脚本返回了范围之外或重复的资料");
            Map<BlockKey, BatchContentBlock> blocks = new HashMap<>();
            for (var block : snapshot.blocks()) blocks.put(new BlockKey(block.page(), block.blockId()), block);
            List<BatchContentChange> updates = new ArrayList<>();
            for (JsonNode change : list(item, "changes", MAX_CHANGES)) {
                shape(change, "page", "blockId", "action", "contentType", "content", "language");
                int page = page(change.path("page"));
                String blockId = requiredText(change, "blockId");
                if (blocks.remove(new BlockKey(page, blockId)) == null)
                    throw new IllegalArgumentException("脚本返回了范围之外或重复的资料内容块");
                String action = requiredText(change, "action");
                if ("replace".equals(action)) {
                    String type = requiredText(change, "contentType");
                    if (!CONTENT_TYPES.contains(type)) throw new IllegalArgumentException("资料新内容类型无效");
                    updates.add(new BatchContentChange(page, blockId, action, type,
                            requiredText(change, "content"), text(change, "language")));
                } else if ("exclude".equals(action) && itemWithoutContent(change)) {
                    updates.add(new BatchContentChange(page, blockId, action, null, null, null));
                } else {
                    throw new IllegalArgumentException("资料改动必须为替换内容或排除单个内容块");
                }
            }
            if (updates.isEmpty()) continue;
            requireChangeBudget(changes.size(), updates.size());
            var request = new BatchContentRequest(snapshot.version(), snapshot.sourceRevision(), snapshot.artifactRevision(), updates);
            var preview = files.previewBatchContent(id, request);
            if (preview.changes().isEmpty()) continue;
            for (var change : preview.changes()) {
                changes.addObject().put("kind", "document").put("id", id).put("title", snapshot.title())
                        .put("page", change.page()).put("blockId", change.blockId()).put("version", snapshot.version())
                        .put("action", change.action()).put("beforeType", change.beforeType()).put("afterType", change.afterType())
                        .put("before", change.before()).put("after", change.after());
            }
            result.add(new DocumentWrite(id, snapshot.title(), request, preview.artifactRevision()));
        }
        return result;
    }

    /** Verify every target before the first write; each resource has its own persistence boundary. */
    public ObjectNode apply(JsonNode storedPlan) {
        Plan plan = json.convertValue(storedPlan, Plan.class);
        if (plan == null || plan.notes() == null || plan.documents() == null
                || plan.notes().isEmpty() && plan.documents().isEmpty())
            throw new IllegalArgumentException("批量预览内容不可用，请重新生成");
        var result = json.createObjectNode();
        ArrayNode items = result.putArray("items");
        ArrayNode noteEdits = result.putArray("noteEdits");
        ArrayNode fileIds = result.putArray("fileIds");
        List<Write> writes = new ArrayList<>();
        for (NoteWrite edit : plan.notes()) {
            var item = items.addObject().put("kind", "note").put("id", edit.id()).put("title", edit.title()).put("status", "skipped");
            writes.add(new Write(item, () -> {
                var checked = notes.previewEdit(edit.id(), edit.request(), MAX_NOTE_CHARS);
                if (!checked.changed() || !edit.nextHash().equals(checked.afterHash())) changedPreview();
            }, () -> {
                var edited = notes.editContent(edit.id(), edit.request(), MAX_NOTE_CHARS);
                if (!edited.changed()) return false;
                noteEdits.addObject().put("noteId", edited.noteId()).put("title", edited.title())
                        .put("beforeHash", edited.beforeHash()).put("afterHash", edited.afterHash()).put("changed", true);
                return true;
            }));
        }
        for (DocumentWrite edit : plan.documents()) {
            var item = items.addObject().put("kind", "document").put("id", edit.id()).put("title", edit.title())
                    .put("version", edit.request().version()).put("status", "skipped");
            writes.add(new Write(item, () -> {
                var checked = files.previewBatchContent(edit.id(), edit.request());
                if (checked.changes().isEmpty() || !edit.nextRevision().equals(checked.artifactRevision())) changedPreview();
            }, () -> {
                var updated = files.applyBatchContent(edit.id(), edit.request());
                if (updated.changes().isEmpty()) return false;
                fileIds.add(edit.id());
                return true;
            }));
        }
        for (Write write : writes) {
            try { write.check().run(); }
            catch (RuntimeException failed) { return failed(result, write, failed, 0); }
        }
        int applied = 0;
        for (Write write : writes) {
            try {
                boolean modified = write.apply().getAsBoolean();
                write.item().put("status", modified ? "applied" : "unchanged");
                if (modified) applied++;
            } catch (RuntimeException failed) {
                return failed(result, write, failed, applied);
            }
        }
        return result.put("ok", true).put("hint", "已写入 " + applied + " 个目标");
    }

    private record Write(ObjectNode item, Runnable check, java.util.function.BooleanSupplier apply) {}

    private ObjectNode failed(ObjectNode result, Write write, RuntimeException error, int applied) {
        String message;
        if (error instanceof IllegalArgumentException || error instanceof IllegalStateException) {
            message = limit(error.getMessage(), 400);
        } else {
            log.warn("批量写入失败 kind={} id={} type={}", write.item().path("kind"), write.item().path("id"),
                    error.getClass().getSimpleName());
            message = "当前目标处理失败，请检查保存状态";
        }
        if (message.isBlank()) message = "当前目标处理失败，请重新生成预览";
        write.item().put("status", "failed").put("message", message);
        String hint = applied == 0 ? "批量写入已停止，未写入任何目标"
                : "已写入 " + applied + " 个目标，其余改动已停止";
        return result.put("ok", false).put("hint", hint).put("error", message);
    }

    private static void changedPreview() {
        throw new IllegalStateException("目标版本或预览已变化，请重新生成批量预览");
    }

    private static Draft draft(JsonNode args) {
        shape(args, "source", "note_ids", "documents");
        String source = requiredText(args, "source");
        if (source.length() > CodeExecutionService.MAX_SOURCE_CHARS
                || bytes(source) > CodeExecutionService.MAX_SOURCE_CHARS)
            throw new IllegalArgumentException("处理脚本超过隔离执行的长度上限");
        Set<Long> noteIds = new LinkedHashSet<>();
        for (JsonNode note : list(args, "note_ids", MAX_NOTES)) {
            if (!noteIds.add(id(note))) throw new IllegalArgumentException("不能重复选择同一篇笔记");
        }
        List<DocumentScope> documents = new ArrayList<>();
        Set<Long> fileIds = new HashSet<>();
        for (JsonNode doc : list(args, "documents", MAX_DOCUMENTS)) {
            shape(doc, "id", "version", "pages");
            long id = id(doc.path("id"));
            String version = doc.has("version") ? requiredText(doc, "version") : "latest";
            if (!DOCUMENT_VERSIONS.contains(version) || !fileIds.add(id))
                throw new IllegalArgumentException("资料版本无效或重复选择同一份资料");
            List<Integer> pages = new ArrayList<>();
            for (JsonNode item : list(doc, "pages", MAX_PAGES)) {
                int page = page(item);
                if (pages.contains(page)) throw new IllegalArgumentException("不能重复选择同一资料页");
                pages.add(page);
            }
            if (pages.isEmpty()) throw new IllegalArgumentException("请指定资料页码");
            documents.add(new DocumentScope(id, version, pages));
        }
        if (noteIds.isEmpty() && documents.isEmpty())
            throw new IllegalArgumentException("请选择本次要处理的笔记或资料页");
        return new Draft(source, noteIds, documents);
    }

    private static NoteEditRequest.Operation noteOperation(JsonNode op) {
        shape(op, "action", "text", "value", "occurrence", "all", "prefix", "suffix", "style", "placement", "min_level", "max_level");
        String action = requiredText(op, "action");
        if (!NOTE_OPERATIONS.contains(action)) throw new IllegalArgumentException("笔记改动类型不受支持");
        JsonNode all = op.path("all");
        if (!all.isMissingNode() && !all.isNull() && !all.isBoolean())
            throw new IllegalArgumentException("all 必须为布尔值");
        return new NoteEditRequest.Operation(action, text(op, "text"), text(op, "value"),
                integer(op, "occurrence"), all.isBoolean() ? all.booleanValue() : null, text(op, "prefix"),
                text(op, "suffix"), text(op, "style"), text(op, "placement"), integer(op, "min_level"), integer(op, "max_level"));
    }

    private static void requireChangeBudget(int current, int additional) {
        if (current + additional > MAX_CHANGES)
            throw new IllegalArgumentException("这批改动项过多，请缩小范围后分批生成预览");
    }

    private static boolean itemWithoutContent(JsonNode item) {
        return !item.hasNonNull("content") && !item.hasNonNull("contentType") && !item.hasNonNull("language");
    }

    private static int addInput(ArrayNode items, JsonNode value, int used) {
        int size = inputSize(used, value);
        items.add(value);
        return size;
    }

    private static int inputSize(int used, JsonNode value) {
        int size = used + bytes(value.toString()) + 1;
        if (size > MAX_INPUT_BYTES) throw new IllegalArgumentException("这批正文超过隔离执行的输入上限，请减少笔记或资料页数");
        return size;
    }

    private static int bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    private static String limit(String value, int max) {
        if (value == null) return "";
        if (value.length() <= max) return value;
        int end = Character.isHighSurrogate(value.charAt(max - 1)) ? max - 1 : max;
        return value.substring(0, end) + "…";
    }

    private static void shape(JsonNode node, String... fields) {
        if (node == null || !node.isObject()) throw new IllegalArgumentException("批量处理参数或脚本输出必须为对象");
        Set<String> allowed = Set.of(fields);
        node.fieldNames().forEachRemaining(field -> {
            if (!allowed.contains(field)) throw new IllegalArgumentException("批量处理结果包含未声明字段");
        });
    }

    private static JsonNode list(JsonNode object, String field, int max) {
        JsonNode value = object.path(field);
        if (value.isMissingNode()) return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        if (!value.isArray() || value.size() > max)
            throw new IllegalArgumentException(field + " 必须为数组，最多 " + max + " 项");
        return value;
    }

    private static long id(JsonNode node) {
        if (!node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() < 1)
            throw new IllegalArgumentException("目标编号必须为正整数");
        return node.longValue();
    }

    private static int page(JsonNode node) {
        if (!node.isIntegralNumber() || !node.canConvertToInt() || node.intValue() < 1)
            throw new IllegalArgumentException("页码必须为正整数");
        return node.intValue();
    }

    private static Integer integer(JsonNode object, String field) {
        JsonNode value = object.path(field);
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isIntegralNumber() || !value.canConvertToInt()) throw new IllegalArgumentException(field + " 必须为整数");
        return value.intValue();
    }

    private static String text(JsonNode object, String field) {
        JsonNode value = object.path(field);
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException(field + " 必须为文字");
        return value.textValue();
    }

    private static String requiredText(JsonNode object, String field) {
        String value = text(object, field);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少 " + field);
        return value;
    }
}
