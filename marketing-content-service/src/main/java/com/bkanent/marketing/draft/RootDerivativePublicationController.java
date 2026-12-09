package com.bkanent.marketing.draft;

import com.bkanent.common.model.ApiResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/marketing/draft-images/derivative-publications")
class RootDerivativePublicationController {
    private final RootDerivativePublicationService publications;

    RootDerivativePublicationController(RootDerivativePublicationService publications) { this.publications = publications; }

    @PutMapping("/{id}")
    ResponseEntity<ApiResponse<RootDerivativePublicationService.Published>> publish(
            @PathVariable(name = "id") UUID id, @RequestBody Confirm command) {
        return ok(publications.publish(id, command.version(), command.contentHash(), command.title()));
    }

    @GetMapping("/withdrawal-impacts")
    ResponseEntity<ApiResponse<RootDerivativePublicationService.WithdrawalPage>> ownWithdrawalImpacts(
            @RequestParam(name = "after", required = false) UUID after,
            @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ok(publications.ownWithdrawalImpacts(after, limit));
    }

    @GetMapping("/sources/{source}")
    ResponseEntity<ApiResponse<List<RootDerivativePublicationService.Published>>> list(
            @PathVariable(name = "source") UUID source, @RequestParam(name = "after", required = false) UUID after,
            @RequestParam(name = "limit", defaultValue = "50") int limit) {
        return ok(publications.list(source, after, limit));
    }

    @GetMapping(value = "/sources/{source}/previews/{previewRef}", produces = MediaType.IMAGE_PNG_VALUE)
    ResponseEntity<byte[]> preview(@PathVariable(name = "source") UUID source, @PathVariable(name = "previewRef") UUID previewRef) {
        var png = publications.preview(source, previewRef);
        if (png == null) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_PNG)
                .header("X-Content-Type-Options", "nosniff").body(png);
    }

    private static <T> ResponseEntity<ApiResponse<T>> ok(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(result));
    }

    public record Confirm(long version, String contentHash, String title) { }
}
