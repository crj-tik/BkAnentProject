package com.bkanent.common.authz;

import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 只核 Agent 独立待首次确认账源，不续办、登陆、重发或签收。 */
public interface HrHandoffAgentPrepareRpc {
    String GROUP="handoff-hr-agent-first-prepare-isolated-v1";
    String VERSION="1.0";
    String SWITCH="handoff.hr-rehearsal.agent-first-prepare-enabled";
    Reply inspect(Request request);
    enum State { UNPROVEN, EXACT }

    record Subject(CaseSource exactCase) implements Serializable {
        public Subject { AuthzContract.require(exactCase!=null); }
        private String canonical() {
            return String.join("\n",exactCase.caseRef().toString(),Long.toString(exactCase.company()),Long.toString(exactCase.outgoing()),
                    Long.toString(exactCase.receiver()),exactCase.registeredDigest());
        }
        @Override public String toString() { return "HrHandoffAgentPrepareSubject[受限]"; }
    }

    record Anchor(long department,String task,String commandHash,String draft,long revision,String draftHash,
                  String plan,long planVersion,String snapshot,String receipt,long deadlineMillis) {
        public Anchor {
            AuthzContract.require(department>0 && valid(task) && valid(draft) && revision>0 && valid(plan) && planVersion>0
                    && valid(receipt) && deadlineMillis>0);
            AuthzContract.hash(commandHash); AuthzContract.hash(draftHash); AuthzContract.hash(snapshot);
        }
        public String join(Subject subject) {
            return AuthzCanonicalHash.bodyHash(String.join("\n","hr-first-prepare-exact-join-v1",subject.canonical(),Long.toString(department),task,
                    commandHash,draft,Long.toString(revision),draftHash,plan,Long.toString(planVersion),snapshot,receipt,Long.toString(deadlineMillis))
                    .getBytes(StandardCharsets.US_ASCII));
        }
        private static boolean valid(String x) { return x!=null && x.matches("[A-Za-z0-9._:-]{1,128}"); }
        @Override public String toString() { return "HrHandoffAgentPrepareAnchor[受限]"; }
    }

