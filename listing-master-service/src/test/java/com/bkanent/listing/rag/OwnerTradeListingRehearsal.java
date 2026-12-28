package com.bkanent.listing.rag;

import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import java.security.PublicKey;
import java.util.UUID;

/** 测试专用：真实 Listing 原交易 H2 与业务服务，仍由原审核入口产生作废事实。 */
public final class OwnerTradeListingRehearsal implements AutoCloseable {
    private final ListingSigningRegistrationTest fixture;
    private final ListingBusinessSourceRpcService rpc;
    private final UUID signingId,completionId;

    OwnerTradeListingRehearsal(ListingSigningRegistrationTest fixture, ListingBusinessSourceRpcService rpc,
            UUID signingId, UUID completionId) {
        this.fixture=fixture;this.rpc=rpc;this.signingId=signingId;this.completionId=completionId;
    }

    public static OwnerTradeListingRehearsal open(String authorityKeyId, PublicKey authority, String secret,
            UUID sellerAttestation,long sellerRevision) throws Exception {
        var fixture=new ListingSigningRegistrationTest();
        fixture.setUp();
        try {
            fixture.createApplications();fixture.registrationSetup();fixture.setupSigning();
            return fixture.ownerTradeBridge(authorityKeyId,authority,secret,sellerAttestation,sellerRevision);
        } catch (Exception | AssertionError failure) { fixture.close(); throw failure; }
    }

    public ListingBusinessSourceRpcService rpc() { return rpc; }
    public UUID signingId() { return signingId; }
    public UUID completionId() { return completionId; }
    public void voidCompletion() throws Exception { fixture.voidOwnerTradeBridge(signingId,completionId); }
    @Override public void close() { fixture.close(); }
}
