package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Map;

/** 双经纪协作的内部组织证明；不包含客户资料或通用人员目录。 */
public final class SigningBrokerPair {
    public static final String LISTING = "listing-master-service";
    public static final String AUTH = "auth-service";
    public static final String INVITE = "listing.signing.collaboration.invite.own";
    public static final String RECEIVE = "listing.signing.collaboration.receive.own";
    private static final String DOMAIN = "bkanent:listing-signing-broker-pair:v1";

    private SigningBrokerPair() { }

    public record Request(long listingId,long listingVersion,long otherUserId,boolean sellerSide,boolean storeForInvite) implements Serializable {
        public Request(long listingId,long listingVersion,long otherUserId,boolean sellerSide){
            this(listingId,listingVersion,otherUserId,sellerSide,false);
        }
        public Request {
            AuthzContract.require(listingId>0&&listingVersion>=0&&otherUserId>0&&(!storeForInvite||sellerSide));
        }
    }

    public static String hash(Request request, AuthzResponse actor) {
        // 签名固定房源、版本、对方及原请求，不能替换任何一项。
        return AuthzCanonicalHash.bodyHash((DOMAIN + "\n" + request.listingId() + "\n" + request.listingVersion()
                + "\n" + request.otherUserId() + "\n" + request.sellerSide() + "\n"
                + AuthzCanonicalHash.signedResponseHash(actor)+(request.storeForInvite()?"\nscoped-invite-store-v1":"")).getBytes(StandardCharsets.UTF_8));
    }

    public record Receipt(long companyId, long sellerBrokerId, long buyerBrokerId, long expiresAtEpochSecond,
                          String keyId,String signature,Long inviteBuyerStore) implements Serializable {
        public Receipt(long company,long seller,long buyer,long expires,String keyId,String signature){
            this(company,seller,buyer,expires,keyId,signature,null);
        }
        @Override public String toString() { return "SigningBrokerPair.Receipt[REDACTED]"; }

        public void requireLive(Instant now) {
            AuthzContract.check(now.getEpochSecond() < expiresAtEpochSecond, AuthzErrorCode.EXPIRED);
        }
    }

    public static Receipt sign(long company, long sellerBroker, long buyerBroker, long expiry, String keyId,
                               CallerProof proof, PrivateKey key) {
        return sign(company,sellerBroker,buyerBroker,expiry,keyId,proof,key,null);
    }

    public static Receipt sign(long company,long sellerBroker,long buyerBroker,long expiry,String keyId,CallerProof proof,
                               PrivateKey key,Long inviteBuyerStore){
        var receipt=new Receipt(company,sellerBroker,buyerBroker,expiry,keyId,null,inviteBuyerStore);
        return new Receipt(company,sellerBroker,buyerBroker,expiry,keyId,ServiceIdentityCrypto.encodeSignature(
                ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,payload(receipt,proof),key)),inviteBuyerStore);
    }

    public static Receipt verify(Receipt receipt, CallerProof proof, Map<String, PublicKey> keys, Instant now) {
        try {
            AuthzContract.check(receipt != null && receipt.keyId() != null && receipt.companyId() > 0
                    && receipt.sellerBrokerId() > 0 && receipt.buyerBrokerId() > 0
                    && receipt.sellerBrokerId() != receipt.buyerBrokerId()
                    && (receipt.inviteBuyerStore()==null||receipt.inviteBuyerStore()>0)
                    && receipt.expiresAtEpochSecond() <= proof.expiresAtEpochSecond()
                    && keys.containsKey(receipt.keyId()), AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            AuthzContract.check(ServiceIdentityCrypto.verify(DOMAIN, AuthzContract.ALGORITHM, payload(receipt, proof),
                    ServiceIdentityCrypto.decodeSignature(receipt.signature()), keys.get(receipt.keyId())),
                    AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            receipt.requireLive(now);
            return receipt;
        } catch (IllegalArgumentException invalid) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private static byte[] payload(Receipt r, CallerProof proof) {
        return (proof.requestHash() + "\n" + proof.nonce() + "\n" + r.companyId() + "\n" + r.sellerBrokerId()
                + "\n" + r.buyerBrokerId() + "\n" + r.expiresAtEpochSecond() + "\n" + r.keyId()
                +(r.inviteBuyerStore()==null?"":"\ninvite-original-store-v1\n"+r.inviteBuyerStore()))
                .getBytes(StandardCharsets.UTF_8);
    }
}
