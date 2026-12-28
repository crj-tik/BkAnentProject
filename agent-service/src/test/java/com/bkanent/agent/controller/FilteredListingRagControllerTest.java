package com.bkanent.agent.controller;

import com.bkanent.agent.milvus.listing.ListingMilvusService;
import com.bkanent.agent.security.AgentPrincipalContext;
import com.bkanent.agent.service.AgentPermissionService;
import com.bkanent.common.rag.*;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FilteredListingRagControllerTest {
    @Test void principalAndPermissionAreCheckedBeforeDispatchAndErrorsStayClosed() {
        var principal = mock(AgentPrincipalContext.class);
        var permissions = mock(AgentPermissionService.class);
        var service = mock(ListingMilvusService.class);
        var entry = new FilteredListingController(principal, permissions, service);
        when(principal.userId()).thenReturn("7");
        var request = RagSearchRequest.defaults("id", "listing.knowledge", "滨江");
        doThrow(new IllegalStateException("denied")).doNothing().when(permissions)
                .assertPermission("7", "agent.rag.listing.query", "listing rag query");
        assertFalse(entry.query(request).success());
        verifyNoInteractions(service);
        when(service.queryFiltered(eq(request), eq("7"), isNull())).thenThrow(new RagException(RagErrorCode.FORBIDDEN));
        assertEquals("FORBIDDEN", entry.query(request).code());
        verify(service).queryFiltered(eq(request), eq("7"), isNull());
    }
}
