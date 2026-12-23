package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 只读复核已经受理的一笔候补，不带用户会话，也不返回档案、经纪人资料或办理许可。 */
public final class SigningWaitlistQualification {
    private SigningWaitlistQualification() {}
    public static final String AUTH_SWITCH="auth.authorization.signing-waitlist-current-check-enabled";
    public static final String CUSTOMER_SWITCH="customer.signing-waitlist-current-check-enabled";
    public static final String LISTING="listing-master-service", AUTH="auth-service", CUSTOMER="customer-service";
    public static final String CUSTOMER_COMMAND="listing-signing-waitlist-current:v1";
    private static final String PROOF="bkanent:signing-waitlist-current:v1";
    public enum Outcome { ELIGIBLE, INELIGIBLE, UNKNOWN }
    public enum Mode { SINGLE, DUAL }
    public record Party(long profileId,String attestationId,long revision) implements Serializable {
        public Party {
            validUuid(attestationId);
            AuthzContract.require(profileId>0&&revision>=0);
        }
        private String canonical(){return profileId+":"+attestationId+":"+revision;}
    }
    public record Target(UUID order,long orderVersion,long listing,UUID saleReview,long company,long originalStore,
                         long handler,long handlerBroker,long sellerUser,long sellerBroker,Mode mode,Party buyer,Party seller,
                         String intakeDigest) implements Serializable {
        public Target {
            AuthzContract.require(order!=null&&saleReview!=null&&orderVersion>0&&listing>0&&company>0&&originalStore>0
                    &&handler>0&&handlerBroker>0&&sellerUser>0&&sellerBroker>0&&mode!=null
                    &&buyer!=null&&seller!=null&&buyer.profileId()!=seller.profileId()
                    &&!buyer.attestationId().equals(seller.attestationId()));
            AuthzContract.hash(intakeDigest);
        }
        public String digest(){
            return AuthzCanonicalHash.bodyHash(String.join("\n",CUSTOMER_COMMAND,order.toString(),Long.toString(orderVersion),
                Long.toString(listing),saleReview.toString(),Long.toString(company),Long.toString(originalStore),
                Long.toString(handler),Long.toString(handlerBroker),Long.toString(sellerUser),Long.toString(sellerBroker),
                mode.name(),buyer.canonical(),seller.canonical(),intakeDigest).getBytes(StandardCharsets.US_ASCII));
        }
        @Override public String toString(){return "SigningWaitlistQualification.Target[受限]";}
    }
    public static List<String> buyerOperations(Mode mode){
        return mode==Mode.SINGLE?List.of("listing.signing.write.own","listing.signing.precheck.own","customer.signing.identity.own"):
            List.of(SigningBrokerPair.RECEIVE,"listing.signing.collaboration.buyer.confirm.own","customer.signing.identity.own");
    }
    public record SignedResult(String issuer,String target,String nonce,Outcome outcome,long issued,long expires,String keyId,String signature) implements Serializable {
        public SignedResult {
            AuthzContract.hash(target);AuthzContract.require((AUTH.equals(issuer)||CUSTOMER.equals(issuer))&&nonce!=null&&outcome!=null);
            AuthzContract.period(issued,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        public static SignedResult sign(String issuer,Target target,CallerProof request,Outcome outcome,Instant clock,String keyId,PrivateKey key) {
            var current=new SignedResult(issuer,target.digest(),request.nonce(),outcome,clock.getEpochSecond(),request.expiresAtEpochSecond(),keyId,null);
            return new SignedResult(issuer,current.target,current.nonce,outcome,current.issued,current.expires,keyId,ServiceIdentityCrypto.encodeSignature(
                ServiceIdentityCrypto.sign(PROOF,AuthzContract.ALGORITHM,current.bytes(),key)));
        }
        public Outcome verify(String expectedIssuer,Target request,CallerProof caller,Map<String,PublicKey> keys,Instant now) {
            PublicKey key=keys.get(keyId);
            AuthzContract.check(expectedIssuer.equals(issuer)&&expectedIssuer.equals(caller.audience())&&request.digest().equals(target)&&caller.nonce().equals(nonce)&&issued>=caller.issuedAtEpochSecond()
                    &&issued<=now.getEpochSecond()&&expires<=caller.expiresAtEpochSecond()&&now.getEpochSecond()<expires
                    &&key!=null&&signature!=null&&ServiceIdentityCrypto.verify(PROOF,AuthzContract.ALGORITHM,
                        bytes(),ServiceIdentityCrypto.decodeSignature(signature),key),AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            return outcome;
        }
        private byte[] bytes(){return String.join("\n",issuer,target,nonce,outcome.name(),Long.toString(issued),Long.toString(expires),keyId)
                .getBytes(StandardCharsets.US_ASCII);}
        @Override public String toString(){return "SigningWaitlistQualification.SignedResult[受限]";}
    }
    private static void validUuid(String id){
        try{if(id==null||!UUID.fromString(id).toString().equals(id))throw new IllegalArgumentException();}
        catch(IllegalArgumentException malformed){throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    }
}
