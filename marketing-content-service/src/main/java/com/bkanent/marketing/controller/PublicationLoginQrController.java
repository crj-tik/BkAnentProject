package com.bkanent.marketing.controller;

import com.bkanent.marketing.campaign.DepartmentPublicationWorkflow;
import com.bkanent.marketing.campaign.PublicationLoginQrStore;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PublicationLoginQrController {
    private final PublicationLoginQrStore codes;
    private final DepartmentPublicationWorkflow workflow;

    public PublicationLoginQrController(PublicationLoginQrStore codes, DepartmentPublicationWorkflow workflow) {
        this.codes = codes;
        this.workflow = workflow;
    }

    @GetMapping(value = "/marketing/publication/runs/{runId}/plans/{snapshotHash}/images/{imageId}", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> image(@PathVariable(name = "runId") String runId,
                                        @PathVariable(name = "snapshotHash") String snapshotHash,
                                        @PathVariable(name = "imageId") String imageId) {
        return png(workflow.preview(runId, snapshotHash, imageId));
    }

    @GetMapping(value = "/marketing/publication/channels/{accountId}/login-qr/{reference}", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> get(@PathVariable(name = "accountId") long accountId,
                                      @PathVariable(name = "reference") String reference) {
        return png(codes.read(accountId, reference));
    }

    private static ResponseEntity<byte[]> png(byte[] png) {
        if (png == null) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.IMAGE_PNG).body(png);
    }
}
