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

    @PutMapping(value = "/{id}/edit-requests/{requestId}", consumes = MediaType.IMAGE_PNG_VALUE)
    ResponseEntity<ApiResponse<DraftImageSelectionService.ImageRef>> edit(
            @PathVariable(name = "id") UUID id, @PathVariable(name = "requestId") String requestId,
            @RequestParam(name = "expectedVersion") long version, @RequestParam(name = "expectedHash") String hash,
            @RequestBody byte[] png) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(drafts.saveEdit(id, requestId, version, hash, png)));
    }

    @PutMapping("/{id}/restore-requests/{requestId}")
    ResponseEntity<ApiResponse<RootDerivativeDraftService.Restoration>> restore(
            @PathVariable(name = "id") UUID id, @PathVariable(name = "requestId") String requestId,
            @RequestParam(name = "replacementGrantId") UUID replacementGrant) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(drafts.restore(id, requestId, replacementGrant)));
    }

    @GetMapping("/unpublished-inventory")
    ResponseEntity<ApiResponse<RootDerivativeDraftService.PrivateDraftPage>> unpublishedInventory(
            @RequestParam(name = "after", required = false) UUID after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(drafts.unpublishedInventory(after, limit)));
    }

    @GetMapping("/published-inventory")
    ResponseEntity<ApiResponse<RootDerivativeDraftService.PublishedDraftPage>> publishedInventory(
            @RequestParam(name = "after", required = false) UUID after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(drafts.publishedInventory(after, limit)));
    }

    @GetMapping("/{id}/restoration")
    ResponseEntity<ApiResponse<RootDerivativeDraftService.Restoration>> restoration(@PathVariable(name = "id") UUID id) {
        var receipt = drafts.restoration(id);
        if (receipt == null) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(receipt));
    }

    @GetMapping("/{id}/edit-head")
    ResponseEntity<ApiResponse<DraftImageSelectionService.ImageRef>> editHead(@PathVariable(name = "id") UUID id) {
        var head = drafts.editHead(id);
        if (head == null) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(head));
    }

    @GetMapping(value = "/{id}/editions/{version}/{hash}", produces = MediaType.IMAGE_PNG_VALUE)
    ResponseEntity<byte[]> edition(@PathVariable(name = "id") UUID id, @PathVariable(name = "version") long version,
                                   @PathVariable(name = "hash") String hash) {
        return privatePng(drafts.editPng(id, version, hash));
    }

    @GetMapping("/{id}")
    ResponseEntity<ApiResponse<RootDerivativeDraftService.Draft>> get(@PathVariable(name = "id") UUID id) {
        var draft = drafts.get(id);
        if (draft == null) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(draft));
    }

    @GetMapping(value = "/{id}/image", produces = MediaType.IMAGE_PNG_VALUE)
    ResponseEntity<byte[]> png(@PathVariable(name = "id") UUID id) {
        return privatePng(drafts.png(id));
    }

    private static ResponseEntity<byte[]> privatePng(byte[] png) {
        if (png == null) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_PNG)
                .header("X-Content-Type-Options", "nosniff").body(png);
    }
}
