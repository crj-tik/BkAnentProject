package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** 新调店案的后台事实，不是接手许可、签收、审批或可独立转发的令牌。 */
public record MarketingHandoffEffectiveMove(Fact fact,String identityHash,String keyId,String signature) implements Serializable {
    private static final String DOMAIN="bkanent:auth:handoff-effective-store-move:v1";
    private static final String PREFIX="handoff-move:";
    private static final Pattern LOCATOR=Pattern.compile(PREFIX+"([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}):([1-9][0-9]{0,18})");
    public MarketingHandoffEffectiveMove {
        Objects.requireNonNull(fact);
        AuthzContract.hash(identityHash);
        AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
    }

    public static boolean reserved(MarketingHandoffIdentityCommand command) {
        return command.evidenceCode().startsWith(PREFIX);
    }
    public static Locator locator(MarketingHandoffIdentityCommand command) {
        check(command.action()==MarketingHandoffIdentityCommand.Action.ASSIGN);
        var match=LOCATOR.matcher(command.evidenceCode());
        check(match.matches());
        try { return new Locator(UUID.fromString(match.group(1)),Long.parseLong(match.group(2))); }
        catch (IllegalArgumentException malformed) { throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    }
    public static String assignmentCode(UUID event,long dutyVersion) {
        check(event!=null && dutyVersion>0);
        return PREFIX+event+":"+dutyVersion;
    }
    public static UUID dutyEvent(MarketingHandoffIdentityCommand command) {
        check(command.action()==MarketingHandoffIdentityCommand.Action.VERIFY_DUTY);
        String prefix="handoff-duty:";
        check(command.evidenceCode().startsWith(prefix));
        try {
            UUID id=UUID.fromString(command.evidenceCode().substring(prefix.length()));
            check(dutyCode(id).equals(command.evidenceCode()));
            return id;
        } catch (IllegalArgumentException malformed) { throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    }
    public static String dutyCode(UUID event) {
        return "handoff-duty:"+Objects.requireNonNull(event);
    }

    public static MarketingHandoffEffectiveMove issue(Fact fact,MarketingHandoffIdentityCommand command,
            MarketingHandoffIdentityReceipt identity,String id,PrivateKey key) {
        requireSubject(fact,command,identity);
        check(id.equals(identity.keyId()));
        var unsigned=new MarketingHandoffEffectiveMove(fact,hash(identity.signature()),id,null);
        return new MarketingHandoffEffectiveMove(fact,unsigned.identityHash,id,ServiceIdentityCrypto.encodeSignature(
                ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,unsigned.payload(),key)));
    }

    public void verify(MarketingHandoffIdentityCommand command,MarketingHandoffIdentityReceipt identity,Map<String,PublicKey> keys) {
        requireSubject(fact,command,identity);
        var key=keys.get(keyId);
        // 人员回执须由现有入口验证签名、命令和短时效，事件证不能单独使用。
        check(key!=null && signature!=null && keyId.equals(identity.keyId()) && identityHash.equals(hash(identity.signature()))
                && ServiceIdentityCrypto.verify(DOMAIN,AuthzContract.ALGORITHM,payload(),ServiceIdentityCrypto.decodeSignature(signature),key));
    }
    private static void requireSubject(Fact fact,MarketingHandoffIdentityCommand command,MarketingHandoffIdentityReceipt identity) {
        check(identity!=null && identity.signature()!=null && identity.outgoing()!=null && identity.outgoing().accountActive() && identity.receiver()!=null
                && locator(command).event().equals(fact.event()) && fact.outgoing()==command.outgoing()
                && fact.outgoing()==identity.outgoing().user() && identity.receiver().user()==command.receiver()
                && fact.company()==identity.outgoing().company() && fact.company()==identity.receiver().company()
                && fact.effectiveAt().getEpochSecond()<=identity.issuedAt());
    }
    private byte[] payload() {
        return String.join("\n",fact.event().toString(),Long.toString(fact.company()),Long.toString(fact.outgoing()),
                Long.toString(fact.originalStore()),Long.toString(fact.originalMembership()),Long.toString(fact.originalBusinessStore()),
                Long.toString(fact.originalMappingRevision()),Long.toString(fact.destinationStore()),Long.toString(fact.destinationMembership()),
                fact.effectiveAt().toString(),identityHash,keyId).getBytes(StandardCharsets.US_ASCII);
    }
    private static String hash(String value) { return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.US_ASCII)); }
    private static void check(boolean ok) { AuthzContract.check(ok,AuthzErrorCode.PERMISSION_DENIED); }
    @Override public String toString() { return "MarketingHandoffEffectiveMove[受限]"; }

    public record Locator(UUID event,long dutyVersion) { }
    public record Fact(UUID event,long company,long outgoing,long originalStore,long originalMembership,
                       long originalBusinessStore,long originalMappingRevision,long destinationStore,long destinationMembership,
                       Instant effectiveAt) implements Serializable {
        public Fact {
            AuthzContract.require(event!=null && company>0 && outgoing>0 && originalStore>0 && originalMembership>0
                    && originalBusinessStore>0 && originalMappingRevision>0 && destinationStore>0 && destinationMembership>0
                    && originalStore!=destinationStore && originalMembership!=destinationMembership && effectiveAt!=null);
        }
        @Override public String toString() { return "EffectiveMoveFact[受限]"; }
    }
    public record VerifiedAssignment(MarketingHandoffIdentityReceipt identity,MarketingHandoffEffectiveMove move) implements Serializable {
        @Override public String toString() { return "EffectiveMoveAssignment[受限]"; }
    }
}
