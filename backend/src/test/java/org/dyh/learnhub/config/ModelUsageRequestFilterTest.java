package org.dyh.learnhub.config;

import org.dyh.learnhub.ai.ModelUsageRun;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ModelUsageRequestFilterTest {
    private final ModelUsageRequestFilter filter = new ModelUsageRequestFilter();

    private ModelUsageRun.Run request(String path, String mergeId) throws Exception {
        var http = new MockHttpServletRequest("POST", path);
        if (mergeId != null) http.addHeader("X-LearnHub-Note-Merge", mergeId);
        var captured = new AtomicReference<ModelUsageRun.Run>();
        filter.doFilter(http, new MockHttpServletResponse(), (req, res) -> {
            captured.set(ModelUsageRun.currentOrNew("首次调用"));
            assertEquals(captured.get(), ModelUsageRun.currentOrNew("后续调用"));
        });
        return captured.get();
    }

    @Test void onlyTheSectionsOfOneMergeShareItsUsage() throws Exception {
        var locate = request("/api/ai/note-merge-locate", null);
        assertEquals(locate, request("/api/ai/note-merge-section-stream", locate.id()));
        assertNotEquals(locate.id(), request("/api/ai/note-merge-locate", null).id());
        assertNotEquals(locate.id(), request("/api/ai/chat-stream", locate.id()).id());
        assertNotEquals(locate.id(), request("/api/ai/note-merge-section-stream", "invalid").id());
    }

    @Test void queuedWorkersInheritOneClickAndReleaseItEvenAfterFailure() throws Exception {
        try (var pool = Executors.newSingleThreadExecutor()) {
            java.util.concurrent.Callable<ModelUsageRun.Run> first;
            ModelUsageRun.Run expected;
            try (var root = ModelUsageRun.start("生成笔记")) {
                expected = ModelUsageRun.currentOrNew("大纲");
                first = ModelUsageRun.wrapCallable("子任务", () -> ModelUsageRun.currentOrNew("写一节"));
            }
            assertEquals(expected, pool.submit(first).get());
            var failed = pool.submit(ModelUsageRun.wrap("另一次操作", () -> { throw new IllegalStateException(); }));
            assertThrows(java.util.concurrent.ExecutionException.class, failed::get);
            assertNotEquals(expected.id(), pool.submit(() -> ModelUsageRun.currentOrNew("新任务")).get().id());
            assertEquals("新任务", pool.submit(() -> ModelUsageRun.currentOrNew("新任务")).get().label());
        }
    }
}
