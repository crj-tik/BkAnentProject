package com.bkanent.common.listing;

import com.bkanent.common.authz.AuthzCanonicalHash;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class StudioManagedListingGenerationContractTest {
    private String oldDigest(String... parts){
        var b=new StringBuilder();for(var part:parts)b.append(part.length()).append(':').append(part);
        return AuthzCanonicalHash.bodyHash(b.toString().getBytes(StandardCharsets.UTF_8));
    }
    @Test void oldPlainRequestAndResponseKeepOriginalSignedDigest() throws Exception {
        String old="{\"requestId\":\"request\",\"listingId\":21,\"expectedVersion\":5,\"authorizationHash\":\""+ "a".repeat(64)+"\"}";
        var before=new com.fasterxml.jackson.databind.ObjectMapper().readValue(old,StudioManagedListingRef.Request.class);
        assertEquals(before,com.alibaba.fastjson2.JSON.parseObject(old,StudioManagedListingRef.Request.class));
        assertEquals(new StudioManagedListingRef.Request("request",21,5L,"a".repeat(64)),before);
        assertFalse(before.ownOnly());
        assertEquals(oldDigest("v3.managed-listing.read.request.1","request","21","5","a".repeat(64)),before.digest());
        var fact=new StudioManagedListingRef.Fact(21,5,"ON_SALE","房源");
        assertEquals(oldDigest("v3.managed-listing.read.response.1",before.digest(),"21","5","ON_SALE","房源"),StudioManagedListingRef.responseDigest(before,fact));
        var exact=new StudioManagedListingRef.Request("request",21,5L,"a".repeat(64),true);
        assertNotEquals(before.digest(),exact.digest());
        assertThrows(IllegalArgumentException.class,()->StudioManagedListingRef.responseDigest(exact,fact));
        assertThrows(IllegalArgumentException.class,()->new StudioManagedListingRef.Request("request",21,null,"a".repeat(64),true));
    }
    private ListingSourceSnapshot snap(String system,String id,long version,ListingDataMode mode,ListingMoney money){
        var fact=new ListingSnapshotFacts("房源","88.5",money,Map.of("status","ON_SALE","layout","2BR"),List.of());
        return ListingSnapshotFactory.create(new ListingRef(system,id),"listing-v"+version,Instant.EPOCH,mode,"legacy-local",fact);
    }
    @Test void signedOwnFactOnlyAdmitsCanonicalOriginalVersionAndLocalFact(){
        var req=new StudioManagedListingRef.Request("request",21,5L,"a".repeat(64),true);
        var money=new ListingMoney("3202500.17","CNY",ListingMoney.Unit.YUAN);
        var good=snap("legacy-local","21",5,ListingDataMode.UNKNOWN,money);
        var exact=new StudioManagedListingRef.Fact(21,5,"ON_SALE","房源",good);
        assertNotNull(StudioManagedListingRef.responseDigest(req,exact));
        for(var invalid:List.of(snap("legacy-local","22",5,ListingDataMode.UNKNOWN,money),
                snap("legacy-local","21",6,ListingDataMode.UNKNOWN,money),
                snap("another-source","21",5,ListingDataMode.UNKNOWN,money),
                snap("legacy-local","21",5,ListingDataMode.SIMULATED,money),
                snap("legacy-local","21",5,ListingDataMode.MIXED,money),
                new ListingSourceSnapshot(good.listingRef(),good.revision(),"b".repeat(64),good.observedAt(),good.dataMode(),good.datasetId(),good.facts())))
            assertThrows(IllegalArgumentException.class,()->StudioManagedListingRef.responseDigest(req,new StudioManagedListingRef.Fact(21,5,"ON_SALE","房源",invalid)));
    }
}
