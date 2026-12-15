package com.bkanent.common.a2a.workflow;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Broker 独立只读送达证明；它只证明原消息入队，不证明消费或站外发布。 */
public final class PublicationBrokerReadProof {
    private static final String QUERY="bkanent:marketing-to-broker:original-publication-read:v1";
    private static final String REPLY="bkanent:broker-to-marketing:original-publication-read:v1";
    private static final Set<String> BODY=Set.of("schemaVersion","type","messageKey","receiptId","departmentId","accountId",
            "bindingVersion","planId","planVersion","snapshotHash","approvalId","draft","images","reviewedImageSha256s");
    private PublicationBrokerReadProof() { }

    public record Channel(String brokerScope,String topic) {
        public Channel { check(id(brokerScope) && id(topic)); }
    }

    public record Original(String attempt,String receipt,long account,long binding,String plan,long planVersion,
            String snapshotHash,String draft,long revision,String draftHash,String approval,String imagesDigest) {
        public Original {
            check(id(attempt) && id(receipt) && account>0 && binding>0 && id(plan) && planVersion>0 && digest(snapshotHash)
                    && id(draft) && revision>0 && digest(draftHash) && id(approval) && digest(imagesDigest));
        }
    }

    public record Request(MarketingRecoveryInventoryProof.Request handoff,Channel channel,Original original) {
        public Request { check(handoff!=null && channel!=null && original!=null); }
    }
    public record RequestProof(Request request,String keyId,String signature) { }
    public record Physical(String brokerScope,String topic,String brokerName,int queue,long offset,String messageId,
                           String messageKey,String bodyHash) {
        public Physical {
            check(id(brokerScope) && id(topic) && id(brokerName) && queue>=0 && offset>=0
                    && id(messageId) && id(messageKey) && digest(bodyHash));
        }
    }
    public record Response(String requestHash,Physical physical,long observedAt,String keyId,String signature) { }

    public static RequestProof request(Request request,String keyId,PrivateKey key,Instant now) {
        live(request,now);
        return new RequestProof(request,keyId,sign(QUERY,wire(request,keyId),key));
    }

    public static Request verifyRequest(RequestProof proof,String keyId,PublicKey key,Instant now) {
        check(proof!=null && keyId.equals(proof.keyId()));
        live(proof.request(),now);
        verify(QUERY,wire(proof.request(),keyId),proof.signature(),key);
        return proof.request();
    }

    public static Response issueFromPhysicalRead(RequestProof proof,String requester,PublicKey requestKey,
            Channel ownBroker,String brokerName,int queue,long offset,String physicalId,String actualMessageKey,
            String actualTopic,String actualTag,byte[] body,String brokerKeyId,PrivateKey key,Instant observed,ObjectMapper json) {
        var request=verifyRequest(proof,requester,requestKey,observed);
        check(ownBroker.equals(request.channel()) && ownBroker.topic().equals(actualTopic)
                && "PUBLICATION_REQUESTED".equals(actualTag) && request.original().attempt().equals(actualMessageKey)
                && body!=null && body.length>0 && body.length<=32*1024);
        validateBody(request,body,json);
        var physical=new Physical(ownBroker.brokerScope(),actualTopic,brokerName,queue,offset,physicalId,actualMessageKey,
                AuthzCanonicalHash.bodyHash(body));
        var result=new Response(requestHash(proof),physical,observed.getEpochSecond(),brokerKeyId,null);
        return new Response(result.requestHash(),physical,result.observedAt(),brokerKeyId,sign(REPLY,resultWire(result),key));
    }

    public static Physical verifyResponse(RequestProof request,Response response,String keyId,PublicKey key,Instant now) {
        check(response!=null && keyId.equals(response.keyId()) && response.physical()!=null);
        live(request.request(),now);
        verify(REPLY,resultWire(response),response.signature(),key);
        var physical=response.physical();
        var expected=request.request();
        check(requestHash(request).equals(response.requestHash())
                && response.observedAt()>=expected.handoff().issuedAt() && response.observedAt()<=now.getEpochSecond()
                && response.observedAt()<expected.handoff().expiresAt()
                && expected.channel().brokerScope().equals(physical.brokerScope())
                && expected.channel().topic().equals(physical.topic()) && expected.original().attempt().equals(physical.messageKey()));
        return physical;
    }

