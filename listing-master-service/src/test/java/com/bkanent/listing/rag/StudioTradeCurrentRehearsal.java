package com.bkanent.listing.rag;

import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.*;
import com.bkanent.listing.rpc.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

/** 复用现行真实登记/批准/过户原 HTTP 与同一 MyBatis/H2 库；外域签约身份核验仅沿已有受控夹具。 */
public final class StudioTradeCurrentRehearsal implements AutoCloseable {
    private final ListingSigningRegistrationTest host;
    private final ListingBusinessSourceRpcServiceImpl rpc;
    private final JsonNode registration;
    private JsonNode approval,submission;
    private StudioTradeCurrentRehearsal(ListingSigningRegistrationTest host,ListingBusinessSourceRpcServiceImpl rpc,JsonNode registration){
        this.host=host;this.rpc=rpc;this.registration=registration;
    }
    public static StudioTradeCurrentRehearsal open(Path repositoryRoot,String authKeyId,PublicKey authKey,
                                                   String agentKeyId,String secret)throws Exception{
        var host=new ListingSigningRegistrationTest();host.setUp(repositoryRoot);host.createApplications();host.registrationSetup();host.setupSigning();
        try{
            var cfg=new ListingAuthorizationProperties();cfg.setEnabled(true);
            cfg.setAuthorityPublicKeys(Map.of(ListingRegistrationHttpFixture.KEY_ID,ServiceIdentityCrypto.encodePublicKey(host.authority.getPublic()),
                authKeyId,ServiceIdentityCrypto.encodePublicKey(authKey)));
            var caller=new ListingRagProperties.TrustedCaller();caller.setCallerService("agent-service");caller.setSecret(secret);
            var transport=new ListingRagProperties();transport.setTrustedCallers(Map.of(agentKeyId,caller));
            var port=new ListingBusinessSourceRpcServiceImpl(null,cfg,null,null,host.json);
            ReflectionTestUtils.setField(port,"tradeCurrent",new StudioTradeCurrentRead(host.studioSigningSource(),host.studioTransferSource(),host.studioReviewSource(),transport,cfg));
            return new StudioTradeCurrentRehearsal(host,port,host.studioRegisterCurrent());
        }catch(Exception|AssertionError failure){host.close();throw failure;}
    }
    public ListingBusinessSourceRpcService rpc(){return rpc;}
    public long listingId(){long id=registration.path("listingId").asLong(-1);if(id<=0)throw new IllegalStateException("原登记回执未包含房源编号");return id;}
    public String signingId(){return registration.path("signingId").asText();}
    public long registrationRevision(){return host.jdbc.queryForObject("SELECT registration_revision FROM listing_signing_registration WHERE signing_id=?",Long.class,signingId());}
    public String submissionId(){return submission==null?null:submission.path("submissionId").asText();}
    public void approve()throws Exception{approval=host.studioApproveCurrent(registration);}
    public void submitMaterial()throws Exception{submission=host.studioSubmitMaterial(registration,approval);}
    public void returnMaterial()throws Exception{host.studioReturnMaterial(registration);}
    public void terminate()throws Exception{host.studioTerminateCurrent(registration,approval);}
    public JsonNode originalSigning()throws Exception{return host.studioOwnSigningCurrent(registration);}
    public JsonNode originalTransfer()throws Exception{return host.studioOwnTransferCurrent(registration);}
    public MockMvc originalHttp(){return host.studioOriginalMvc();}
    public Map<String,Long> witness(){return Map.of("registration",host.value("SELECT COUNT(*) FROM listing_signing_registration"),
        "approval",host.value("SELECT COUNT(*) FROM listing_signing_approval"),"submission",host.value("SELECT COUNT(*) FROM listing_transfer_submission"),
        "returned",host.value("SELECT COUNT(*) FROM listing_transfer_return"),"completion",host.value("SELECT COUNT(*) FROM listing_transfer_completion"),
        "termination",host.value("SELECT COUNT(*) FROM listing_transfer_termination"));}
    @Override public void close(){host.close();}
}
