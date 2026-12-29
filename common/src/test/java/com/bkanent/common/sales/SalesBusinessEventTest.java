package com.bkanent.common.sales;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.KeyPairGenerator;
import java.util.*;
import org.junit.jupiter.api.Test;
import static com.bkanent.common.sales.SalesBusinessEvent.*;
import static org.junit.jupiter.api.Assertions.*;

class SalesBusinessEventTest {
    @Test void exactBusinessSourceEventHasOpaqueRoutesStableIdentityAndIndependentSignature() throws Exception {
        var pair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var other=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var fact=UUID.randomUUID().toString();
        var routes=List.of(companyRoute(4),personalRoute(4,17),storeRoute(4,21,23));
        var unsigned=unsigned(Kind.TRANSFER_VOIDED,4,fact,List.of("2026-11","2026-10","2026-11"),routes,1730000000000L);
        assertEquals(List.of("2026-10","2026-11"),unsigned.months());
        assertEquals(deterministicId(Kind.TRANSFER_VOIDED,fact),unsigned.eventId());
        var signed=sign(unsigned,"listing-master-service-current",pair.getPrivate());
        var json=new ObjectMapper();var encoded=json.writeValueAsString(signed);
        var restored=json.readValue(encoded,Event.class);
        verify(restored,Map.of("listing-master-service-current",pair.getPublic()));
        assertEquals(payloadHash(unsigned),payloadHash(restored));
        // 原公司可信迁移仅触发原期回读，不能与原签约事实共用事件标识。
        var recovered=unsigned(Kind.SOURCE_RECOVERED,4,fact,List.of("2026-10","2026-11"),routes,1730000000000L);
        assertNotEquals(deterministicId(Kind.SIGNED,fact),recovered.eventId());
        var signedRecovery=sign(recovered,"listing-master-service-current",pair.getPrivate());
        verify(json.readValue(json.writeValueAsString(signedRecovery),Event.class),Map.of("listing-master-service-current",pair.getPublic()));
        assertEquals(payloadHash(recovered),payloadHash(signedRecovery));
        assertFalse(encoded.contains("ownerActor"));assertFalse(encoded.contains("storeOrg"));
        assertNotEquals(personalRoute(4,17),personalRoute(5,17));assertNotEquals(storeRoute(4,21,23),storeRoute(4,21,24));
        assertThrows(IllegalArgumentException.class,()->verify(restored,Map.of("listing-master-service-current",other.getPublic())));
        var changed=new Event(VERSION,signed.eventId(),signed.kind(),4,fact,List.of("2026-10"),signed.routingKeys(),signed.recordedAtMs(),signed.keyId(),signed.signature());
        assertThrows(IllegalArgumentException.class,()->verify(changed,Map.of("listing-master-service-current",pair.getPublic())));
        assertThrows(IllegalArgumentException.class,()->unsigned(Kind.CANCELLED,0,fact,List.of("2026-11"),routes,1));
        assertThrows(IllegalArgumentException.class,()->unsigned(Kind.CANCELLED,4,fact,List.of("2026-11"),List.of(personalRoute(4,17)),1));
    }
    @Test void confirmedRefundRouteShapeIsExactlyOneOriginalMonthAndOneSide()throws Exception {
        String ref=UUID.randomUUID().toString();long at=1730000000000L;
        var routes=List.of(companyRoute(4),personalRoute(4,17),storeRoute(4,21,23));
        assertThrows(IllegalArgumentException.class,()->unsigned(Kind.COMMISSION_REFUNDED,4,ref,List.of("2026-11","2026-12"),routes,at));
        assertThrows(IllegalArgumentException.class,()->unsigned(Kind.COMMISSION_REFUNDED,4,ref,List.of("2026-11"),
                List.of(companyRoute(4),personalRoute(4,17),allStoresRoute(4)),at));
        assertThrows(IllegalArgumentException.class,()->unsigned(Kind.COMMISSION_REFUNDED,4,ref,List.of("2026-11"),
                List.of(companyRoute(4),personalRoute(4,17)),at));
        var pair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var event=sign(unsigned(Kind.COMMISSION_REFUNDED,4,ref,List.of("2026-11"),routes,at),"listing",pair.getPrivate());
        var mapper=new ObjectMapper();verify(mapper.readValue(mapper.writeValueAsBytes(event),Event.class),Map.of("listing",pair.getPublic()));
        assertEquals(deterministicId(Kind.COMMISSION_REFUNDED,ref),event.eventId());
    }
}
