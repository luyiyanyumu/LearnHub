package org.dyh.learnhub.controller;

import lombok.RequiredArgsConstructor;
import org.dyh.learnhub.common.Result;
import org.dyh.learnhub.service.ModelUsageService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.UUID;

@RestController
@RequestMapping("/api/model/usage")
@RequiredArgsConstructor
public class ModelUsageController {
    private final ModelUsageService usage;

    @GetMapping
    public Result<ModelUsageService.Summary> summary(@RequestParam(defaultValue = "7") int days) {
        return Result.ok(usage.summary(days));
    }

    @GetMapping("/operations")
    public Result<ModelUsageService.OperationsPage> operations(
            @RequestParam(defaultValue = "7") int days,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) String operation, @RequestParam(required = false) String model,
            @RequestParam(required = false) String profile, @RequestParam(required = false) Long beforeId,
            @RequestParam(defaultValue = "50") int limit) {
        return Result.ok(usage.operations(days, date, operation, model, profile, beforeId, limit));
    }

    @GetMapping("/calls")
    public Result<ModelUsageService.CallsPage> calls(
            @RequestParam(defaultValue = "7") int days,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) String operation, @RequestParam(required = false) String model,
            @RequestParam(required = false) String profile, @RequestParam(required = false) UUID operationId,
            @RequestParam(required = false) Long beforeId, @RequestParam(defaultValue = "50") int limit) {
        return Result.ok(usage.calls(days, date, operation, model, profile, operationId, beforeId, limit));
    }
}
