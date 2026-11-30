package com.bkanent.listing.controller;

import com.bkanent.listing.model.ListingStatusUpdateRequest;
import com.bkanent.listing.service.ListingApprovalRequiredException;
import com.bkanent.listing.service.ListingManagementService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ListingStatusApprovalGuardHttpTest {
    @Test
    void legacyListingRequestReportsApprovalRequiredAsConflict() throws Exception {
        var service = mock(ListingManagementService.class);
        when(service.updateStatus(11L, new ListingStatusUpdateRequest("ON_SALE")))
                .thenThrow(new ListingApprovalRequiredException());
        MockMvcBuilders.standaloneSetup(new ListingController(service))
                .setControllerAdvice(new ListingRagExceptionHandler()).build()
                .perform(put("/listings/11/status").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ON_SALE\"}"))
                .andExpect(status().isConflict())
                .andExpect(content().json("""
                        {"success":false,"code":"LISTING_APPROVAL_REQUIRED","message":"LISTING_APPROVAL_REQUIRED","data":null}
                        """, true));
    }
}
