package com.bkanent.marketing.draft;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.model.MediaImageEvidence;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

import static com.bkanent.marketing.draft.DraftImageCandidateLedger.Candidate;
import static com.bkanent.marketing.draft.DraftImageCandidateLedger.DraftRef;
import static com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;

@RestController
@RequestMapping("/marketing/draft-images")
public class DraftImageController {
    private final DraftImageCandidateLedger candidates;
    private final DraftImageSelectionService selection;
    private final MarketingDraftWorkflowService workflow;

    public DraftImageController(DraftImageCandidateLedger candidates, DraftImageSelectionService selection,
                                MarketingDraftWorkflowService workflow) {
        this.candidates = candidates;
        this.selection = selection;
        this.workflow = workflow;
    }

    @PostMapping("/batches")
    public ResponseEntity<ApiResponse<DraftImageCandidateLedger.Association>> start(@RequestBody Batch command) {
        if (command.draft() != null && command.listingId() != null) {
            throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.INVALID_ARGUMENT);
        }
        // Server-generated ID cannot attach a pre-existing independent Media task to a draft.
        var batchId = UUID.randomUUID();
        return response(command.draft() == null ? candidates.startIndependent(batchId, command.listingId())
                : candidates.startFromDraft(batchId, command.draft()));
    }

    @PostMapping("/evidence")
    public ResponseEntity<ApiResponse<Candidate>> accept(@RequestBody MediaImageEvidence evidence) {
        return response(candidates.acceptEvidence(evidence));
    }

    @GetMapping("/drafts/{draftId}/candidates")
    public ResponseEntity<ApiResponse<List<Candidate>>> candidates(@PathVariable(name = "draftId") String draftId,
            @RequestParam(name = "revision") long revision, @RequestParam(name = "contentHash") String contentHash) {
        return response(candidates.candidates(new DraftRef(draftId, revision, contentHash)));
    }

    @GetMapping("/independent-publications")
    public ResponseEntity<ApiResponse<List<ImageRef>>> independentPublications() {
        return response(selection.independentPublications());
    }

    @PostMapping("/private-publications")
    public ResponseEntity<ApiResponse<ImageRef>> publish(@RequestBody ImageRef image) {
        return response(selection.publishPrivate(image));
    }

    @PostMapping("/selections")
    public ResponseEntity<ApiResponse<ImageRef>> choose(@RequestBody Selection command) {
        return response(selection.select(command.draft(), command.image()));
    }

    @PostMapping("/selections/refresh")
    public ResponseEntity<ApiResponse<MarketingDraftWorkflowService.RefreshResult>> refresh(@RequestBody Refresh command) {
        return response(workflow.refreshImages(command.draft()));
    }

    @GetMapping("/drafts/{draftId}/selection-update")
    public ResponseEntity<ApiResponse<MarketingDraftWorkflowService.SelectionUpdate>> selectionUpdate(
            @PathVariable(name = "draftId") String draftId, @RequestParam(name = "revision") long revision,
            @RequestParam(name = "contentHash") String contentHash) {
        return response(workflow.selectionUpdate(new DraftRef(draftId, revision, contentHash)));
    }

    @GetMapping("/drafts/{draftId}/selections")
    public ResponseEntity<ApiResponse<List<ImageRef>>> selections(@PathVariable(name = "draftId") String draftId,
            @RequestParam(name = "revision") long revision, @RequestParam(name = "contentHash") String contentHash) {
        return response(selection.selected(new DraftRef(draftId, revision, contentHash)));
    }

    private static <T> ResponseEntity<ApiResponse<T>> response(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(result));
    }

    public record Batch(DraftRef draft, Long listingId) { }
    public record Selection(DraftRef draft, ImageRef image) { }
    public record Refresh(DraftRef draft) { }
}
