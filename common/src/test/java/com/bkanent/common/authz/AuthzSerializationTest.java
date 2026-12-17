package com.bkanent.common.authz;

import com.bkanent.common.serialize.Fastjson2ConstructorSerialization;
import org.apache.dubbo.common.serialize.ObjectInput;
import org.apache.dubbo.common.serialize.ObjectOutput;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;

import static com.bkanent.common.authz.AuthzTestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises the existing constructor-based Dubbo serializer, without changing its SPI. */
class AuthzSerializationTest {
    @Test
    void requestBindingQueryRoundTripsAsPlainArrayListWithoutExposingMutation() throws Exception {
        var first = new RequestBinding.QueryParameter("q", "one");
        var second = new RequestBinding.QueryParameter("q", "two");
        var request = request(List.of(first, second, first));
        request.query().clear();
        assertEquals(List.of(first, first, second), request.query());

        var serialization = new Fastjson2ConstructorSerialization();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ObjectOutput output = serialization.serialize(null, bytes);
        output.writeObject(request);
        output.flushBuffer();
        ObjectInput input = serialization.deserialize(null, new ByteArrayInputStream(bytes.toByteArray()));
        assertEquals(request, input.readObject(RequestBinding.class));
    }

    @Test
    void isolatedAdminAndFirstViewDtosRoundTripWithoutChangingTheStrictWire() throws Exception {
        var marketing=keyPair(); var auth=keyPair(); var customer=keyPair();
        var event=java.util.UUID.randomUUID(); var ref=java.util.UUID.randomUUID();
        java.time.Instant now=java.time.Instant.ofEpochSecond(NOW);
        var command=new MarketingHandoffIdentityCommand(MarketingHandoffIdentityCommand.Action.ASSIGN,41,42,0,
                MarketingHandoffEffectiveMove.assignmentCode(event,1),now,now.plusSeconds(100));
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot("123",7,3,false,PERMISSIONS,null,Map.of("COMPANY",100L),
                AuthzContract.ALGORITHM,KID,null),auth.getPrivate());
        var context=AuthzSignature.sign(context(snapshot),auth.getPrivate());
        var ingress=new AuthzResponse(snapshot,context,AuthzSignature.sign(freshness(snapshot),auth.getPrivate()));
        var r=new HandoffIsolatedAdminAuthRpc.Administration(command,request(List.of()),HASH,ingress);
        var trust=new MarketingHandoffFirstView.Trust(new MarketingHandoffFirstView.Key("m",marketing.getPublic()),
                new MarketingHandoffFirstView.Key("a",auth.getPublic()),new MarketingHandoffFirstView.Key("c",customer.getPublic()));
        var scope=new MarketingHandoffFirstView.Scope(ref,event,100,41,42,43,44,81,181,8081,1,109,1,1,1,HASH,HASH);
        var offer=MarketingHandoffFirstView.offer(scope,HASH,now,NOW+10,"m",marketing.getPrivate());
        var permit=MarketingHandoffFirstView.permit(offer,trust.marketing(),now,NOW+10,"a",auth.getPrivate());
        var challenge=java.util.UUID.randomUUID();
        var live=new MarketingHandoffFirstView.LivePair(MarketingHandoffFirstView.attestMarketing(permit,challenge,now,"m",marketing.getPrivate()),
                MarketingHandoffFirstView.attestAuth(permit,challenge,now,"a",auth.getPrivate()));
        var items=MarketingHandoffFirstView.prove(offer,permit,List.of(new ListingDraftItemsEvidence.Item(HASH,HASH)),trust,now,customer.getPrivate());
        var codec=new Fastjson2ConstructorSerialization();
        // 使用实际 27 号构造器协议，不关闭拒绝不可序列化对象的校验。
        for (Object value:List.of(r,offer,permit,live,items)) {
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            var output=codec.serialize(null,bytes); output.writeObject(value); output.flushBuffer();
            var input=codec.deserialize(null,new ByteArrayInputStream(bytes.toByteArray()));
            assertEquals(value,input.readObject(value.getClass()));
        }
    }

    @Test
    void signedResponseAndBindingsRoundTripExistingNativeRpcSerialization() throws Exception {
        var key = keyPair();
        var unsigned = new AuthorizationSnapshot("123", 7, 3, false, PERMISSIONS, null,
                Map.of("STORE", 23L, "ORG_STORE", 101L, "COMPANY", 100L), AuthzContract.ALGORITHM, KID, null);
        AuthorizationSnapshot snapshot = AuthzSignature.sign(unsigned, key.getPrivate());
        AuthorizationContext context = AuthzSignature.sign(context(snapshot), key.getPrivate());
        AuthzResponse response = new AuthzResponse(snapshot, context, AuthzSignature.sign(freshness(snapshot), key.getPrivate()));
        var serialization = new Fastjson2ConstructorSerialization();
        for (Object dto : List.of(response, binding(), request(List.of(new RequestBinding.QueryParameter("a", "1"))),
                AuthzSignature.sign(caller(binding(), context), key.getPrivate()))) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ObjectOutput output = serialization.serialize(null, bytes);
            output.writeObject(dto);
            output.flushBuffer();
            ObjectInput input = serialization.deserialize(null, new ByteArrayInputStream(bytes.toByteArray()));
            assertEquals(dto, input.readObject(dto.getClass()));
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ObjectOutput output = serialization.serialize(null, bytes);
        output.writeObject(response);
        output.flushBuffer();
        ObjectInput input = serialization.deserialize(null, new ByteArrayInputStream(bytes.toByteArray()));
        AuthzResponse restored = input.readObject(AuthzResponse.class);
        AuthzSignature.verifyResponse(restored, "agent-service", context.requestId(), HASH, NONCE,
                Map.of(KID, key.getPublic()), java.time.Instant.ofEpochSecond(NOW));
        assertEquals(100L, restored.context().companyId());
        assertEquals(101L, restored.context().orgStoreId());
        assertThrows(UnsupportedOperationException.class, () -> restored.context().allowedOperations().clear());
    }
}
