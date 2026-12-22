package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 本案原档来源的受限服务取证，不是 HR 发起票、通用档案读取或全量交接结果。 */
public interface HrHandoffCustomerOriginRpc {
    String GROUP="handoff-hr-customer-origin-isolated-v1";
    String VERSION="1.0";
    String SWITCH="handoff.hr-rehearsal.customer-origin-enabled";
    ChallengeResult read(Challenge challenge);

    default VersionResult readVersions(VersionChallenge challenge) {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    default AssetResult readAssetVersions(AssetChallenge challenge) {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    record CaseSource(UUID caseRef,long company,long outgoing,long receiver,String registeredDigest) implements Serializable {
        public CaseSource {
            AuthzContract.require(caseRef!=null && company>0 && outgoing>0 && receiver>0 && outgoing!=receiver);
            AuthzContract.hash(registeredDigest);
        }
        private String canonical() { return caseRef+"\n"+company+"\n"+outgoing+"\n"+receiver+"\n"+registeredDigest; }
        @Override public String toString() { return "HrHandoffCustomerCase[受限]"; }
    }

    record Challenge(CaseSource source,UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:marketing-to-customer:hr-handoff-original-store:v1";
        public Challenge {
            AuthzContract.require(source!=null && nonce!=null);
            AuthzContract.period(issued,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public static Challenge issue(CaseSource source,UUID nonce,Instant now,String keyId,PrivateKey key) {
            var c=new Challenge(source,nonce,now.getEpochSecond(),now.getEpochSecond()+10,keyId,null);
            return new Challenge(source,nonce,c.issued,c.expires,keyId,ServiceIdentityCrypto.encodeSignature(
                    ServiceIdentityCrypto.sign(PURPOSE,AuthzContract.ALGORITHM,c.bytes(),key)));
        }
        private byte[] bytes() {
            return (source.canonical()+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId).getBytes(StandardCharsets.US_ASCII);
        }
        public void verify(String expected,PublicKey key,Instant now) {
            AuthzContract.check(expected.equals(keyId) && signature!=null && issued<=now.getEpochSecond() && now.getEpochSecond()<expires
                    && ServiceIdentityCrypto.verify(PURPOSE,AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),key),
                    AuthzErrorCode.PERMISSION_DENIED);
        }
        private String digest() {
            return AuthzCanonicalHash.bodyHash((new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature).getBytes(StandardCharsets.US_ASCII));
        }
        @Override public String toString() { return "HrHandoffCustomerChallenge[受限]"; }
    }

    enum OriginStatus { UNKNOWN, OBSERVED_SINGLE_ORIGIN }

    record ChallengeResult(String requestDigest,OriginStatus status,Long observedStore,int boundedMatches,
            long observed,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:customer-to-marketing:hr-handoff-original-store:v1";
        public ChallengeResult {
            AuthzContract.hash(requestDigest);
            AuthzContract.require(status!=null && boundedMatches>=0 && boundedMatches<=64);
            AuthzContract.require(status==OriginStatus.UNKNOWN ? observedStore==null && boundedMatches==0
                    : observedStore!=null && observedStore>0 && boundedMatches>0);
            AuthzContract.period(observed,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public static ChallengeResult issue(Challenge request,OriginStatus status,Long store,int matches,Instant now,
                String id,PrivateKey key) {
            var r=new ChallengeResult(request.digest(),status,store,matches,now.getEpochSecond(),request.expires(),id,null);
            return new ChallengeResult(r.requestDigest,r.status,r.observedStore,r.boundedMatches,r.observed,r.expires,id,
                    ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(PURPOSE,AuthzContract.ALGORITHM,r.bytes(),key)));
        }
        private byte[] bytes() {
            return String.join("\n",requestDigest,status.name(),observedStore==null?"-":observedStore.toString(),
                    Integer.toString(boundedMatches),Long.toString(observed),Long.toString(expires),keyId).getBytes(StandardCharsets.US_ASCII);
        }
        public void verify(Challenge request,String expected,PublicKey key,Instant now) {
            AuthzContract.check(expected.equals(keyId) && request.digest().equals(requestDigest) && signature!=null
                    && observed>=request.issued() && observed<=now.getEpochSecond() && now.getEpochSecond()<expires && expires<=request.expires()
                    && ServiceIdentityCrypto.verify(PURPOSE,AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),key),
                    AuthzErrorCode.PERMISSION_DENIED);
        }
        @Override public String toString() { return "HrHandoffCustomerOrigin[受限]"; }
    }
    record VersionChallenge(CaseSource source,UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:marketing-to-customer:hr-handoff-profile-version-cut:v1";
        public VersionChallenge {
            AuthzContract.require(source!=null && nonce!=null);
            AuthzContract.period(issued,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public static VersionChallenge issue(CaseSource source,UUID nonce,Instant now,String keyId,PrivateKey key) {
            var c=new VersionChallenge(source,nonce,now.getEpochSecond(),now.getEpochSecond()+10,keyId,null);
            return new VersionChallenge(source,nonce,c.issued,c.expires,keyId,ServiceIdentityCrypto.encodeSignature(
                    ServiceIdentityCrypto.sign(PURPOSE,AuthzContract.ALGORITHM,c.bytes(),key)));
        }
        private byte[] bytes() {
            return (source.canonical()+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId).getBytes(StandardCharsets.US_ASCII);
        }
        public void verify(String expected,PublicKey key,Instant now) {
            AuthzContract.check(expected.equals(keyId) && signature!=null && issued<=now.getEpochSecond() && now.getEpochSecond()<expires
                    && ServiceIdentityCrypto.verify(PURPOSE,AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),key),
                    AuthzErrorCode.PERMISSION_DENIED);
        }
        private String digest() {
            return AuthzCanonicalHash.bodyHash((new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature).getBytes(StandardCharsets.US_ASCII));
        }
        @Override public String toString() { return "HrHandoffCustomerVersionChallenge[受限]"; }
    }


    enum VersionStatus { UNKNOWN, OBSERVED_VERSION_SET }

    record ItemVersion(String opaqueRef,String commitment) implements Serializable {
        public ItemVersion { AuthzContract.hash(opaqueRef); AuthzContract.hash(commitment); }
        @Override public String toString() { return "HrHandoffCustomerItemVersion[受限]"; }
    }

    /** 只允许本域当前档案版本复核，绝不表示交接清单可确认。 */
    record VersionResult(String requestDigest,VersionStatus status,Long observedStore,List<ItemVersion> items,
            long observed,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:customer-to-marketing:hr-handoff-profile-version-cut:v1";
        public VersionResult {
            AuthzContract.hash(requestDigest);
            AuthzContract.require(status!=null && items!=null && items.size()<=64);
            items=List.copyOf(items);
            AuthzContract.require(status==VersionStatus.UNKNOWN ? observedStore==null && items.isEmpty()
                    : observedStore!=null && observedStore>0 && !items.isEmpty());
            for (int i=1;i<items.size();i++)
                AuthzContract.require(items.get(i-1).opaqueRef().compareTo(items.get(i).opaqueRef())<0);
            AuthzContract.period(observed,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public static VersionResult issue(VersionChallenge request,VersionStatus status,Long store,List<ItemVersion> items,
                Instant now,String id,PrivateKey key) {
            var r=new VersionResult(request.digest(),status,store,items,now.getEpochSecond(),request.expires(),id,null);
            return new VersionResult(r.requestDigest,r.status,r.observedStore,r.items,r.observed,r.expires,id,
                    ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(PURPOSE,AuthzContract.ALGORITHM,r.bytes(),key)));
        }
        private byte[] bytes() {
            var body=new StringBuilder(String.join("\n",requestDigest,status.name(),observedStore==null?"-":observedStore.toString(),
                    Long.toString(observed),Long.toString(expires),keyId,Integer.toString(items.size())));
            for (var item:items) body.append('\n').append(item.opaqueRef()).append('\n').append(item.commitment());
            return body.toString().getBytes(StandardCharsets.US_ASCII);
        }
        public void verify(VersionChallenge request,String expected,PublicKey key,Instant now) {
            AuthzContract.check(expected.equals(keyId) && request.digest().equals(requestDigest) && signature!=null
                    && observed>=request.issued() && observed<=now.getEpochSecond() && now.getEpochSecond()<expires && expires<=request.expires()
                    && ServiceIdentityCrypto.verify(PURPOSE,AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),key),
                    AuthzErrorCode.PERMISSION_DENIED);
        }
        @Override public String toString() { return "HrHandoffCustomerVersionResult[受限]"; }
    }
    record AssetChallenge(CaseSource source,UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:marketing-to-customer:hr-handoff-customer-asset-cut:v1";
        public AssetChallenge {
            AuthzContract.require(source!=null && nonce!=null);
            AuthzContract.period(issued,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public static AssetChallenge issue(CaseSource source,UUID nonce,Instant now,String keyId,PrivateKey key) {
            var c=new AssetChallenge(source,nonce,now.getEpochSecond(),now.getEpochSecond()+10,keyId,null);
            return new AssetChallenge(source,nonce,c.issued,c.expires,keyId,ServiceIdentityCrypto.encodeSignature(
                    ServiceIdentityCrypto.sign(PURPOSE,AuthzContract.ALGORITHM,c.bytes(),key)));
        }
        private byte[] bytes() {
            return (source.canonical()+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId).getBytes(StandardCharsets.US_ASCII);
        }
        public void verify(String expected,PublicKey key,Instant now) {
            AuthzContract.check(expected.equals(keyId) && signature!=null && issued<=now.getEpochSecond() && now.getEpochSecond()<expires
                    && ServiceIdentityCrypto.verify(PURPOSE,AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),key),
                    AuthzErrorCode.PERMISSION_DENIED);
        }
        private String digest() {
            return AuthzCanonicalHash.bodyHash((new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature).getBytes(StandardCharsets.US_ASCII));
        }
        @Override public String toString() { return "HrHandoffCustomerAssetChallenge[受限]"; }
    }



    enum AssetStatus { UNKNOWN, OBSERVED_PROFILE_AND_OPEN_INQUIRY }

    /** 一个 Customer 物理读视图内的有证子集；不是当前接手资格、旧无主全集或整案确认。 */
    record AssetResult(String requestDigest,AssetStatus status,Long observedStore,List<ItemVersion> profiles,List<ItemVersion> inquiries,
            long observed,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:customer-to-marketing:hr-handoff-customer-asset-cut:v1";
        public AssetResult {
            AuthzContract.hash(requestDigest);
            AuthzContract.require(status!=null && profiles!=null && inquiries!=null && profiles.size()<=64 && inquiries.size()<=64);
            profiles=List.copyOf(profiles); inquiries=List.copyOf(inquiries);
            AuthzContract.require(status==AssetStatus.UNKNOWN ? observedStore==null && profiles.isEmpty() && inquiries.isEmpty()
                    : observedStore!=null && observedStore>0 && !profiles.isEmpty());
            ordered(profiles); ordered(inquiries);
            AuthzContract.period(observed,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private static void ordered(List<ItemVersion> rows) {
            for (int i=1;i<rows.size();i++) AuthzContract.require(rows.get(i-1).opaqueRef().compareTo(rows.get(i).opaqueRef())<0);
        }
        public static AssetResult issue(AssetChallenge request,AssetStatus status,Long store,List<ItemVersion> profiles,List<ItemVersion> inquiries,
                Instant now,String id,PrivateKey key) {
            var r=new AssetResult(request.digest(),status,store,profiles,inquiries,now.getEpochSecond(),request.expires(),id,null);
            return new AssetResult(r.requestDigest,r.status,r.observedStore,r.profiles,r.inquiries,r.observed,r.expires,id,
                    ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(PURPOSE,AuthzContract.ALGORITHM,r.bytes(),key)));
        }
        private byte[] bytes() {
            var body=new StringBuilder(String.join("\n",requestDigest,status.name(),observedStore==null?"-":observedStore.toString(),
                    Long.toString(observed),Long.toString(expires),keyId));
            append(body,profiles); append(body,inquiries);
            return body.toString().getBytes(StandardCharsets.US_ASCII);
        }
        private static void append(StringBuilder body,List<ItemVersion> rows) {
            body.append('\n').append(rows.size());
            for (var item:rows) body.append('\n').append(item.opaqueRef()).append('\n').append(item.commitment());
        }
        public void verify(AssetChallenge request,String expected,PublicKey key,Instant now) {
            AuthzContract.check(expected.equals(keyId) && request.digest().equals(requestDigest) && signature!=null
                    && observed>=request.issued() && observed<=now.getEpochSecond() && now.getEpochSecond()<expires && expires<=request.expires()
                    && ServiceIdentityCrypto.verify(PURPOSE,AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),key),
                    AuthzErrorCode.PERMISSION_DENIED);
        }
        @Override public String toString() { return "HrHandoffCustomerAssets[受限]"; }
    }
}
