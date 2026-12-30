package com.bkanent.listing.rag;

import com.bkanent.common.rpc.CustomerProfileVerifyRpcService;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.*;
import com.bkanent.listing.customer.CustomerProfileVerifyClient;
import com.bkanent.listing.rpc.*;
import com.bkanent.listing.service.*;
import java.security.PublicKey;
import java.util.*;
import org.springframework.test.util.ReflectionTestUtils;
import static org.mockito.Mockito.*;

/** 组合验收复用外层已建好的工作台、原审批、同一库；绝不预置或代填成功业务单。 */
public final class StudioListingApplicationRehearsal implements AutoCloseable {
    private final ListingRegistrationHttpFixture host;
    private final ListingBusinessSourceRpcServiceImpl port;
    private final AutoCloseable customers;
    private StudioListingApplicationRehearsal(ListingRegistrationHttpFixture host, ListingBusinessSourceRpcServiceImpl port, AutoCloseable customers) {
        this.host=host;this.port=port;this.customers=customers;
    }
    public static StudioListingApplicationRehearsal attach(ListingRegistrationHttpFixture host,String authorityKeyId,PublicKey authority,
                                                           String agentKeyId,String secret) throws Exception {
        var keys=new HashMap<String,String>();
        keys.put(host.KEY_ID,ServiceIdentityCrypto.encodePublicKey(host.authority.getPublic()));
        keys.put(authorityKeyId,ServiceIdentityCrypto.encodePublicKey(authority));
        var cfg=new ListingAuthorizationProperties();cfg.setEnabled(true);cfg.setAuthorityPublicKeys(keys);
        var peer=new ListingRagProperties.TrustedCaller();peer.setCallerService("agent-service");peer.setSecret(secret);
        var transport=new ListingRagProperties();transport.setTrustedCallers(Map.of(agentKeyId,peer));
        Class<?> fixture=Class.forName("com.bkanent.customer.rpc.StudioListingOwnerRehearsal");
        String ownerKey=UUID.randomUUID().toString()+UUID.randomUUID();
        var owner=(AutoCloseable)fixture.getMethod("open",Map.class,String.class,String.class,long.class,long.class,long.class,long.class)
                .invoke(null,keys,"owner",ownerKey,901L,123L,41L,53L);
        try {
            var actual=(CustomerProfileVerifyRpcService)fixture.getMethod("rpc").invoke(owner);
            var client=new CustomerProfileVerifyClient();
            ReflectionTestUtils.setField(client,"keyId","owner");ReflectionTestUtils.setField(client,"secret",ownerKey);
            ReflectionTestUtils.setField(client,"customerProfileVerify",actual);
            // 只替换本夹具的外域边界；原 Controller、Auth、写事务和独立审批方法不改变。
            doAnswer(i->client.verifyForListingApprovalOwner(i.getArgument(0),i.getArgument(1),i.getArgument(2),
                    i.getArgument(3),i.getArgument(4),i.getArgument(5),i.getArgument(6)))
                    .when(host.customer).verifyForListingApprovalOwner(anyLong(),anyLong(),anyString(),anyLong(),anyString(),anyLong(),anyLong());
            var apps=new ListingApplicationService(host.jdbc,host.tx.getTransactionManager(),host.service,host.outbox,host.receipts,client,
                    new ListingApplicationReviewAuthorization(host.reviewScopes),host.history);
            var port=new ListingBusinessSourceRpcServiceImpl(null,cfg,null,null,host.json);
            ReflectionTestUtils.setField(port,"applicationSubmit",new StudioListingApplicationSubmit(apps,cfg,transport));
            ReflectionTestUtils.setField(port,"managedListingRead",new StudioManagedListingRead(host.management,transport,cfg));
            return new StudioListingApplicationRehearsal(host,port,owner);
        } catch(Exception | AssertionError failure){owner.close();throw failure;}
    }
    public ListingBusinessSourceRpcService rpc(){return port;}
    public void changeOwnerRevision(long revision) throws Exception {
        customers.getClass().getMethod("changeSourceRevision",long.class).invoke(customers,revision);
    }
    public void removeOwnerRole() throws Exception {customers.getClass().getMethod("removeSourceRole").invoke(customers);}
    public long applicationCount(){return host.value("SELECT COUNT(*) FROM listing_application");}
    public String applicationState(String id){return host.jdbc.queryForObject("SELECT status FROM listing_application WHERE application_id=?",String.class,id);}
    public long submittedOwnerRevision(String id){return host.jdbc.queryForObject("SELECT owner_identity_revision FROM listing_application WHERE application_id=?",Long.class,id);}
    public String listingStatus(long id){return host.jdbc.queryForObject("SELECT status FROM listing_info WHERE id=?",String.class,id);}
    @Override public void close() throws Exception {customers.close();}
}
