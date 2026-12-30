package com.bkanent.listing.rag;

import com.bkanent.listing.config.*;
import com.bkanent.listing.controller.*;
import com.bkanent.listing.rpc.*;
import com.bkanent.common.rpc.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.*;
import org.springframework.test.util.ReflectionTestUtils;

/** 复用真实 MyBatis/事务/原管理服务夹具。Customer 身份凭证由测试依赖提供，不伪造 Listing 回执。 */
public class ListingBridge extends ListingRegistrationHttpFixture {
    public final ListingAuthorizationProperties policy=new ListingAuthorizationProperties();
    public ListingBusinessSourceRpcService provider; public StudioListingApplicationRehearsal rehearsal;
    public void init(Path root, PublicKey key, String transport) throws Exception {
        setUp(root);createApplications();registrationSetup();
        reviewScopes.setQueueCompanyIds(Set.of(100L));
        policy.setEnabled(true);policy.setAuthorityPublicKeys(Map.of("local-test-auth",ServiceIdentityCrypto.encodePublicKey(key)));
        rehearsal=StudioListingApplicationRehearsal.attach(this,"local-test-auth",key,"local-test-agent",transport);provider=rehearsal.rpc();
    }
    /** 退出测试时仅导出状态/计数，与浏览器读回作交叉核对；不导出 JSON 请求、手机号或凭证。 */
    public Map<String,Object> witness(long deniedListing){
        var result=new LinkedHashMap<String,Object>();
        result.put("listingCount",jdbc.queryForObject("SELECT COUNT(*) FROM listing_info",Long.class));
        result.put("applicationCount",jdbc.queryForObject("SELECT COUNT(*) FROM listing_application",Long.class));
        result.put("reviewCount",jdbc.queryForObject("SELECT COUNT(*) FROM listing_application_review",Long.class));
        result.put("deniedListingApplicationCount",jdbc.queryForObject("SELECT COUNT(*) FROM listing_application WHERE listing_id=?",Long.class,deniedListing));
        result.put("reviewed",jdbc.queryForList("SELECT a.listing_id,a.application_id,a.actor_user_id,a.submitted_version,a.owner_identity_revision,a.status,r.review_id,r.reviewer_user_id,r.decision,r.resulting_version,l.status AS listing_status FROM listing_application a JOIN listing_info l ON l.id=a.listing_id JOIN listing_application_review r ON r.application_id=a.application_id"));
        return result;
    }
    public ListingController listings(){return new ListingController(management);}
    public ListingApplicationController applications(){return new ListingApplicationController(applications);}
    public ListingApplicationQueueController queue(){return new ListingApplicationQueueController(applications);}
    public JsonNode manualSeed()throws Exception{return accepted(registrationMvc.perform(signed(request("native-seed-"+UUID.randomUUID(),null))).andReturn());}
}
