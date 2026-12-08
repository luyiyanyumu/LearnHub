package org.dyh.learnhub.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.dyh.learnhub.ai.ModelUsageRun;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

@Component
public class ModelUsageRequestFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        try (var scope = openOperation(request, path)) {
            chain.doFilter(request, response);
        }
    }

    private ModelUsageRun openOperation(HttpServletRequest request, String path) {
        // A long-note merge is one click split across a locate request and several section streams.
        if ("/api/ai/note-merge-section-stream".equals(path)) {
            String id = request.getHeader("X-LearnHub-Note-Merge");
            if (id != null && id.length() == 36) {
                try { return ModelUsageRun.resume(UUID.fromString(id), "融入笔记"); }
                catch (IllegalArgumentException ignored) { /* Standalone or old clients start their own operation. */ }
            }
        }
        String label = switch (path) {
            case "/api/ai/chat", "/api/ai/chat-stream" -> "智能体对话";
            case "/api/ai/note-merge-locate", "/api/ai/note-merge-stream", "/api/ai/note-merge-section-stream" -> "融入笔记";
            case "/api/knowledge/search" -> "知识库检索";
            default -> null;
        };
        return ModelUsageRun.start(label);
    }
}
