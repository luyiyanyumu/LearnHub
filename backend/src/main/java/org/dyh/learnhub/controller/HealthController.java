package org.dyh.learnhub.controller;

import org.dyh.learnhub.common.Result;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {
    @GetMapping("/api/health")
    public ResponseEntity<Result<String>> health() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Result.ok("ok"));
    }
}
