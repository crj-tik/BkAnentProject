package com.bkanent.listing.controller;

import com.bkanent.common.listing.ListingComparisonCreateRequest;
import com.bkanent.common.listing.ListingDataMode;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.comparison.ListingComparisonService;
import com.bkanent.listing.comparison.model.ListingComparisonReportResponse;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.rag.ListingAuthorizationIngressFilter;
import com.bkanent.listing.rag.ListingRagBackfillService;
import com.bkanent.listing.rag.ListingRagDispatcher;
import com.bkanent.listing.rag.ListingRagFacade;
import com.bkanent.listing.rag.ListingRagGrantService;
import com.bkanent.listing.service.ListingApplicationService;
import com.bkanent.listing.service.ListingDelistService;
import com.bkanent.listing.service.ListingManagementService;
import com.bkanent.listing.service.ListingOwnerBindingService;
import com.bkanent.listing.service.ListingOwnSigningHistoryService;
import com.bkanent.listing.service.ListingSigningCancellationService;
import com.bkanent.listing.service.ListingSigningApprovalService;
import com.bkanent.listing.service.ListingSigningCurrentVersionService;
import com.bkanent.listing.service.ListingSigningPrecheckService;
import com.bkanent.listing.service.ListingSigningCollaborationService;
import com.bkanent.listing.service.ListingSigningCollaborationCorrectionService;
import com.bkanent.listing.service.ListingSigningRegistrationService;
import com.bkanent.listing.service.ListingSigningReturnService;
import com.bkanent.listing.service.ListingTransferEvidenceService;
import com.bkanent.listing.service.ListingTransferCompletionService;
import com.bkanent.listing.service.ListingTransferReviewQueueService;
import com.bkanent.listing.service.ListingViewingAppointmentService;
import com.bkanent.listing.service.ListingTemporaryAppointmentService;
import com.bkanent.listing.service.ListingAppointmentLifecycleService;
import com.bkanent.listing.source.ListingBusinessSourceService;
import com.bkanent.listing.source.ListingMarketingCandidateService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ListingComparisonControllerMappingTest {
    @Test
    void scannedControllersDoNotExposeOldMappingsAndNewRoutesDelegate() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(ControllerConfiguration.class);
            context.refresh();

            var mappings = context.getBean(RequestMappingHandlerMapping.class).getHandlerMethods();
            assertTrue(mappings.keySet().stream().flatMap(mapping -> mapping.getPatternValues().stream())
                    .noneMatch(path -> path.equals("/compare") || path.startsWith("/compare/")));
            assertTrue(mappings.entrySet().stream().anyMatch(entry -> entry.getKey().getPatternValues()
                    .contains("/listings/comparisons") && entry.getValue().getMethod().getName().equals("create")));
            assertTrue(mappings.entrySet().stream().anyMatch(entry -> entry.getKey().getPatternValues()
                    .contains("/listings/comparisons/{reportId}") && entry.getValue().getMethod().getName().equals("get")));
            assertTrue(mappings.entrySet().stream().anyMatch(entry -> entry.getKey().getPatternValues()
                    .contains("/listings/comparisons/{reportId}/pdf") && entry.getValue().getMethod().getName().equals("pdf")));
            assertTrue(mappings.entrySet().stream().anyMatch(entry -> entry.getKey().getPatternValues()
                    .contains("/listings/{id}/signing/registrations/{signingId}/cancel")
                    && entry.getValue().getBeanType() == ListingSigningCancellationController.class));
            assertTrue(mappings.entrySet().stream().anyMatch(entry -> entry.getKey().getPatternValues()
                    .contains("/listings/{id}/signing/registrations/{signingId}")
                    && entry.getValue().getBeanType() == ListingSigningCurrentVersionController.class));
            assertTrue(mappings.entrySet().stream().anyMatch(entry -> entry.getKey().getPatternValues()
                    .contains("/listings/{id}/signing/registrations")
                    && entry.getValue().getBeanType() == ListingOwnSigningHistoryController.class));
            assertTrue(mappings.entrySet().stream().anyMatch(entry -> entry.getKey().getPatternValues()
                    .contains("/listings/{id}/temporary-viewing-appointments")
                    && entry.getValue().getBeanType() == ListingTemporaryAppointmentController.class));
            for (String action : List.of("return", "resubmit")) {
                assertTrue(mappings.entrySet().stream().anyMatch(entry -> entry.getKey().getPatternValues()
                        .contains("/listings/{id}/signing/registrations/{signingId}/" + action)
                        && entry.getValue().getBeanType() == ListingSigningRevisionController.class));
            }

            // 新佣金控制器仍在同一真实扫描范围内，七条路径每条只注册一种明确方法。
            var commissionRoutes=Map.of(
                    "/listings/commissions/mine/v1","GET",
                    "/listings/commissions/issues/store/v1","GET",
                    "/listings/commissions/mine/months/{month}/v1","GET",
                    "/listings/commissions/{commissionId}/v1","GET",
                    "/listings/commissions/{commissionId}/confirm/v1","POST",
                    "/listings/commissions/{commissionId}/issue/v1","POST",
                    "/listings/commissions/{commissionId}/review-issue/v1","POST");
            for(var route:commissionRoutes.entrySet()){
                var actual=mappings.entrySet().stream().filter(e->e.getKey().getPatternValues().contains(route.getKey())).toList();
                assertEquals(1,actual.size(),route.getKey());
                assertEquals(ListingCommissionController.class,actual.get(0).getValue().getBeanType());
                assertEquals(java.util.Set.of(org.springframework.web.bind.annotation.RequestMethod.valueOf(route.getValue())),
                        actual.get(0).getKey().getMethodsCondition().getMethods());
            }
            assertEquals(7,mappings.values().stream().filter(handler->handler.getBeanType()==ListingCommissionController.class).count());

            var rateRoutes=Map.of(
                    "/listings/{listingId}/signing/fee-rates/{sourceKind}/{sourceId}/v1","GET",
                    "/listings/{listingId}/signing/fee-rates/{sourceKind}/{sourceId}/{side}/request/v1","POST",
                    "/listings/commission-rate-reviews/store/v1","GET",
                    "/listings/commission-rate-reviews/{proposalId}/v1","GET",
                    "/listings/commission-rate-reviews/{proposalId}/review/v1","POST",
                    "/listings/commission-rate-reviews/supervisor/v1","GET",
                    "/listings/commission-rate-reviews/{proposalId}/supervisor/v1","GET",
                    "/listings/commission-rate-reviews/{proposalId}/supervisor-review/v1","POST");
            for(var route:rateRoutes.entrySet()){
                var actual=mappings.entrySet().stream().filter(e->e.getKey().getPatternValues().contains(route.getKey())).toList();
                assertEquals(1,actual.size(),route.getKey());
                assertEquals(ListingCommissionRateController.class,actual.get(0).getValue().getBeanType());
                assertEquals(java.util.Set.of(org.springframework.web.bind.annotation.RequestMethod.valueOf(route.getValue())),
                        actual.get(0).getKey().getMethodsCondition().getMethods());
            }
            assertEquals(8,mappings.values().stream().filter(handler->handler.getBeanType()==ListingCommissionRateController.class).count());
            var refundRoutes=Map.ofEntries(
                    Map.entry("/listings/commissions/{commissionId}/refunds/v1","GET"),
                    Map.entry("/listings/commissions/{commissionId}/refunds/requests/v1","POST"),
                    Map.entry("/listings/commission-refunds/mine/v1","GET"),
                    Map.entry("/listings/commission-refunds/store/v1","GET"),
                    Map.entry("/listings/commission-refunds/{refundRequestId}/v1","GET"),
                    Map.entry("/listings/commission-refunds/{refundRequestId}/store/v1","GET"),
                    Map.entry("/listings/commission-refunds/{refundRequestId}/decision/v1","POST"),
                    Map.entry("/listings/commission-refunds/{refundRequestId}/actual/v1","POST"));
            for(var route:refundRoutes.entrySet()){
                var actual=mappings.entrySet().stream().filter(e->e.getKey().getPatternValues().contains(route.getKey())).toList();
                assertEquals(1,actual.size(),route.getKey());assertEquals(ListingCommissionRefundController.class,actual.get(0).getValue().getBeanType());
                assertEquals(java.util.Set.of(org.springframework.web.bind.annotation.RequestMethod.valueOf(route.getValue())),actual.get(0).getKey().getMethodsCondition().getMethods());
            }
            assertEquals(8,mappings.values().stream().filter(h->h.getBeanType()==ListingCommissionRefundController.class).count());
            var service = context.getBean(ListingComparisonService.class);
            var report = new ListingComparisonReportResponse("report-1", "domain-parallel-v1",
                    "listing-comparison-v1", Instant.parse("2026-10-27T00:00:00Z"), ListingDataMode.UNKNOWN,
                    List.of(), List.of(), List.of(), "table", "conclusion", "/listings/comparisons/report-1/pdf");
            when(service.create(any(ListingComparisonCreateRequest.class))).thenReturn(report);
            when(service.getOwned("report-1")).thenReturn(report);
            when(service.loadPdf("report-1")).thenReturn(new ByteArrayResource("%PDF-1.4".getBytes(StandardCharsets.US_ASCII)));
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            var commission=context.getBean(com.bkanent.listing.service.ListingCommissionService.class);
            when(commission.mine(12,null,null)).thenReturn(new com.bkanent.listing.service.ListingCommissionService.Page(List.of(),null));
            mvc.perform(get("/listings/commissions/mine/v1").param("limit","12"))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                    .andExpect(jsonPath("$.data.items").isArray());
            verify(commission).mine(12,null,null);
            var history = context.getBean(ListingOwnSigningHistoryService.class);
            when(history.page(11, null, 12)).thenReturn(new ListingOwnSigningHistoryService.Page(List.of(), null));
            mvc.perform(get("/listings/11/signing/registrations").param("limit", "12"))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.data.items").isArray());
            verify(history).page(11, null, 12);

            mvc.perform(get("/compare/listings").param("listingIds", "1,2")).andExpect(status().isNotFound());
            mvc.perform(get("/compare/reports").param("listingIds", "1,2")).andExpect(status().isNotFound());
            mvc.perform(post("/listings/comparisons").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"contractVersion\":\"domain-parallel-v1\",\"refs\":[],\"includeConclusion\":true}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.reportId").value("report-1"));
            mvc.perform(get("/listings/comparisons/report-1"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.reportId").value("report-1"));
            mvc.perform(get("/listings/comparisons/report-1/pdf"))
                    .andExpect(status().isOk()).andExpect(content().contentType(MediaType.APPLICATION_PDF))
                    .andExpect(content().bytes("%PDF-1.4".getBytes(StandardCharsets.US_ASCII)));
            verify(service).create(any(ListingComparisonCreateRequest.class));
            verify(service).getOwned("report-1");
            verify(service).loadPdf("report-1");
        }
    }

    @Test
    void signedListingIngressRejectsUnsignedComparisonRequests() throws Exception {
        var service = mock(ListingComparisonService.class);
        var properties = new ListingAuthorizationProperties();
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        properties.setAuthorityPublicKeys(Map.of("test-key", ServiceIdentityCrypto.encodePublicKey(key.getPublic())));
        var mvc = MockMvcBuilders.standaloneSetup(new ListingComparisonController(service))
                .addFilters(new ListingAuthorizationIngressFilter(properties)).build();

        mvc.perform(post("/listings/comparisons").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/listings/comparisons/report-1")).andExpect(status().isUnauthorized());
        mvc.perform(get("/listings/comparisons/report-1/pdf")).andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Configuration
    @EnableWebMvc
    @ComponentScan(basePackageClasses = ListingComparisonController.class, useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.ANNOTATION, classes = RestController.class))
    static class ControllerConfiguration {
        // 控制器扫描测试只验证路径；真实出站事务另由签名业务入口集成测试验证。
        @Bean com.bkanent.listing.service.ListingSalesEventOutbox salesEventOutbox() { return mock(com.bkanent.listing.service.ListingSalesEventOutbox.class); }
        @Bean ListingComparisonService comparisonService() { return mock(ListingComparisonService.class); }
        @Bean com.bkanent.listing.service.ListingCommissionRefundService commissionRefundService(){return mock(com.bkanent.listing.service.ListingCommissionRefundService.class);}
        @Bean com.bkanent.listing.service.ListingCommissionRateService commissionRateService(){return mock(com.bkanent.listing.service.ListingCommissionRateService.class);}
        @Bean com.bkanent.listing.service.ListingCommissionService commissionService() { return mock(com.bkanent.listing.service.ListingCommissionService.class); }
        @Bean ListingBusinessSourceService businessSourceService() { return mock(ListingBusinessSourceService.class); }
        @Bean ListingMarketingCandidateService marketingCandidateService() { return mock(ListingMarketingCandidateService.class); }
        @Bean ListingManagementService managementService() { return mock(ListingManagementService.class); }
        @Bean ListingApplicationService applicationService() { return mock(ListingApplicationService.class); }
        @Bean ListingDelistService delistService() { return mock(ListingDelistService.class); }
        @Bean ListingSigningCollaborationService signingCollaboration() { return mock(ListingSigningCollaborationService.class); }
        @Bean ListingSigningCollaborationCorrectionService signingCorrections() { return mock(ListingSigningCollaborationCorrectionService.class); }
        @Bean ListingSigningPrecheckService signingPrecheck() { return mock(ListingSigningPrecheckService.class); }
        @Bean ListingSigningRegistrationService signingRegistration() { return mock(ListingSigningRegistrationService.class); }
        @Bean ListingSigningCancellationService signingCancellation() { return mock(ListingSigningCancellationService.class); }
        @Bean ListingSigningReturnService signingReturn() { return mock(ListingSigningReturnService.class); }
        @Bean ListingOwnSigningHistoryService ownSigningHistory() { return mock(ListingOwnSigningHistoryService.class); }
        @Bean ListingSigningCurrentVersionService signingVersion() { return mock(ListingSigningCurrentVersionService.class); }
        @Bean ListingViewingAppointmentService viewingAppointments() { return mock(ListingViewingAppointmentService.class); }
        @Bean ListingAppointmentLifecycleService appointmentLifecycle() { return mock(ListingAppointmentLifecycleService.class); }
        @Bean ListingTemporaryAppointmentService temporaryAppointments() { return mock(ListingTemporaryAppointmentService.class); }
        @Bean ListingSigningApprovalService signingApproval() { return mock(ListingSigningApprovalService.class); }
        @Bean ListingTransferEvidenceService transferEvidence() { return mock(ListingTransferEvidenceService.class); }
        @Bean ListingTransferCompletionService transferCompletion() { return mock(ListingTransferCompletionService.class); }
        @Bean ListingTransferReviewQueueService transferQueue() { return mock(ListingTransferReviewQueueService.class); }
        @Bean ListingOwnerBindingService ownerBindingService() { return mock(ListingOwnerBindingService.class); }
        @Bean ListingRagFacade ragFacade() { return mock(ListingRagFacade.class); }
        @Bean ListingRagGrantService ragGrants() { return mock(ListingRagGrantService.class); }
        @Bean ListingRagBackfillService ragBackfill() { return mock(ListingRagBackfillService.class); }
        @Bean ListingRagDispatcher ragDispatcher() { return mock(ListingRagDispatcher.class); }
    }
}
