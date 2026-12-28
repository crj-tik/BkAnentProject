package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** 历史实看专用短证据；当前复核门店不是发生日的业绩门店。 */
public final class ViewingHistoryReviewProof {
    public static final String PROFILE = "viewing-history-rehearsal";
    public static final String APP = "customer-service";
    public static final String SUBMIT = "customer.viewing.write.own";
    public static final String REVIEW = "customer.viewing.history.review";
    public static final String BASE = "/customers/viewing-history/requests";
    public static final String ANOMALY_READ = "customer.viewing.anomaly.read.exact";
    public static final String ANOMALIES = BASE + "/anomalies";
    public static final String GROUP = "customer-viewing-history-isolated";
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    private static final String DOMAIN = "bkanent:auth:customer:viewing-history:v1";
    private ViewingHistoryReviewProof() { }

    public enum Phase { SUBMIT, REVIEW, READ_REVIEW, REVIEW_QUEUE, READ_ANOMALY, ANOMALY_QUEUE }

    public static YearMonth month(long milliseconds) {
        return YearMonth.from(Instant.ofEpochMilli(milliseconds).atZone(BEIJING));
    }

    public record Target(Phase phase, long brokerActor, long brokerId, UUID recordId, long revision,
                         List<Long> occurrences, String recordDigest, String sourceKind, Long listingId) implements Serializable {
        public Target(Phase phase, long brokerActor, long brokerId, UUID recordId, long revision,
                      List<Long> occurrences, String recordDigest) {
            this(phase,brokerActor,brokerId,recordId,revision,occurrences,recordDigest,null,null);
        }
        public Target {
            AuthzContract.require(phase!=null && occurrences!=null);
            if(phase==Phase.REVIEW_QUEUE || phase==Phase.ANOMALY_QUEUE) {
                AuthzContract.require(brokerActor==0 && brokerId==0 && revision==0 && recordId==null && occurrences.isEmpty());
            } else {
                AuthzContract.require(brokerActor>0 && brokerId>0 && revision>=1
                        && ((phase!=Phase.REVIEW && phase!=Phase.READ_REVIEW) || recordId!=null));
                AuthzContract.require(!occurrences.isEmpty() && occurrences.size()<=20 && occurrences.stream().allMatch(x->x!=null && x>0));
            }
            occurrences = List.copyOf(occurrences);
            if (phase == Phase.READ_ANOMALY) {
                AuthzContract.require(recordId!=null && revision==1 && occurrences.size()==1 && listingId!=null && listingId>0
                        && ("FORMAL".equals(sourceKind) || "TEMPORARY".equals(sourceKind)));
            } else AuthzContract.require(sourceKind==null && listingId==null);
            if(!occurrences.isEmpty()) {
                var first=month(occurrences.get(0));
                AuthzContract.require(occurrences.stream().allMatch(x->first.equals(month(x))));
            }
            AuthzContract.hash(recordDigest);
        }
        public boolean anomaly() { return phase==Phase.READ_ANOMALY || phase==Phase.ANOMALY_QUEUE; }
        public boolean queue() { return phase==Phase.REVIEW_QUEUE || phase==Phase.ANOMALY_QUEUE; }
        public boolean read() { return queue() || phase==Phase.READ_REVIEW || anomaly(); }
        public static Target reviewQueue() {
            return new Target(Phase.REVIEW_QUEUE,0,0,null,0,List.of(),sha("history-review-queue"),null,null);
        }
        public static Target anomalyQueue() { return new Target(Phase.ANOMALY_QUEUE,0,0,null,0,List.of(),sha("viewing-anomaly-queue"),null,null); }
        public String path() { return phase==Phase.ANOMALY_QUEUE ? ANOMALIES : anomaly() ? ANOMALIES+"/"+sourceKind+"/"+recordId+"/"+listingId
                : queue() ? BASE+"/review" : phase==Phase.READ_REVIEW ? BASE+"/"+recordId+"/review-material"
                : phase==Phase.REVIEW ? BASE+"/"+recordId+"/decision" : recordId==null ? BASE : BASE+"/"+recordId+"/resubmit"; }
        public String operation() { return anomaly() ? ANOMALY_READ : phase==Phase.SUBMIT ? SUBMIT : REVIEW; }
        public AuthzRpcOperation rpcOperation() { return anomaly() ? AuthzRpcOperation.CHECK_CUSTOMER_VIEWING_ANOMALY
                : AuthzRpcOperation.CHECK_CUSTOMER_VIEWING_HISTORY; }
        String canonical() {
            return phase + ":" + brokerActor + ":" + brokerId + ":" + (recordId == null ? "-" : recordId)
                    + ":" + revision + ":" + occurrences.stream().map(String::valueOf).collect(Collectors.joining(",")) + ":" + recordDigest
                    + (phase==Phase.READ_ANOMALY?":"+sourceKind+":"+listingId:"");
        }
        @Override public String toString() { return "HistoricalViewingTarget[受限]"; }
    }

