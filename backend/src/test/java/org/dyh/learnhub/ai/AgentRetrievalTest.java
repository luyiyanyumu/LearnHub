package org.dyh.learnhub.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.dyh.learnhub.dto.AiChatRequest;
import org.dyh.learnhub.service.AgentSessionService;
import org.dyh.learnhub.service.GroundingService;
import org.dyh.learnhub.service.KnowledgeRetrievalService;
import org.dyh.learnhub.service.RetrievalContextService;
import org.dyh.learnhub.service.RetrievalHit;
import org.dyh.learnhub.service.SettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AgentRetrievalTest {
    @Spy ObjectMapper json = new ObjectMapper();
    @Mock KnowledgeRetrievalService retrieval;
    @Mock RetrievalContextService contexts;
    @Mock SettingsService settings;
    @Mock AgentSessionService sessions;
    @Mock DeepSeekClient client;
    @Mock ModelRouting routing;
    @Mock GroundingService grounding;
    @InjectMocks AgentService agent;

    @BeforeEach void mapper() { ReflectionTestUtils.setField(agent, "objectMapper", json); }

    @Test void retrievalEvaluationUsesSharedSearchAndDeduplicatesSourceRefs() {
        when(settings.kgInjectEnabled()).thenReturn(true);
        when(retrieval.search("q", 5, "keyword", true)).thenReturn(List.of(hit(1, 0), hit(1, 1), hit(2, 0)));
        assertEquals(List.of("note:1", "note:2"), agent.retrieveRefs("q", 5, "keyword"));
        verify(retrieval).search("q", 5, "keyword", true);
        verifyNoInteractions(contexts, client);
    }

    @Test void zeroRequestedSourcesDoesNotRetrieveOneAnyway() {
        assertTrue(agent.retrieveRefs("q", 0, "keyword").isEmpty());
        assertTrue(agent.retrieveRefs("q", -1, "keyword").isEmpty());
        verifyNoInteractions(retrieval, contexts, settings, client);
    }

    @Test void answerEvaluationReturnsOnlyContextInjectedRefsAndIncludesGlobalEvidence() {
        var context = new RetrievalContextService.Context(List.of("原文片段", "GraphRAG 全局摘要"),
                List.of(hit(3, 0)), List.of());
        when(contexts.build("整体问题", 5, "fused", true, true)).thenReturn(context);

        var evidence = agent.evidenceFor("整体问题", 5, "fused", true, true);

        assertEquals(List.of("note:3"), evidence.refs());
        assertEquals(context.text(), evidence.text());
        assertTrue(evidence.text().contains("全局摘要"));
        verifyNoInteractions(retrieval, client);
    }

    @Test void answerEvaluationKeepsWikiForGenerationButExcludesItFromGrounding() {
        String guide = "【Wiki 生成导览】没有核验的生成解释。";
        String source = "实际原文。";
        var context = new RetrievalContextService.Context(List.of(guide, source), List.of(hit(3, 0)), List.of());
        when(contexts.build("概念关系", 5, "fused", true, false)).thenReturn(context);

        var evidence = agent.evidenceFor("概念关系", 5, "fused", true, false);

        assertTrue(evidence.text().contains(guide));
        assertEquals(source, evidence.groundingText());
        assertFalse(evidence.groundingText().contains("没有核验"));
        verifyNoInteractions(retrieval, client);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modelCanAnswerDirectlyWithOrWithoutAnEditorExcerpt(boolean withNote) throws Exception {
        String question = withNote ? "用一句话概括当前段落" : "局部变量是什么？";
        String excerpt = "合成实验中记录了三次温度变化。";
        when(client.isConfigured()).thenReturn(true);
        when(sessions.ensure(null, null, question)).thenReturn("session");
        when(settings.effective(SettingsService.KEY_CHAT_PROMPT)).thenReturn("系统提示");
        when(routing.forTask(ModelRouting.TASK_CHAT)).thenReturn(
                new ModelRouting.ModelTarget("test", "test", "http://unused", "dummy", "mock", true));
        var response = new DeepSeekClient.ChatResult(json.createObjectNode().put("content", "已回答"), "stop", 1, 1, 0);
        when(client.chatFull(anyList(), anyList(), anyString(), anyString(), anyString(), anyInt(),
                anyDouble(), nullable(String.class), nullable(String.class), any(Duration.class))).thenReturn(response);
        var request = new AiChatRequest();
        request.setMessage(question);
        if (withNote) request.setNoteContext(excerpt);

        var chat = agent.chat(request);

        assertEquals("已回答", chat.getReply());
        assertTrue(chat.getRetrieved().isEmpty());
        ArgumentCaptor<List<?>> messages = ArgumentCaptor.captor();
        ArgumentCaptor<List<?>> offeredTools = ArgumentCaptor.captor();
        verify(client).chatFull(messages.capture(), offeredTools.capture(), anyString(), anyString(), anyString(), anyInt(),
                anyDouble(), nullable(String.class), nullable(String.class), any(Duration.class));
        JsonNode input = json.valueToTree(messages.getValue());
        assertEquals(question, input.get(input.size() - 1).path("content").asText());
        assertEquals(withNote, input.findValuesAsText("content").stream().anyMatch(text -> text.contains(excerpt)));
        assertTrue(json.<JsonNode>valueToTree(offeredTools.getValue()).findValuesAsText("name").contains("search_knowledge"));
        verifyNoInteractions(contexts, retrieval);
        verify(grounding, never()).check(anyString(), anyString(), anyString());
    }

    private static RetrievalHit hit(long id, int seq) {
        return new RetrievalHit("note", id, "标题", "分类", "原文", 1, seq, List.of("keyword"), List.of());
    }
}
