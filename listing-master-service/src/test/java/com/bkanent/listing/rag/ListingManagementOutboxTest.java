package com.bkanent.listing.rag;

import com.bkanent.listing.mapper.ListingCorrectionRecordMapper;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.common.rag.RagIndexEvent;
import com.bkanent.listing.customer.CustomerProfileVerifyClient;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.mapper.ListingPriceRecordMapper;
import com.bkanent.listing.mapper.ListingStatusRecordMapper;
import com.bkanent.listing.model.*;
import com.bkanent.listing.search.ListingKnowledgeDocumentAssembler;
import com.bkanent.listing.service.ListingCommandReceiptService;
import com.bkanent.listing.service.ListingDomainService;
import com.bkanent.listing.service.ListingSearchService;
import com.bkanent.listing.service.impl.ListingManagementServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import org.springframework.transaction.PlatformTransactionManager;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Map;

class ListingManagementOutboxTest {
    private ListingManagementServiceImpl managementService(ListingDomainService domain, ListingSearchService search,
                                                           ListingRagOutbox outbox, ListingRagIdentity identity,
                                                           CustomerProfileVerifyClient ownerVerify,
                                                           ListingCommandReceiptService receipts) {
        var audit = mock(ListingCorrectionRecordMapper.class);
        when(audit.append(anyString(), anyLong(), anyLong(), anyLong(), anyLong(), anyString(), anyString())).thenReturn(1);
        return new ListingManagementServiceImpl(domain, new ListingConverter(), search,
                new ListingKnowledgeDocumentAssembler(), outbox, identity,
                mock(ListingPriceRecordMapper.class), mock(ListingStatusRecordMapper.class),
                receipts, ownerVerify, mock(com.bkanent.listing.service.ListingAssetService.class),
                mock(com.bkanent.listing.service.ListingPrivateInfoService.class),
                mock(PlatformTransactionManager.class), audit);
    }

    @Test void everyActiveMutationLocksThenPublishesAndNeverExecutesSearchOrAgentRPC() {
        var domain = mock(ListingDomainService.class); var search = mock(ListingSearchService.class); var outbox = mock(ListingRagOutbox.class);
        var identity = mock(ListingRagIdentity.class);
        var ownerVerify = mock(CustomerProfileVerifyClient.class);
        var receipts = mock(ListingCommandReceiptService.class);
        var event = mock(RagIndexEvent.class);
        when(event.eventId()).thenReturn("index-event");
        when(outbox.publishCurrent(11L)).thenReturn(event);
        when(receipts.find(anyLong(), anyString(), anyString())).thenReturn(Optional.empty());
        when(receipts.requestHash(any())).thenReturn(new byte[32]);
        when(ownerVerify.verifyFormalOwner(eq("listing.create"),anyString(),anyString(),isNull(),isNull(),eq(55L),anyLong())).thenReturn(new CustomerProfileVerifyClient.FormalOwnerEvidence("00000000-0000-0000-0000-000000000017",Long.MAX_VALUE,17L));
        when(identity.requireReader(any())).thenReturn(new com.bkanent.common.rag.AuthRagPrincipal(7L,"ADMIN",true,true,Long.MAX_VALUE));
        var service = managementService(domain, search, outbox, identity, ownerVerify, receipts);
        var entity = new ListingEntity(); entity.setDeleted(0); entity.setId(11L); entity.setBrokerId(9L);
        entity.setOwnerCustomerId(55L);
        entity.setStatus("PENDING_REVIEW"); entity.setTitle("title"); entity.setAddress("address");
        entity.setLayout("layout"); entity.setArea(BigDecimal.ONE); entity.setTotalPrice(BigDecimal.TEN);
        when(domain.getById(11L)).thenReturn(entity);
        when(domain.save(any())).thenAnswer(call -> { ((ListingEntity)call.getArgument(0)).setId(11L); return true; });
        when(domain.update(any(ListingEntity.class), any())).thenReturn(true);
        when(domain.update(isNull(), any())).thenReturn(true);
        var request = new ListingUpsertRequest(9L, 55L, null, "title", "address", "合成小区", "440106", "layout",
                BigDecimal.ONE, BigDecimal.TEN, "floor", "decoration", "school", "traffic", "owner",
                "certificate", "certificateUrl", "contractUrl", List.of(), List.of(), List.of(),"项目","项目地址","1栋","无单元","101号");
        try (var authz = ListingAuthzScopeFixture.open(false,
                List.of("listing.create", "listing.update.own", "listing.status.update.own", "listing.assets.bind.own",
                        "listing.ocr.own", "listing.verify.own", "listing.delete.own"),
                List.of("listing.create", "listing.update.own", "listing.status.update.own", "listing.assets.bind.own",
                        "listing.ocr.own", "listing.verify.own", "listing.delete.own"),
                java.util.Map.of("BROKER",9L,"COMPANY",100L,"ORG_STORE",88L))) {
            try (var credentials = ListingRagCredentialContext.open(
                    new com.bkanent.common.rag.RagCredentialContext("test-access"))) {
        service.createListing(request);
        service.updateListing(11L, new ListingCorrectionRequest(0, Map.of("title", TextNode.valueOf("corrected"))));
        service.updateStatus(11L,new ListingStatusUpdateRequest("OFFLINE"));
        service.bindAssets(11L, new ListingCorrectionRequest(1, Map.of(
                "imageUrls", new ObjectMapper().valueToTree(List.of("image")))));
        service.recognizeOcr(11L,new ListingOcrRecognizeRequest("certificateUrl","contractUrl"));
        service.verifyAuthenticity(11L,new ListingVerifyRequest("certificate","owner","provider"));
        service.deleteListing(11L);
            }
        }
        verify(outbox,times(7)).publishCurrent(11L); verify(outbox,times(6)).lock(11L); verifyNoInteractions(search);
        var order=inOrder(outbox,domain);
        order.verify(domain).save(any()); order.verify(outbox).publishCurrent(11L);
        order.verify(outbox).lock(11L); order.verify(domain).getById(11L); order.verify(domain).update(isNull(), any()); order.verify(outbox).publishCurrent(11L);
    }
    @Test void legacyNoCredentialRPCAndToolNoContextDenyInsteadOfGuessingBroker() {
        var management=mock(com.bkanent.listing.service.ListingManagementService.class);
        var rpc=new com.bkanent.listing.rpc.ListingMasterRpcServiceImpl(management, mock(ListingRagIdentity.class), mock(ListingDomainService.class), new ListingConverter());
        assertEquals(com.bkanent.common.rag.RagErrorCode.AUTHENTICATION_FAILED,assertThrows(com.bkanent.common.rag.RagException.class,()->rpc.searchListingsByKeyword(null)).code());
        verifyNoInteractions(management);
        var facade=mock(ListingRagFacade.class); var search=new com.bkanent.listing.service.impl.ListingSearchServiceImpl(facade);
        assertThrows(com.bkanent.common.rag.RagException.class,()->search.searchByKeyword(new com.bkanent.common.model.ListingKeywordSearchRequest("keyword",null,null,null,null,null,null,5)));
        verifyNoInteractions(facade);
    }
}
