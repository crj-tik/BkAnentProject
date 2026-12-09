package com.bkanent.marketing.draft;

import com.bkanent.common.model.ApiResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/marketing/draft-images/derivative-drafts")
class RootDerivativeDraftController {
    private final RootDerivativeDraftService drafts;

    RootDerivativeDraftController(RootDerivativeDraftService drafts) { this.drafts = drafts; }

    @PutMapping(value = "/requests/{requestId}", consumes = MediaType.IMAGE_PNG_VALUE)
    ResponseEntity<ApiResponse<RootDerivativeDraftService.Draft>> create(
            @PathVariable(name = "requestId") String requestId, @RequestParam(name = "sourceUuid") UUID source,
            @RequestParam(name = "sourceRevision") long revision, @RequestParam(name = "sourceHash") String hash,
            @RequestParam(name = "grantId") UUID grant, @RequestParam(name = "requestedUse") String use, @RequestBody byte[] png) {
        var ref = new DraftImageSelectionService.ImageRef(source, revision, hash);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(drafts.create(requestId, ref, grant, use, png)));
    }

    @GetMapping("/{id}")
    ResponseEntity<ApiResponse<RootDerivativeDraftService.Draft>> get(@PathVariable(name = "id") UUID id) {
        var draft = drafts.get(id);
        if (draft == null) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(draft));
    }

    @GetMapping(value = "/{id}/image", produces = MediaType.IMAGE_PNG_VALUE)
    ResponseEntity<byte[]> png(@PathVariable(name = "id") UUID id) {
        var png = drafts.png(id);
        if (png == null) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_PNG)
                .header("X-Content-Type-Options", "nosniff").body(png);
    }
}
