package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingTransferEvidenceService;
import com.bkanent.listing.service.ListingTransferAttachments;
import com.bkanent.listing.service.ListingTransferHistory;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/listings/{id}/signing/registrations/{signingId}/transfer-submissions")
public class ListingTransferEvidenceController {
    private final ListingTransferEvidenceService service;

    public ListingTransferEvidenceController(ListingTransferEvidenceService service) { this.service = service; }

    @PostMapping
    public ResponseEntity<ApiResponse<ListingTransferEvidenceService.Receipt>> submit(
            @PathVariable(name = "id") long listing, @PathVariable(name = "signingId") UUID signing,
            @RequestBody ListingTransferEvidenceService.Submission submission) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.submit(listing, signing, submission)));
    }

    // 独立路径保证混部时旧实例明确拒绝，不把补正静默转成普通补件。
    @PostMapping("/correct-returned")
    public ResponseEntity<ApiResponse<ListingTransferEvidenceService.Receipt>> correctReturned(
            @PathVariable(name = "id") long listing, @PathVariable(name = "signingId") UUID signing,
            @RequestBody ListingTransferEvidenceService.Submission submission) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(service.correctReturned(listing, signing, submission)));
    }

    @PostMapping("/attachments/chunks")
    public ResponseEntity<ApiResponse<ListingTransferAttachments.UploadReceipt>> upload(
            @PathVariable("id") long listing,@PathVariable("signingId") UUID signing,@RequestBody ListingTransferAttachments.Upload in){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.upload(listing,signing,in)));
    }
    @PostMapping("/attachments/{attachmentId}/discard")
    public ResponseEntity<Void> discard(@PathVariable("id") long listing,@PathVariable("signingId") UUID signing,@PathVariable("attachmentId") UUID attachment){
        service.discard(listing,signing,attachment);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
    @GetMapping("/history")
    public ResponseEntity<ApiResponse<ListingTransferHistory.History>> history(@PathVariable("id") long listing,@PathVariable("signingId") UUID signing){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.history(listing,signing)));
    }
    @GetMapping("/{submissionId}/attachments/{attachmentId}")
    public ResponseEntity<byte[]> original(@PathVariable("id") long listing,@PathVariable("signingId") UUID signing,
        @PathVariable("submissionId") UUID submission,@PathVariable("attachmentId") UUID attachment){
        return download(service.original(listing,signing,submission,attachment));
    }
    static ResponseEntity<byte[]> download(ListingTransferAttachments.Original item){
        var m=item.metadata();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType(m.contentType())).contentLength(m.totalBytes())
                .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(m.fileName(),StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options","nosniff").body(item.content());
    }

    @GetMapping("/current")
    public ResponseEntity<ApiResponse<ListingTransferEvidenceService.Current>> current(
            @PathVariable(name = "id") long listing, @PathVariable(name = "signingId") UUID signing) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.current(listing, signing)));
    }
}
