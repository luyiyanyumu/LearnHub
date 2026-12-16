package org.dyh.learnhub.controller;

import lombok.RequiredArgsConstructor;
import org.dyh.learnhub.common.Result;
import org.dyh.learnhub.service.NoteSelectionService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** One stateless text transformation. No session, note lookup, tools or writes. */
@RestController
@RequiredArgsConstructor
public class NoteSelectionController {
    private final NoteSelectionService service;

    public record Selection(String action, String text, String targetLang) {}

    @PostMapping("/api/ai/note-selection")
    public Result<NoteSelectionService.Preview> preview(@RequestBody Selection input) {
        try {
            return Result.ok(service.preview(input.action(), input.text(), input.targetLang()));
        } catch (IllegalStateException e) {
            return Result.error(502, e.getMessage());
        }
    }
}