    private static void validateBody(Request request,byte[] bytes,ObjectMapper mapper) {
        final JsonNode b;
        try {
            b=mapper.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
        } catch (java.io.IOException | RuntimeException invalid) { throw denied(); }
        var keys=new HashSet<String>();
        b.fieldNames().forEachRemaining(keys::add);
        var o=request.original();
        var s=request.handoff().scope();
        var d=b.path("draft");
        check(keys.equals(BODY) && number(b.path("schemaVersion"),1) && "MARKETING_PUBLICATION_REQUESTED".equals(b.path("type").textValue())
                && o.attempt().equals(b.path("messageKey").textValue()) && o.receipt().equals(b.path("receiptId").textValue())
                && Long.toString(s.department()).equals(b.path("departmentId").textValue())
                && Long.toString(o.account()).equals(b.path("accountId").textValue()) && number(b.path("bindingVersion"),o.binding())
                && o.plan().equals(b.path("planId").textValue()) && number(b.path("planVersion"),o.planVersion())
                && o.snapshotHash().equals(b.path("snapshotHash").textValue()) && o.approval().equals(b.path("approvalId").textValue())
                && o.draft().equals(d.path("contentId").textValue()) && number(d.path("revision"),o.revision())
                && o.draftHash().equals(d.path("contentHash").textValue()) && d.size()==3);
        var images=b.path("images");
        var reviewed=b.path("reviewedImageSha256s");
        check(o.imagesDigest().equals(imagesDigest(images)) && reviewed.isArray() && images.size()==reviewed.size());
        for (var review:reviewed) check(digest(review.textValue()));
    }

    public static String imagesDigest(JsonNode images) {
        check(images.isArray() && images.size()>0 && images.size()<=9);
        var values=new java.util.ArrayList<Object>();
        var seen=new HashSet<String>();
        for (var image:images) {
            String id=image.path("assetId").textValue();
            long version=image.path("version").longValue();
            String hash=image.path("contentHash").textValue();
            check(image.size()==3 && id(id) && number(image.path("version"),version) && version>0 && digest(hash) && seen.add(id));
            values.add(id);
            values.add(version);
            values.add(hash);
        }
        return AuthzCanonicalHash.bodyHash(fields(values.toArray()));
    }

    private static byte[] wire(Request request,String keyId) {
        var o=request.original();
        var a=request.handoff();
        var s=a.scope();
        return fields(keyId,a.nonce(),a.issuedAt(),a.expiresAt(),s.company(),s.department(),s.outgoing(),s.receiver(),s.operator(),
                s.assignment(),s.assignmentVersion(),s.dutyVersion(),s.cutVersion(),s.cutDigest(),request.channel().brokerScope(),
                request.channel().topic(),o.attempt(),o.receipt(),o.account(),o.binding(),o.plan(),o.planVersion(),o.snapshotHash(),
                o.draft(),o.revision(),o.draftHash(),o.approval(),o.imagesDigest());
    }

    private static byte[] resultWire(Response response) {
        var p=response.physical();
        return fields(response.keyId(),response.requestHash(),response.observedAt(),p.brokerScope(),p.topic(),p.brokerName(),
                p.queue(),p.offset(),p.messageId(),p.messageKey(),p.bodyHash());
    }

    private static String requestHash(RequestProof proof) {
        return AuthzCanonicalHash.bodyHash(fields(Base64.getEncoder().encodeToString(wire(proof.request(),proof.keyId())),proof.signature()));
    }

    private static byte[] fields(Object... values) {
        var result=new StringBuilder();
        for (var value:values) {
            check(value!=null && value.toString().matches("[A-Za-z0-9._:+/=-]{1,4096}"));
            result.append(value.toString().length()).append(':').append(value);
        }
        return result.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static String sign(String purpose,byte[] content,PrivateKey key) {
        try {
            var sig=Signature.getInstance("Ed25519");
            sig.initSign(key);
            sig.update(fields(purpose));
            sig.update(content);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(sig.sign());
        } catch (java.security.GeneralSecurityException invalid) { throw denied(); }
    }

    private static void verify(String purpose,byte[] content,String signed,PublicKey key) {
        try {
            var sig=Signature.getInstance("Ed25519");
            sig.initVerify(key);
            sig.update(fields(purpose));
            sig.update(content);
            check(signed!=null && sig.verify(Base64.getUrlDecoder().decode(signed)));
        } catch (java.security.GeneralSecurityException | IllegalArgumentException invalid) { throw denied(); }
    }

    private static boolean number(JsonNode n,long value) { return n.isIntegralNumber() && n.canConvertToLong() && n.longValue()==value; }
    private static boolean id(String value) { return value!=null && value.matches("[A-Za-z0-9._:-]{1,128}"); }
    private static boolean digest(String value) { return value!=null && value.matches("[a-f0-9]{64}"); }
    private static void live(Request request,Instant now) {
        check(request!=null && request.handoff().issuedAt()<=now.getEpochSecond() && request.handoff().expiresAt()>now.getEpochSecond());
    }
    private static void check(boolean valid) { if (!valid) throw denied(); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