    default ClickReply inspectOriginalClick(ClickRequest request) {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    enum ClickStage { ORIGINAL_WAIT_LOGIN, ORIGINAL_OUTCOME_UNKNOWN }

    /** 原准入与当前旧点击结果的本地对账输入，绝不单独出域。 */
    record ClickFact(ClickStage stage, Anchor originalPrepare, String click, String parentWait, String clickCommandHash,
                     String result, String attempt, String receipt, long deadline) {
        public ClickFact {
            AuthzContract.require(stage!=null && originalPrepare!=null && Anchor.valid(click) && Anchor.valid(parentWait)
                    && originalPrepare.receipt().equals(parentWait) && !click.equals(parentWait) && Anchor.valid(result));
            AuthzContract.hash(clickCommandHash);
            AuthzContract.require(stage==ClickStage.ORIGINAL_WAIT_LOGIN ? attempt==null && receipt==null && deadline>0
                    : Anchor.valid(attempt) && (receipt==null || Anchor.valid(receipt)) && deadline==0);
        }
        public String join(Subject subject) {
            return AuthzCanonicalHash.bodyHash(String.join("\n","hr-original-click-join-v1",originalPrepare.join(subject),
                    stage.name(),click,parentWait,clickCommandHash,result,attempt==null?"-":attempt,
                    receipt==null?"-":receipt,Long.toString(deadline)).getBytes(StandardCharsets.US_ASCII));
        }
        public String identity(Subject subject) {
            return String.join("\n",subject.canonical(),Long.toString(originalPrepare.department()),originalPrepare.task(),click);
        }
        /** 案内不透明定位；只是索引，必须配合同一版本摘要和正式授权。 */
        public String stationPointer(Subject subject) {
            return AuthzCanonicalHash.bodyHash(("hr-original-click-station-pointer:v1\n"+identity(subject)).getBytes(StandardCharsets.US_ASCII));
        }
        @Override public String toString() { return "HrHandoffAgentOldClickFact[受限]"; }
    }

    record Request(Subject source,UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:marketing-to-agent:hr-handoff-first-prepare-joins:v1";
        public Request {
            AuthzContract.require(source!=null && nonce!=null);
            AuthzContract.period(issued,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public static Request issue(Subject source,UUID nonce,Instant now,String keyId,PrivateKey key) {
            var c=new Request(source,nonce,now.getEpochSecond(),now.getEpochSecond()+10,keyId,null);
            return new Request(source,nonce,c.issued,c.expires,keyId,ServiceIdentityCrypto.encodeSignature(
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
        @Override public String toString() { return "HrHandoffAgentPrepareRequest[受限]"; }
    }

    record Reply(String requestDigest,State state,List<String> joins,long observed,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:agent-to-marketing:hr-handoff-first-prepare-joins:v1";
        public Reply {
            AuthzContract.hash(requestDigest);
            AuthzContract.require(state!=null && joins!=null && joins.size()<=64 && (state!=State.UNPROVEN || joins.isEmpty()));
            joins=List.copyOf(joins);
            for (int i=0;i<joins.size();i++) {
                AuthzContract.hash(joins.get(i));
                if (i>0) AuthzContract.require(joins.get(i-1).compareTo(joins.get(i))<0);
            }
            AuthzContract.period(observed,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public static Reply issue(Request request,State state,List<String> joins,Instant now,long expires,String id,PrivateKey key) {
            var r=new Reply(request.digest(),state,joins,now.getEpochSecond(),expires,id,null);
            return new Reply(r.requestDigest,r.state,r.joins,r.observed,r.expires,id,
                    ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(PURPOSE,AuthzContract.ALGORITHM,r.bytes(),key)));
        }
        public void verify(Request request,String expected,PublicKey key,Instant now) {
            AuthzContract.check(expected.equals(keyId) && request.digest().equals(requestDigest) && signature!=null
                    && observed>=request.issued() && observed<=now.getEpochSecond() && now.getEpochSecond()<expires
                    && expires<=request.expires()
                    && ServiceIdentityCrypto.verify(PURPOSE,AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),key),
                    AuthzErrorCode.PERMISSION_DENIED);
        }
        private byte[] bytes() {
            return (String.join("\n",requestDigest,state.name(),Long.toString(observed),Long.toString(expires),keyId,Integer.toString(joins.size()))
                    +"\n"+String.join("\n",joins)).getBytes(StandardCharsets.US_ASCII);
        }
        @Override public String toString() { return "HrHandoffAgentPrepareReply[受限]"; }
    }

    record ClickRequest(Subject source,UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:marketing-to-agent:hr-handoff-original-publish-observation:v1";
        public ClickRequest {
            AuthzContract.require(source!=null && nonce!=null);
            AuthzContract.period(issued,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public static ClickRequest issue(Subject source,UUID nonce,Instant now,String keyId,PrivateKey key) {
            var c=new ClickRequest(source,nonce,now.getEpochSecond(),now.getEpochSecond()+10,keyId,null);
            return new ClickRequest(source,nonce,c.issued,c.expires,keyId,ServiceIdentityCrypto.encodeSignature(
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
        @Override public String toString() { return "HrHandoffAgentPrepareClickRequest[受限]"; }
    }

    record ClickReply(String requestDigest,State state,List<String> joins,long observed,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:agent-to-marketing:hr-handoff-original-publish-observation:v1";
        public ClickReply {
            AuthzContract.hash(requestDigest);
            AuthzContract.require(state!=null && joins!=null && joins.size()<=64 && (state!=State.UNPROVEN || joins.isEmpty()));
            joins=List.copyOf(joins);
            for (int i=0;i<joins.size();i++) {
                AuthzContract.hash(joins.get(i));
                if (i>0) AuthzContract.require(joins.get(i-1).compareTo(joins.get(i))<0);
            }
            AuthzContract.period(observed,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public static ClickReply issue(ClickRequest request,State state,List<String> joins,Instant now,long expires,String id,PrivateKey key) {
            var r=new ClickReply(request.digest(),state,joins,now.getEpochSecond(),expires,id,null);
            return new ClickReply(r.requestDigest,r.state,r.joins,r.observed,r.expires,id,
                    ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(PURPOSE,AuthzContract.ALGORITHM,r.bytes(),key)));
        }
        public void verify(ClickRequest request,String expected,PublicKey key,Instant now) {
            AuthzContract.check(expected.equals(keyId) && request.digest().equals(requestDigest) && signature!=null
                    && observed>=request.issued() && observed<=now.getEpochSecond() && now.getEpochSecond()<expires
                    && expires<=request.expires()
                    && ServiceIdentityCrypto.verify(PURPOSE,AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),key),
                    AuthzErrorCode.PERMISSION_DENIED);
        }
        private byte[] bytes() {
            return (String.join("\n",requestDigest,state.name(),Long.toString(observed),Long.toString(expires),keyId,Integer.toString(joins.size()))
                    +"\n"+String.join("\n",joins)).getBytes(StandardCharsets.US_ASCII);
        }
        @Override public String toString() { return "HrHandoffAgentPrepareClickReply[受限]"; }
    }
}
