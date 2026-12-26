package com.bkanent.common.authz;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.bkanent.common.serialize.Fastjson2ConstructorSerialization;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static com.bkanent.common.authz.AuthzTestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class HrRolePolicyEvidenceTest {
    record OldWire(AuthorizationSnapshot snapshot,AuthorizationContext context,AuthzFreshness freshness) implements java.io.Serializable {}
    @Test void defaultOldWireAndHashRemainExactAndNewFactIsIndependentlyVerified() throws Exception {
        var key=keyPair();var clock=Instant.ofEpochSecond(NOW);
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot("123",7,3,true,PERMISSIONS,null,
                Map.of("COMPANY",50L,"ORG_STORE",881L,"BROKER",401L),AuthzContract.ALGORITHM,KID,null),key.getPrivate());
        var context=AuthzSignature.sign(context(snapshot),key.getPrivate());
        var freshness=AuthzSignature.sign(freshness(snapshot),key.getPrivate());
        var legacy=new AuthzResponse(snapshot,context,freshness);
        var mapper=new ObjectMapper();
        String oldEncoded=Base64.getUrlEncoder().withoutPadding().encodeToString(mapper.writeValueAsBytes(new OldWire(snapshot,context,freshness)));
        assertEquals(oldEncoded,AuthzWireCodec.encodeResponse(legacy));
        assertEquals(AuthzCanonicalHash.baseSignedResponseHash(legacy),AuthzCanonicalHash.signedResponseHash(legacy));
        assertNull(AuthzWireCodec.decodeResponse(oldEncoded).hrRolePolicy());
        assertFalse(HrRolePolicyEvidence.permitsVerified(legacy));
        var facts=HrRolePolicyEvidence.sign(legacy,clock,KID,key.getPrivate());
        var current=new AuthzResponse(snapshot,context,freshness,facts);
        var encoded=AuthzWireCodec.encodeResponse(current);
        assertEquals(current,AuthzWireCodec.decodeResponse(encoded));
        // 旧 reader 明确拒绝新字段，而非忽略未经版本协商的证明。
        assertThrows(com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException.class,
                ()->mapper.readValue(Base64.getUrlDecoder().decode(encoded),OldWire.class));
        assertNotEquals(AuthzCanonicalHash.signedResponseHash(legacy),AuthzCanonicalHash.signedResponseHash(current));
        assertEquals(AuthzCanonicalHash.snapshotHash(legacy.snapshot()),AuthzCanonicalHash.snapshotHash(current.snapshot()));
        AuthzSignature.verifyResponse(current,context.audience(),context.requestId(),context.requestHash(),context.nonce(),Map.of(KID,key.getPublic()),clock);
        var nativeWire=new Fastjson2ConstructorSerialization();
        var oldBuf=new ByteArrayOutputStream();var oldOut=nativeWire.serialize(null,oldBuf);oldOut.writeObject(new OldWire(snapshot,context,freshness));oldOut.flushBuffer();
        var legacyBuf=new ByteArrayOutputStream();var legacyOut=nativeWire.serialize(null,legacyBuf);legacyOut.writeObject(legacy);legacyOut.flushBuffer();
        assertArrayEquals(oldBuf.toByteArray(),legacyBuf.toByteArray());
        var buf=new ByteArrayOutputStream();var out=nativeWire.serialize(null,buf);out.writeObject(current);out.flushBuffer();
        assertEquals(current,nativeWire.deserialize(null,new ByteArrayInputStream(buf.toByteArray())).readObject(AuthzResponse.class));
        var wrong=keyPair();
        assertThrows(AuthzException.class,()->AuthzSignature.verifyResponse(current,context.audience(),context.requestId(),context.requestHash(),context.nonce(),Map.of(KID,wrong.getPublic()),clock));
        assertThrows(AuthzException.class,()->AuthzSignature.verifyResponse(current,context.audience(),context.requestId(),context.requestHash(),context.nonce(),Map.of(KID,key.getPublic()),clock.plusSeconds(30)));
    }
}
