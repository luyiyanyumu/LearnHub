package org.dyh.learnhub.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.dyh.learnhub.dto.NoteEditRequest;
import org.dyh.learnhub.service.FileStorageService;
import org.dyh.learnhub.service.FileStorageService.BatchContentBlock;
import org.dyh.learnhub.service.FileStorageService.BatchContentDifference;
import org.dyh.learnhub.service.FileStorageService.BatchContentRequest;
import org.dyh.learnhub.service.FileStorageService.BatchContentResult;
import org.dyh.learnhub.service.FileStorageService.BatchContentSnapshot;
import org.dyh.learnhub.service.NoteContentEditor;
import org.dyh.learnhub.service.NoteService;
import org.dyh.learnhub.vo.NoteEditVO;
import org.dyh.learnhub.vo.NoteVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentContentBatchTest {
    private static final String SOURCE_REVISION = "a".repeat(64);
    private static final String OLD_ARTIFACT = "b".repeat(64);
    private static final String NEW_ARTIFACT = "c".repeat(64);
    private static final String ORIGINAL = "合成笔记：旧词";
    private static final String UPDATED = "合成笔记：新词";
    private static final String PYTHON = "def run(input):\n    pass";
    private static final String SCRIPT_CHANGES = """
            {
              "notes": [{"id":1,"operations":[{"action":"replace","text":"旧词","value":"新词"}]}],
              "documents": [{"id":70,"changes":[
                {"page":2,"blockId":"block-2","action":"replace","contentType":"code","content":"print(42)","language":"python"}
              ]}]
            }
            """;

    private final NoteService notes = mock(NoteService.class);
    private final FileStorageService files = mock(FileStorageService.class);
    private final CodeExecutionService runner = mock(CodeExecutionService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final AgentContentBatch batch = new AgentContentBatch(notes, files, runner, json);

    @BeforeEach void setUp() {
        var note = new NoteVO();
        note.setId(1L);
        note.setContent(ORIGINAL);
        note.setTitle("合成笔记");
        when(notes.detail(1L)).thenReturn(note);
        when(notes.previewEdit(eq(1L), any(), anyInt())).thenAnswer(call -> {
            var request = call.<NoteEditRequest>getArgument(1);
            var edit = new NoteContentEditor().apply(ORIGINAL, request);
            return new NoteEditVO(1L, note.getTitle(), note.getContentHash(), NoteContentEditor.hash(edit.content()),
                    !ORIGINAL.equals(edit.content()), edit.changes());
        });
        when(notes.editContent(eq(1L), any(), anyInt())).thenReturn(new NoteEditVO(1L, note.getTitle(),
                note.getContentHash(), NoteContentEditor.hash(UPDATED), true, List.of()));
        when(files.readBatchContent(70L, "latest", List.of(2))).thenReturn(new BatchContentSnapshot(70, "合成资料.pdf",
                "candidate", SOURCE_REVISION, OLD_ARTIFACT,
                List.of(new BatchContentBlock(2, "block-2", "para", "print(42)", null, true))));
        var projected = new BatchContentResult(NEW_ARTIFACT,
                List.of(new BatchContentDifference(2, "block-2", "replace", "para", "code", "print(42)", "print(42)")));
        when(files.previewBatchContent(eq(70L), any())).thenReturn(projected);
        when(files.applyBatchContent(eq(70L), any())).thenReturn(projected);
        when(runner.available()).thenReturn(true);
    }

    @Test void scriptGetsOnlySelectedContentAndApprovalReusesTheStoredPlan() throws Exception {
        returns(SCRIPT_CHANGES);
        var preview = batch.prepare(selection(), null);
        assertEquals("content_batch", preview.at("/preview/kind").asText());
        assertEquals(2, preview.at("/preview/items").size());
        assertEquals("合成笔记：新词", preview.at("/preview/items/0/after").asText());
        assertEquals("candidate", preview.at("/preview/items/1/version").asText());
        assertFalse(preview.path("plan").toString().contains("def run"));
        var input = ArgumentCaptor.forClass(JsonNode.class);
        verify(runner).execute(eq(PYTHON), input.capture());
        assertEquals(ORIGINAL, input.getValue().at("/notes/0/content").asText());
        assertEquals("candidate", input.getValue().at("/documents/0/version").asText());
        assertEquals("block-2", input.getValue().at("/documents/0/blocks/0/blockId").asText());
        assertTrue(input.getValue().at("/documents/0/artifactRevision").isMissingNode());
        verify(notes, never()).editContent(anyLong(), any(), anyInt());
        verify(files, never()).applyBatchContent(anyLong(), any());

        var applied = batch.apply(json.readTree(preview.path("plan").toString()));
        assertTrue(applied.path("ok").asBoolean());
        assertEquals(1, applied.at("/noteEdits/0/noteId").asLong());
        assertEquals(70, applied.at("/fileIds/0").asLong());
        assertEquals("applied", applied.at("/items/0/status").asText());
        assertEquals("applied", applied.at("/items/1/status").asText());
        verify(runner, times(1)).execute(anyString(), any());
        var pinned = ArgumentCaptor.forClass(BatchContentRequest.class);
        verify(files).applyBatchContent(eq(70L), pinned.capture());
        assertEquals(OLD_ARTIFACT, pinned.getValue().artifactRevision());
        assertEquals(SOURCE_REVISION, pinned.getValue().sourceRevision());
    }

    @Test void staleDocumentStopsTheBatchBeforeAnyWrites() throws Exception {
        returns(SCRIPT_CHANGES);
        var preview = batch.prepare(selection(), null);
        when(files.previewBatchContent(eq(70L), any())).thenThrow(new IllegalStateException("清洗结果版本已变化"));
        var applied = batch.apply(preview.path("plan"));
        assertFalse(applied.path("ok").asBoolean());
        assertEquals("skipped", applied.at("/items/0/status").asText());
        assertEquals("failed", applied.at("/items/1/status").asText());
        assertEquals("清洗结果版本已变化", applied.at("/items/1/message").asText());
        verify(notes, never()).editContent(anyLong(), any(), anyInt());
        verify(files, never()).applyBatchContent(anyLong(), any());
    }

    @Test void writeFailureReportsCommittedTargetsAndSkipsRemainingTargets() throws Exception {
        returns(SCRIPT_CHANGES);
        var preview = batch.prepare(selection(), null);
        when(files.applyBatchContent(eq(70L), any())).thenThrow(new IllegalStateException("资料正在处理"));
        var applied = batch.apply(preview.path("plan"));
        assertFalse(applied.path("ok").asBoolean());
        assertEquals("applied", applied.at("/items/0/status").asText());
        assertEquals("failed", applied.at("/items/1/status").asText());
        assertEquals(1, applied.at("/noteEdits/0/noteId").asLong());
        assertTrue(applied.path("fileIds").isEmpty());
    }

    @Test void scriptCannotAddTargetsChangePinsOrEscapeStructuredOutput() throws Exception {
        for (String output : List.of(
                SCRIPT_CHANGES.replace("\"id\":1", "\"id\":2"),
                SCRIPT_CHANGES.replace("\"page\":2", "\"page\":3"),
                SCRIPT_CHANGES.replace("\"id\":70", "\"id\":70,\"artifactRevision\":\"invented\""),
                "{\"command\":\"unsupported\"}")) {
            returns(output);
            assertThrows(IllegalArgumentException.class, () -> batch.prepare(selection(), null));
        }
        verify(notes, never()).editContent(anyLong(), any(), anyInt());
        verify(files, never()).applyBatchContent(anyLong(), any());
    }

    @Test void dirtyDraftAndRunnerFailureDoNotProduceAWritePlan() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> batch.prepare(selection(), 1L));
        verifyNoInteractions(runner);

        when(runner.execute(anyString(), any())).thenReturn(json.readTree("""
                {"ok":false,"code":"code_timeout","error":"处理超时","stdout":"output hidden"}
                """));
        var failure = batch.prepare(selection(), null);
        assertFalse(failure.path("ok").asBoolean());
        assertTrue(failure.path("plan").isMissingNode());
        assertTrue(failure.path("stdout").isMissingNode());
    }

    @Test void unchangedTargetsDoNotCreateAWritePlan() throws Exception {
        returns("""
                {"notes":[{"id":1,"operations":[{"action":"replace","text":"旧词","value":"旧词"}]}],
                 "documents":[{"id":70,"changes":[]}]}
                """);
        var result = batch.prepare(selection(), null);
        assertTrue(result.path("ok").asBoolean());
        assertFalse(result.path("changed").asBoolean());
        assertTrue(result.path("plan").isMissingNode());
        verify(files, never()).previewBatchContent(anyLong(), any());
    }

    private void returns(String output) throws Exception {
        when(runner.execute(anyString(), any())).thenReturn(json.createObjectNode().put("ok", true)
                .set("output", json.readTree(output)));
    }

    private JsonNode selection() {
        var request = json.createObjectNode().put("source", PYTHON);
        request.putArray("note_ids").add(1);
        request.putArray("documents").addObject().put("id", 70).putArray("pages").add(2);
        return request;
    }
}
