package com.bkanent.marketing.draft;

import com.bkanent.common.model.ApiResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
public class DraftReviewImageController {
    private final MarketingDraftWorkflowService workflow;

    public DraftReviewImageController(MarketingDraftWorkflowService workflow) {
        this.workflow = workflow;
    }

    @GetMapping(value = "/marketing/draft-images/drafts/{contentId}/reviews/{revision}/{contentHash}/image-state",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<MarketingDraftWorkflowService.ReviewImageState>> state(
            @PathVariable(name = "contentId") String id, @PathVariable(name = "revision") long version,
            @PathVariable(name = "contentHash") String hash) {
        var state = workflow.reviewImageState(id, version, hash);
        if (state == null) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(state));
    }

    @GetMapping(value = "/marketing/draft-images/drafts/{contentId}/reviews/{revision}/{contentHash}/images/{imageId}",
            produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> get(@PathVariable(name = "contentId") String id,
                                      @PathVariable(name = "revision") long version,
                                      @PathVariable(name = "contentHash") String hash,
                                      @PathVariable(name = "imageId") UUID image) {
        byte[] png = workflow.reviewImage(id, version, hash, image);
        if (png == null) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_PNG)
                .header("X-Content-Type-Options", "nosniff").body(png);
    }
}
