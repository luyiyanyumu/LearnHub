package org.dyh.learnhub.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.dyh.learnhub.controller.SourceWorkspaceController;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class SourceWorkspaceBridgeTest {
    private static final String TOKEN = "test-source-workspace-token-not-a-real-secret";
    private static final String WORKER = "07ec99a2-f8ed-4650-b470-606909ad06aa";
    private static final String OTHER = "298daa88-ff88-467e-b684-9b994d1a598b";
    private static final String HEAD = "a".repeat(40);
    private static final String PATCH = "synthetic diff";
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicLong clock = new AtomicLong();
    private final SourceWorkspaceBridge bridge =
            new SourceWorkspaceBridge(json, TOKEN, clock::get, Duration.ofSeconds(3));

    @Test void tokenIsRequiredAndStatusOnlyShowsTheConnectedWorkspace() {
        var controller = new SourceWorkspaceController(bridge);
        assertEquals(401, controller.poll("Bearer incorrect-token", hello(WORKER)).getStatusCode().value());
        assertEquals(401, controller.complete(null, json.createObjectNode()).getStatusCode().value());
        assertFalse(bridge.status().path("available").asBoolean());
        assertTrue(bridge.status().path("configured").asBoolean());
        assertEquals(200, controller.poll("Bearer " + TOKEN, hello(WORKER)).getStatusCode().value());
        assertEquals("synthetic-worktree", bridge.status().path("workspace").asText());
        assertEquals("powershell", bridge.status().at("/shells/0").asText());
        assertFalse(bridge.status().toString().contains(TOKEN));
        assertEquals(409, controller.poll("Bearer " + TOKEN, hello(OTHER)).getStatusCode().value());
        clock.set(Duration.ofSeconds(16).toNanos());
        assertFalse(bridge.status().path("available").asBoolean());
        assertEquals(200, controller.poll("Bearer " + TOKEN, hello(OTHER)).getStatusCode().value());
        assertEquals(OTHER, bridge.status().path("workerId").asText());
    }

    @Test void readJobCanOnlyBeClaimedAndCompletedByTheBoundWorker() throws Exception {
        bridge.poll(hello(WORKER));
        var request = json.createObjectNode().put("path", "frontend/src/layout/AppLayout.vue").put("start", 90);
        var result = CompletableFuture.supplyAsync(() -> bridge.execute("read", request, WORKER));
        var job = waitForJob(bridge, WORKER);
        assertEquals("read", job.path("operation").asText());
        assertEquals(request, job.path("payload"));
        assertNull(bridge.poll(hello(WORKER)));
        var response = json.createObjectNode().put("ok", true).put("text", "synthetic source");
        assertFalse(bridge.complete(reply(OTHER, job, response)));
        assertFalse(result.isDone());
        assertTrue(bridge.complete(reply(WORKER, job, response)));
        var output = result.get(1, TimeUnit.SECONDS);
        assertEquals("synthetic source", output.path("text").asText());
        assertEquals(WORKER, output.path("workerId").asText());
        assertEquals("synthetic-worktree", output.path("workspace").asText());
        assertFalse(bridge.complete(reply(WORKER, job, response)));
    }

    @Test void writeJobsRequireTheReviewedWorkerAndGitHead() throws Exception {
        bridge.poll(hello(WORKER));
        var payload = json.createObjectNode().put("patch", PATCH).put("head", HEAD);
        payload.putObject("fingerprints").put("backend/pom.xml", "a".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> bridge.execute("apply", payload, null));
        assertThrows(IllegalStateException.class, () -> bridge.execute("apply", payload, OTHER));
        var changed = payload.deepCopy().put("head", "b".repeat(40));
        assertThrows(IllegalStateException.class, () -> bridge.execute("apply", changed, WORKER));
        assertNull(bridge.poll(hello(WORKER)));

        var result = CompletableFuture.supplyAsync(() -> bridge.execute("apply", payload, WORKER));
        var job = waitForJob(bridge, WORKER);
        assertEquals("apply", job.path("operation").asText());
        assertEquals(payload, job.path("payload"));
        var receipt = json.createObjectNode().put("ok", true);
        receipt.putArray("files").add("backend/pom.xml");
        assertTrue(bridge.complete(reply(WORKER, job, receipt)));
        assertEquals("backend/pom.xml", result.get(1, TimeUnit.SECONDS).at("/files/0").asText());
    }

    @Test void terminalAcceptsOnlyAvailableShellAndFixedReadOperations() throws Exception {
        bridge.poll(hello(WORKER));
        var payload = json.createObjectNode().put("shell", "powershell").put("operation", "status");
        assertThrows(IllegalArgumentException.class, () -> bridge.execute("terminal", payload.deepCopy().put("command", "extra"), null));
        assertThrows(IllegalArgumentException.class, () -> bridge.execute("terminal", payload.deepCopy().put("operation", "reset"), null));
        assertThrows(IllegalArgumentException.class, () -> bridge.execute("terminal", payload.deepCopy().put("shell", "bash"), null));
        assertNull(bridge.poll(hello(WORKER)));
        var result = CompletableFuture.supplyAsync(() -> bridge.execute("terminal", payload, null));
        var job = waitForJob(bridge, WORKER);
        assertEquals(payload, job.path("payload"));
        assertTrue(bridge.complete(reply(WORKER, job, json.createObjectNode().put("ok", true).put("output", "clean"))));
        assertEquals("clean", result.get(1, TimeUnit.SECONDS).path("output").asText());
    }

    @Test void timeoutAfterDeliveryReportsUncertaintyAndDoesNotRequeue() throws Exception {
        var shortBridge = new SourceWorkspaceBridge(json, TOKEN, clock::get, Duration.ofMillis(500));
        shortBridge.poll(hello(WORKER));
        var payload = json.createObjectNode().put("patch", PATCH).put("head", HEAD);
        payload.putObject("fingerprints").put("backend/pom.xml", "a".repeat(64));
        var result = CompletableFuture.supplyAsync(() -> shortBridge.execute("apply", payload, WORKER));
        var delivered = waitForJob(shortBridge, WORKER);
        assertNotNull(delivered);
        var failure = assertThrows(ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS));
        assertTrue(failure.getCause().getMessage().contains("写入回执未返回"));
        assertNull(shortBridge.poll(hello(WORKER)));
        assertFalse(shortBridge.complete(reply(WORKER, delivered, json.createObjectNode().put("ok", true))));
    }

    private ObjectNode waitForJob(SourceWorkspaceBridge target, String id) throws InterruptedException {
        for (int attempt = 0; attempt < 50; attempt++) {
            var job = target.poll(hello(id));
            if (job != null) return job;
            Thread.sleep(5);
        }
        throw new AssertionError("worker did not receive a synthetic job");
    }

    private ObjectNode hello(String id) {
        var request = json.createObjectNode().put("workerId", id).put("head", HEAD).put("workspace", "synthetic-worktree");
        request.putArray("shells").add("powershell").add("cmd");
        return request;
    }

    private ObjectNode reply(String id, ObjectNode job, ObjectNode output) {
        var request = json.createObjectNode().put("workerId", id).put("jobId", job.path("jobId").asText());
        request.set("result", output);
        return request;
    }
}
