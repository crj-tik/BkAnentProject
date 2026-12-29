package com.bkanent.listing.rag;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.AuthzTransportHeaders;
import com.bkanent.common.authz.AuthzWireCodec;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.listing.ListingComparisonCreateRequest;
import com.bkanent.common.listing.ListingDataMode;
import com.bkanent.common.listing.ListingMoney;
import com.bkanent.common.listing.ListingRef;
import com.bkanent.common.listing.ListingSnapshotBatchReadItem;
import com.bkanent.common.listing.ListingSnapshotCheckItem;
import com.bkanent.common.listing.ListingSnapshotFactory;
import com.bkanent.common.listing.ListingSnapshotFacts;
import com.bkanent.common.listing.ListingSourceSnapshot;
import com.bkanent.common.listing.ListingSourceStatus;
import com.bkanent.common.listing.ListingSourceVersionRef;
import com.bkanent.listing.comparison.ListingComparisonException;
import com.bkanent.listing.comparison.ListingComparisonPdfService;
import com.bkanent.listing.comparison.ListingComparisonReportStore;
import com.bkanent.listing.comparison.ListingComparisonService;
import com.bkanent.listing.comparison.config.ListingComparisonProperties;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.controller.ListingComparisonController;
import com.bkanent.listing.source.ListingBusinessSourceService;
import com.bkanent.listing.source.FixtureListingSourceAdapter;
import com.bkanent.listing.source.ListingSourceProperties;
import com.bkanent.listing.source.ListingSourceAdapter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ListingComparisonServiceTest {
    private static final List<String> ALL_OPERATIONS = List.of(
            "listing.read", "compare.report.create", "compare.report.read.own");
    private static final List<ListingSourceSnapshot> SNAPSHOTS = List.of(
            snapshot("legacy-local", "101", "rev-101", ListingDataMode.UNKNOWN, "3200000", "100"),
            snapshot("fixture", "listing-001", "fixture-rev-1", ListingDataMode.SIMULATED, "3650000", null));

    @TempDir Path directory;
    private ListingSourceAdapter source;
    private ListingComparisonService service;
    private AtomicReference<ListingSourceStatus> sourceStatus;

    @BeforeEach
    void setUp() {
        source = mock(ListingSourceAdapter.class);
        sourceStatus = new AtomicReference<>(ListingSourceStatus.CURRENT);
        when(source.batchRead(any(), any())).thenAnswer(invocation -> {
            var request = (com.bkanent.common.listing.ListingSnapshotBatchReadRequest) invocation.getArgument(0);
            return request.refs().stream().map(ref -> {
                ListingSourceSnapshot snapshot = find(ref.listingRef());
                if (snapshot == null) return new ListingSnapshotBatchReadItem(ref.listingRef(),
                        ListingSourceStatus.NOT_ACCESSIBLE, null);
                return new ListingSnapshotBatchReadItem(ref.listingRef(), ListingSourceStatus.CURRENT, snapshot);
            }).toList();
        });
        when(source.check(any(), any())).thenAnswer(invocation -> {
            var request = (com.bkanent.common.listing.ListingSnapshotCheckRequest) invocation.getArgument(0);
            return request.refs().stream().map(ref -> new ListingSnapshotCheckItem(ref.listingRef(),
                    ref.expectedRevision(), sourceStatus.get())).toList();
        });
        var sourceService = new ListingBusinessSourceService(source);
        var properties = new ListingComparisonProperties();
        properties.setStorageDir(directory.toString());
        var store = new ListingComparisonReportStore(new ObjectMapper().findAndRegisterModules(), properties,
                new ListingComparisonPdfService());
        store.initialize();
        service = new ListingComparisonService(sourceService, store);
    }

    @Test
    void createsAndCachesVersionBoundComparisonWithUnknownModeAndYuanUnitPrice() throws IOException {
        try (AuthzRequestScope.Scope ignored = scope(ALL_OPERATIONS)) {
            var first = service.create(request());
            var second = service.create(request());

            assertEquals(first.reportId(), second.reportId());
            assertEquals("domain-parallel-v1", first.contractVersion());
            assertEquals("listing-comparison-v1", first.rulesVersion());
            assertEquals(ListingDataMode.UNKNOWN, first.dataMode());
            assertEquals("32000.00", first.rows().get(0).values().get("unitPriceCnyPerSquareMetre"));
            assertEquals("未知", first.rows().get(1).values().get("unitPriceCnyPerSquareMetre"));
            assertEquals("UNKNOWN", first.dataMode().name());
            assertEquals(2, first.sources().size());
            assertTrue(new String(service.loadPdf(first.reportId()).getContentAsByteArray(), StandardCharsets.ISO_8859_1)
                    .startsWith("%PDF-1.4"));
        }
        verify(source, times(2)).batchRead(any(), any());
        verify(source, times(3)).check(any(), any());
    }

    @Test
    void simulatedProviderCompletesSearchComparisonHistoryAndPdfWithoutLosingMode() throws IOException {
        ListingSourceProperties sourceProperties = new ListingSourceProperties();
        sourceProperties.setFixtureBrokerId(77L);
        var fixture = new FixtureListingSourceAdapter(sourceProperties);
        var business = new ListingBusinessSourceService(fixture);
        var reportProperties = new ListingComparisonProperties();
        reportProperties.setStorageDir(directory.resolve("simulated").toString());
        var reportStore = new ListingComparisonReportStore(new ObjectMapper().findAndRegisterModules(),
                reportProperties, new ListingComparisonPdfService());
        reportStore.initialize();
        var comparison = new ListingComparisonService(business, reportStore);

        try (AuthzRequestScope.Scope ignored = scope(ALL_OPERATIONS)) {
            var search = business.search(new com.bkanent.common.listing.ListingBusinessSearchRequest(
                    "domain-parallel-v1", "模拟房源", null, 10));
            assertEquals(3, search.items().size());
            assertTrue(search.items().stream().allMatch(item -> item.dataMode() == ListingDataMode.SIMULATED));
            var selected = search.items().subList(0, 2);
            var refs = selected.stream().map(item -> new ListingSourceVersionRef(item.listingRef(), item.revision())).toList();
            var snapshots = business.batchRead(new com.bkanent.common.listing.ListingSnapshotBatchReadRequest(
                    "domain-parallel-v1", refs)).items().stream().map(ListingSnapshotBatchReadItem::snapshot).toList();
            assertTrue(business.check(new com.bkanent.common.listing.ListingSnapshotCheckRequest(
                    "domain-parallel-v1", refs)).items().stream()
                    .allMatch(item -> item.status() == ListingSourceStatus.CURRENT));

            var request = new ListingComparisonCreateRequest("domain-parallel-v1", refs, true);
            var first = comparison.create(request);
            var retry = comparison.create(request);
            var history = comparison.getOwned(first.reportId());
            byte[] pdf = comparison.loadPdf(first.reportId()).getContentAsByteArray();

            assertEquals(first.reportId(), retry.reportId());
            assertEquals(ListingDataMode.SIMULATED, history.dataMode());
            assertEquals(com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CURRENT,history.freshness().state());
            assertNull(history.freshness().notice());
            assertDoesNotThrow(()->Instant.parse(history.freshness().checkedAt()));
            assertTrue(history.sources().stream().allMatch(item -> item.dataMode() == ListingDataMode.SIMULATED));
            assertEquals(snapshots.stream().map(ListingSourceSnapshot::listingRef).toList(),
                    history.sources().stream().map(ListingSourceSnapshot::listingRef).toList());
            assertTrue(new String(pdf, StandardCharsets.ISO_8859_1).startsWith("%PDF-1.4"));
            assertTrue(pdf.length > 10_000);
        }
    }

    @Test
    void changedHistoryRemainsReadableButRevokedOrUnverifiedAuthorizationBlocksBodyAndPdf() throws Exception {
        String reportId;
        try (AuthzRequestScope.Scope ignored = scope(ALL_OPERATIONS)) {
            reportId = service.create(request()).reportId();
        }

        try (AuthzRequestScope.Scope ignored = scope(ALL_OPERATIONS)) {
            sourceStatus.set(ListingSourceStatus.STALE);
            var history=service.getOwned(reportId);
            assertEquals(reportId,history.reportId());
            assertEquals("3200000",history.rows().get(0).values().get("totalPriceCny"));
            assertEquals(com.bkanent.common.listing.RecommendationSelectionSource.HistoryObservation.CHANGED,history.freshness().state());
            assertEquals(com.bkanent.common.listing.ComparisonFreshness.CHANGED_NOTICE,history.freshness().notice());
            assertDoesNotThrow(()->Instant.parse(history.freshness().checkedAt()));
            assertTrue(service.loadPdf(reportId).exists());
            // 同一个过时来源仍不能创建新报告。
            assertEquals("SOURCE_VERSION_CONFLICT",assertThrows(ListingComparisonException.class,()->service.create(request())).code());

            sourceStatus.set(ListingSourceStatus.NOT_ACCESSIBLE);
            assertEquals(AuthzErrorCode.PERMISSION_DENIED,
                    assertThrows(AuthzException.class, () -> service.getOwned(reportId)).code());

            sourceStatus.set(ListingSourceStatus.UNAVAILABLE);
            assertEquals("DEPENDENCY_UNAVAILABLE",assertThrows(com.bkanent.listing.source.ListingBusinessApiException.class,
                    ()->service.getOwned(reportId)).code());
            assertThrows(com.bkanent.listing.source.ListingBusinessApiException.class,()->service.loadPdf(reportId));
        }
    }

    @Test
    void createAndReadOperationsRemainIndependentAndFailBeforeSourceAccess() {
        try (AuthzRequestScope.Scope ignored = scope(List.of("listing.read", "compare.report.read.own"))) {
            assertEquals(AuthzErrorCode.PERMISSION_DENIED,
                    assertThrows(AuthzException.class, () -> service.create(request())).code());
        }
        verifyNoInteractions(source);
    }

    @Test
    void rejectsTwoToSixStableReferencesAndStaleExpectedVersions() {
        try (AuthzRequestScope.Scope ignored = scope(ALL_OPERATIONS)) {
            assertThrows(ListingComparisonException.class, () -> service.create(new ListingComparisonCreateRequest(
                    "domain-parallel-v1", List.of(request().refs().get(0)), true)));
            sourceStatus.set(ListingSourceStatus.STALE);
            assertEquals("SOURCE_VERSION_CONFLICT",
                    assertThrows(ListingComparisonException.class, () -> service.create(request())).code());
        }
    }

    @Test
    void signedHttpComparisonRetainsOwnerPermissionsSourceVersionsAndPdf() throws Exception {
        KeyPair authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var properties = new ListingAuthorizationProperties();
        properties.setAuthorityPublicKeys(Map.of("test-key", ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ListingComparisonController(service))
                .addFilters(new ListingAuthorizationIngressFilter(properties)).build();
        var mapper = new ObjectMapper().findAndRegisterModules();
        byte[] body = mapper.writeValueAsBytes(request());
        String createPath = "/listings/comparisons";

        var created = mvc.perform(signed(post(createPath).contentType(MediaType.APPLICATION_JSON).content(body),
                        authority, "123", "POST", createPath, body, ALL_OPERATIONS))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.dataMode").value("UNKNOWN"))
                .andReturn();
        String reportId = mapper.readTree(created.getResponse().getContentAsByteArray()).path("data").path("reportId").asText();
        assertFalse(reportId.isBlank());
        String reportPath = createPath + "/" + reportId;
        byte[] empty = new byte[0];
        mvc.perform(signed(get(reportPath), authority, "123", "GET", reportPath, empty, ALL_OPERATIONS))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.reportId").value(reportId))
                .andExpect(jsonPath("$.data.freshness.state").value("CURRENT"))
                .andExpect(jsonPath("$.data.freshness.checkedAt").isString())
                .andExpect(jsonPath("$.data.freshness.notice").doesNotExist());
        mvc.perform(signed(get(reportPath + "/pdf"), authority, "123", "GET", reportPath + "/pdf", empty, ALL_OPERATIONS))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().contentType(MediaType.APPLICATION_PDF));
        mvc.perform(signed(get(reportPath), authority, "124", "GET", reportPath, empty, ALL_OPERATIONS))
                .andExpect(status().isForbidden());
        mvc.perform(signed(get(reportPath + "/pdf"), authority, "124", "GET", reportPath + "/pdf", empty, ALL_OPERATIONS))
                .andExpect(status().isForbidden());
        mvc.perform(signed(get(reportPath), authority, "123", "GET", reportPath, empty, List.of("listing.read")))
                .andExpect(status().isForbidden());
        mvc.perform(signed(post(createPath).contentType(MediaType.APPLICATION_JSON).content(body),
                        authority, "123", "POST", createPath, body, List.of("listing.read", "compare.report.read.own")))
                .andExpect(status().isForbidden());
        sourceStatus.set(ListingSourceStatus.STALE);
        var readOnly=List.of("listing.read","compare.report.read.own");
        mvc.perform(signed(get(reportPath), authority, "123", "GET", reportPath, empty, readOnly))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.reportId").value(reportId))
                .andExpect(jsonPath("$.data.rows[0].values.totalPriceCny").value("3200000"))
                .andExpect(jsonPath("$.data.freshness.state").value("CHANGED"))
                .andExpect(jsonPath("$.data.freshness.checkedAt").isString())
                .andExpect(jsonPath("$.data.freshness.notice").value(com.bkanent.common.listing.ComparisonFreshness.CHANGED_NOTICE));
        mvc.perform(signed(get(reportPath + "/pdf"), authority, "123", "GET", reportPath + "/pdf", empty, readOnly))
                .andExpect(status().isOk());
        sourceStatus.set(ListingSourceStatus.NOT_ACCESSIBLE);
        mvc.perform(signed(get(reportPath), authority, "123", "GET", reportPath, empty, readOnly)).andExpect(status().isForbidden());
        mvc.perform(signed(get(reportPath + "/pdf"), authority, "123", "GET", reportPath + "/pdf", empty, readOnly)).andExpect(status().isForbidden());
        sourceStatus.set(ListingSourceStatus.UNAVAILABLE);
        mvc.perform(signed(get(reportPath), authority, "123", "GET", reportPath, empty, readOnly))
            .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.data").doesNotExist());
        mvc.perform(signed(get(reportPath + "/pdf"), authority, "123", "GET", reportPath + "/pdf", empty, readOnly))
            .andExpect(status().isServiceUnavailable());
    }

    private MockHttpServletRequestBuilder signed(MockHttpServletRequestBuilder request, KeyPair authority,
                                                  String actor, String method, String path, byte[] body,
                                                  List<String> operations) {
        long now = Instant.now().getEpochSecond();
        String token = "listing-http-test-token";
        String keyId = "test-key";
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String hash = AuthzCanonicalHash.bodyHash(body);
        var binding = new RequestBinding("gateway", "listing-master-service", method, path, path, List.of(),
                "listing-http-request", null, null, hash, hash, nonce, now, now + 60);
        var identities = Map.of("BROKER", 77L);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, false, operations, null,
                identities, AuthzContract.ALGORITHM, keyId, null), authority.getPrivate());
        String permissionHash = AuthzCanonicalHash.snapshotHash(snapshot);
        String requestHash = AuthzCanonicalHash.resolveRequestHash(token, binding);
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 0, permissionHash, operations,
                "listing-master-service", binding.requestId(), null, null, hash, requestHash, nonce,
                now, now + 60, now + 300, identities, AuthzContract.ALGORITHM, keyId, null), authority.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 1, 0, AuthorizationStatus.ACTIVE,
                permissionHash, now, now + 30, nonce, AuthzContract.ALGORITHM, keyId, null), authority.getPrivate());
        return request.header("Authorization", "Bearer " + token)
                .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot, context, freshness)))
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding));
    }

    private AuthzRequestScope.Scope scope(List<String> operations) {
        return ListingAuthzScopeFixture.open(false, operations, operations, Map.of("BROKER", 77L));
    }

    private ListingComparisonCreateRequest request() {
        return new ListingComparisonCreateRequest("domain-parallel-v1", SNAPSHOTS.stream()
                .map(snapshot -> new ListingSourceVersionRef(snapshot.listingRef(), snapshot.revision())).toList(), true);
    }

    private ListingSourceSnapshot find(ListingRef ref) {
        return SNAPSHOTS.stream().filter(snapshot -> snapshot.listingRef().equals(ref)).findFirst().orElse(null);
    }

    private static ListingSourceSnapshot snapshot(String system, String id, String revision, ListingDataMode mode,
                                                   String price, String area) {
        return ListingSnapshotFactory.create(new ListingRef(system, id), revision,
                Instant.parse("2026-10-27T00:00:00Z"), mode, system + "-dataset",
                new ListingSnapshotFacts("测试房源 " + id, area,
                        new ListingMoney(price, "CNY", ListingMoney.Unit.YUAN), Map.of(), List.of()));
    }
}
