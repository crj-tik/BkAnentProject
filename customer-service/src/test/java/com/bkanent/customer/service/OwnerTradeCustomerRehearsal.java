package com.bkanent.customer.service;

import com.bkanent.common.rpc.CustomerProfileVerifyRpcService;
import java.security.PublicKey;
import java.util.UUID;

/** 测试专用：真实 Customer H2 源及签名接收服务，不使用外部库。 */
public final class OwnerTradeCustomerRehearsal implements AutoCloseable {
    private final CustomerPersonRegistrationTest fixture;
    private final CustomerProfileVerifyRpcService rpc;
    private final UUID attestationId;
    private final long identityRevision;

    OwnerTradeCustomerRehearsal(CustomerPersonRegistrationTest fixture, CustomerProfileVerifyRpcService rpc,
            UUID attestationId, long identityRevision) {
        this.fixture=fixture;
        this.rpc=rpc;
        this.attestationId=attestationId;
        this.identityRevision=identityRevision;
    }

    public static OwnerTradeCustomerRehearsal open(String authorityKeyId, PublicKey authority, String secret) throws Exception {
        var fixture=new CustomerPersonRegistrationTest();
        fixture.setup();
        try { return fixture.ownerTradeBridge(authorityKeyId,authority,secret); }
        catch (Exception | AssertionError failure) { fixture.close(); throw failure; }
    }

    public CustomerProfileVerifyRpcService rpc() { return rpc; }
    public UUID attestationId() { return attestationId; }
    public long identityRevision() { return identityRevision; }
    public void invalidate() { fixture.invalidateOwnerTradeBridge(); }
    @Override public void close() { fixture.close(); }
}