    public record Request(Target target, AuthzResponse ingress, RequestBinding original,
                          String credentialDigest) implements Serializable {
        public Request {
            AuthzContract.require(target != null && ingress != null && original != null);
            AuthzContract.hash(credentialDigest);
        }
        public String hash() {
            return sha(DOMAIN + "\n" + AuthzCanonicalHash.signedResponseHash(ingress) + "\n"
                    + AuthzCanonicalHash.requestBindingHash(original) + "\n" + target.canonical());
        }
        public void requireOriginal(Instant now) {
            var c = ingress.context();
            check("gateway".equals(original.callerService()) && APP.equals(original.audience()) && APP.equals(c.audience())
                    && (target.read()?"GET":"POST").equals(original.method()) && target.path().equals(original.targetPath())
                    && (!target.read() || AuthzCanonicalHash.bodyHash(new byte[0]).equals(original.bodyHash()))
                    && target.path().equals(original.originalPath()) && (target.queue() || target.phase()==Phase.READ_REVIEW || original.query().isEmpty())
                    && original.runId() == null && original.sessionId() == null && c.runId() == null && c.sessionId() == null
                    && original.requestId().equals(c.requestId()) && original.nonce().equals(c.nonce())
                    && original.policyDigest().equals(c.policyDigest())
                    && c.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest, original))
                    && now.getEpochSecond() < original.expiresAtEpochSecond()
                    && AuthzOperationPolicy.allows(target.operation(), c.allowedOperations(), ingress.snapshot().permissions()));
            if(target.phase()==Phase.READ_REVIEW) check(original.query().isEmpty() || original.query().size()==1
                    && original.query().get(0).name().equals("revision") && original.query().get(0).value().equals(Long.toString(target.revision())));
            if(target.queue()) check(original.query().stream().map(RequestBinding.QueryParameter::name).distinct().count()==original.query().size()
                    && original.query().stream().allMatch(q->q.name().equals("limit")||q.name().equals("before")));
            if(target.phase()==Phase.READ_ANOMALY) check(target.occurrences().get(0)<=now.toEpochMilli());
            else if(!target.queue()) check(month(target.occurrences().get(0)).isBefore(month(now.toEpochMilli())));
        }
        @Override public String toString() { return "HistoricalViewingAuthorization[受限]"; }
    }

    public interface Rpc {
        Receipt verify(Request request, CallerProof caller);
    }

    public record Day(long occurredMs, ListingRegistrationDayStoreReceipt.Store attributed,
                      ListingRegistrationDayStoreReceipt.Store workingAtEvent) implements Serializable {
        public Day { AuthzContract.require(occurredMs > 0 && attributed != null && workingAtEvent != null); }
        String canonical() { return occurredMs + ":" + store(attributed) + ":" + store(workingAtEvent); }
    }

    public record BrokerRef(long actor,long brokerId) implements Serializable {
        public BrokerRef { AuthzContract.require(actor>0 && brokerId>0); }
    }

    public record Receipt(String requestHash, String callerHash, long actor, long company,
                          long currentBrokerStoreOrg, List<Day> days, long issuedAt, long expiresAt,
                          String keyId, String signature,List<BrokerRef> managerBrokers) implements Serializable {
        public Receipt(String requestHash,String callerHash,long actor,long company,long currentBrokerStoreOrg,
                List<Day> days,long issuedAt,long expiresAt,String keyId,String signature) {
            this(requestHash,callerHash,actor,company,currentBrokerStoreOrg,days,issuedAt,expiresAt,keyId,signature,List.of());
        }
        public Receipt {
            AuthzContract.hash(requestHash); AuthzContract.hash(callerHash);
            AuthzContract.require(actor > 0 && company > 0 && currentBrokerStoreOrg > 0 && days != null
                    && days.size()<=20 && days.stream().allMatch(java.util.Objects::nonNull));
            days=List.copyOf(days); managerBrokers=managerBrokers==null?List.of():List.copyOf(managerBrokers);
            AuthzContract.require(managerBrokers.stream().distinct().count()==managerBrokers.size()
                    && (days.isEmpty() || managerBrokers.isEmpty()));
            AuthzContract.period(issuedAt, expiresAt, 5);
            AuthzContract.signature(AuthzContract.ALGORITHM, keyId, signature);
        }
        public static Receipt issue(Request request, CallerProof caller, long actor, long company,
                                    long currentBrokerStoreOrg, List<Day> days, Instant now,
                                    String keyId, PrivateKey key) {
            return issue(request,caller,actor,company,currentBrokerStoreOrg,days,List.of(),now,keyId,key);
        }
        public static Receipt issue(Request request,CallerProof caller,long actor,long company,long currentBrokerStoreOrg,
                                List<Day> days,List<BrokerRef> managerBrokers,Instant now,String keyId,PrivateKey key) {
            long until = Math.min(now.getEpochSecond() + 5, deadline(request, caller));
            if (now.getEpochSecond() >= until) throw new AuthzException(AuthzErrorCode.EXPIRED);
            var unsigned = new Receipt(request.hash(), sha(caller.signature()), actor, company, currentBrokerStoreOrg,
                    days, now.getEpochSecond(), until, keyId, null,managerBrokers);
            unsigned.bound(request, caller);
            return new Receipt(unsigned.requestHash, unsigned.callerHash, actor, company, currentBrokerStoreOrg,
                    days, unsigned.issuedAt, until, keyId, ServiceIdentityCrypto.encodeSignature(
                        ServiceIdentityCrypto.sign(DOMAIN, AuthzContract.ALGORITHM, unsigned.payload(), key)),managerBrokers);
        }
        public void require(Request request, CallerProof caller, Map<String,PublicKey> keys, Instant now) {
            request.requireOriginal(now);
            PublicKey key = keys.get(keyId);
            check(signature != null && key != null && ServiceIdentityCrypto.verify(DOMAIN, AuthzContract.ALGORITHM,
                    payload(), ServiceIdentityCrypto.decodeSignature(signature), key));
            bound(request, caller);
            if (now.getEpochSecond() < issuedAt || now.getEpochSecond() >= expiresAt)
                throw new AuthzException(AuthzErrorCode.EXPIRED);
        }
        private void bound(Request request, CallerProof caller) {
            var c = request.ingress().context();
            check(requestHash.equals(request.hash()) && requestHash.equals(caller.requestHash())
                    && callerHash.equals(sha(caller.signature())) && caller.operation() == request.target().rpcOperation()
                    && APP.equals(caller.callerService()) && "auth-service".equals(caller.audience())
                    && !caller.requestId().equals(request.original().requestId()) && !caller.nonce().equals(request.original().nonce())
                    && issuedAt >= caller.issuedAtEpochSecond() && expiresAt <= deadline(request, caller)
                    && Long.toString(actor).equals(c.actorId()) && Long.valueOf(company).equals(c.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                    && Long.valueOf(currentBrokerStoreOrg).equals(c.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                    && days.stream().map(Day::occurredMs).toList().equals(request.target().occurrences())
                    && (request.target().queue() ? days.isEmpty() : managerBrokers.isEmpty()));
        }
        private byte[] payload() {
            String value=String.join("\n", requestHash, callerHash, Long.toString(actor), Long.toString(company),
                    Long.toString(currentBrokerStoreOrg), days.stream().map(Day::canonical).collect(Collectors.joining(",")),
                    Long.toString(issuedAt), Long.toString(expiresAt), keyId);
            if(days.isEmpty()) value+="\nQUEUE\n"+managerBrokers.stream().map(b->b.actor()+":"+b.brokerId()).collect(Collectors.joining(","));
            return value.getBytes(StandardCharsets.US_ASCII);
        }
        @Override public String toString() { return "HistoricalViewingAuthorityReceipt[受限]"; }
    }

    private static long deadline(Request r, CallerProof caller) {
        return Math.min(r.original().expiresAtEpochSecond(), Math.min(caller.expiresAtEpochSecond(), AuthzDeadlines.effectiveDeadline(
                r.ingress().context(), r.ingress().snapshot(), r.ingress().freshness())));
    }
    private static String store(ListingRegistrationDayStoreReceipt.Store store) {
        return store.membership()+":"+store.organization()+":"+store.business()+":"+store.mappingVersion();
    }
    private static String sha(String value) { return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.US_ASCII)); }
    private static void check(boolean ok) { AuthzContract.check(ok, AuthzErrorCode.PERMISSION_DENIED); }
}
