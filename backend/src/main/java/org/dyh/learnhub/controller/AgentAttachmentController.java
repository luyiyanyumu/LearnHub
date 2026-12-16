package org.dyh.learnhub.controller;

import lombok.RequiredArgsConstructor;
import org.dyh.learnhub.common.Result;
import org.dyh.learnhub.service.AgentAttachmentService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequiredArgsConstructor
public class AgentAttachmentController {
    private final AgentAttachmentService attachments;

    @PostMapping(value = "/api/ai/attachments/prepare", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<AgentAttachmentService.Prepared> prepare(@RequestParam("file") MultipartFile file) {
        return Result.ok(attachments.prepare(file));
    }
}
