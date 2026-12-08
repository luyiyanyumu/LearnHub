package org.dyh.learnhub.controller;

import com.fasterxml.jackson.databind.JsonNode;
import org.dyh.learnhub.ai.SourceWorkspaceBridge;
import org.dyh.learnhub.common.Result;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/source-workspace")
public class SourceWorkspaceController {
    private final SourceWorkspaceBridge bridge;

    public SourceWorkspaceController(SourceWorkspaceBridge bridge) { this.bridge = bridge; }

    @GetMapping("/status")
    public Result<JsonNode> status() { return Result.ok(bridge.status()); }

    @PostMapping("/worker/poll")
    public ResponseEntity<Result<JsonNode>> poll(@RequestHeader(value = "Authorization", required = false) String token,
                                                 @RequestBody JsonNode request) {
        if (!bridge.authenticates(token)) return ResponseEntity.status(401).body(Result.error(401, "源码工作进程凭据无效"));
        try {
            return ResponseEntity.ok(Result.ok(bridge.poll(request)));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Result.error(400, invalid.getMessage()));
        } catch (IllegalStateException conflict) {
            return ResponseEntity.status(409).body(Result.error(409, conflict.getMessage()));
        }
    }

    @PostMapping("/worker/complete")
    public ResponseEntity<Result<Boolean>> complete(@RequestHeader(value = "Authorization", required = false) String token,
                                                    @RequestBody JsonNode request) {
        if (!bridge.authenticates(token)) return ResponseEntity.status(401).body(Result.error(401, "源码工作进程凭据无效"));
        try {
            return ResponseEntity.ok(Result.ok(bridge.complete(request)));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Result.error(400, invalid.getMessage()));
        }
    }
}
