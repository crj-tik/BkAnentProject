package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.listing.service.ListingSigningCollaborationService;
import com.bkanent.listing.service.ListingSigningRegistrationService;
import com.bkanent.listing.service.ListingSigningWaitlist;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/listings/{id}/signing")
@ConditionalOnProperty(name=ListingSigningWaitlist.SWITCH,havingValue="true")
public class ListingSigningWaitlistController {
    private final ListingSigningWaitlist waitlist;
    private final ListingSigningRegistrationService single;
    private final ListingSigningCollaborationService dual;
    public ListingSigningWaitlistController(ListingSigningWaitlist waitlist,ListingSigningRegistrationService single,ListingSigningCollaborationService dual){
        this.waitlist=waitlist;this.single=single;this.dual=dual;
    }
    @PostMapping("/drafts/{draftId}/waitlist")
    public ResponseEntity<ApiResponse<ListingSigningWaitlist.Receipt>> single(@PathVariable(name="id") long listing,
            @PathVariable(name="draftId") UUID draft,@RequestBody ListingSigningWaitlist.Admission input){
        return result(single.enqueueWaitlist(listing,draft,input));
    }
    @PostMapping("/collaborations/{collaborationId}/waitlist")
    public ResponseEntity<ApiResponse<ListingSigningWaitlist.Receipt>> dual(@PathVariable(name="id") long listing,
            @PathVariable(name="collaborationId") UUID collaboration,@RequestBody ListingSigningWaitlist.Admission input){
        return result(dual.enqueueWaitlist(listing,collaboration,input));
    }
    @GetMapping("/waitlist/{orderId}")
    public ResponseEntity<ApiResponse<ListingSigningWaitlist.Receipt>> read(@PathVariable(name="id") long listing,@PathVariable(name="orderId") UUID order){
        return result(waitlist.read(listing,order));
    }
    @PostMapping("/waitlist/{orderId}/withdraw")
    public ResponseEntity<ApiResponse<ListingSigningWaitlist.Receipt>> withdraw(@PathVariable(name="id") long listing,
           @PathVariable(name="orderId") UUID order,@RequestBody ListingSigningWaitlist.Change input){
        return result(waitlist.withdraw(listing,order,input));
    }
    @PostMapping("/waitlist/{orderId}/confirm")
    public ResponseEntity<ApiResponse<ListingSigningWaitlist.Receipt>> confirm(@PathVariable(name="id") long listing,
           @PathVariable(name="orderId") UUID order,@RequestBody ListingSigningWaitlist.Change input){
        return result(waitlist.confirm(listing,order,input));
    }
    private static ResponseEntity<ApiResponse<ListingSigningWaitlist.Receipt>> result(ListingSigningWaitlist.Receipt actual){
        // 满员有持久原拒绝回执，但没有候补 ID，不编造后备位置。
        return ResponseEntity.status("WAITLIST_FULL".equals(actual.status())?409:200).cacheControl(CacheControl.noStore()).body(ApiResponse.ok(actual));
    }
}
