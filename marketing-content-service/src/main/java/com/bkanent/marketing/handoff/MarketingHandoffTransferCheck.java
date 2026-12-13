package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.ListingHandoffTransferReceipt;
import com.bkanent.common.authz.ListingHandoffTransferRequest;
import com.bkanent.common.authz.ListingHandoffTransferRpc;
import com.bkanent.common.authz.RequestBinding;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;

/** 只核对过户证明，不提供授权、签收或发布；默认不注册传输或密钥。 */
final class MarketingHandoffTransferCheck {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final MarketingHandoffJointArchive archive;
    private final ListingHandoffTransferRpc listing;
    private final Map<String, PublicKey> listingKeys;
    private final String serviceKeyId;
    private final PrivateKey serviceKey;
    private final Clock clock;

    MarketingHandoffTransferCheck(MarketingHandoffJointArchive archive, ListingHandoffTransferRpc listing,
            Map<String, PublicKey> listingKeys, String serviceKeyId, PrivateKey serviceKey, Clock clock) {
        this.archive = Objects.requireNonNull(archive);
        this.listing = Objects.requireNonNull(listing);
        this.listingKeys = Map.copyOf(listingKeys);
        this.serviceKeyId = Objects.requireNonNull(serviceKeyId);
        this.serviceKey = Objects.requireNonNull(serviceKey);
        this.clock = Objects.requireNonNull(clock);
    }

    void verify(ListingHandoffTransferRequest.Selection selection, RequestBinding original, String credentialDigest) {
        var ingress = AuthzRequestScope.requireCurrent();
        selection.requireOriginal(original, credentialDigest, ingress, clock.instant());
        var ref = new MarketingHandoffJointArchive.Ref(selection.assignment(), selection.department(), selection.archiveVersion());
        var prepared = archive.prepareTransferCheck(selection.outgoing(), ref, selection.receiver(), selection.decisionId());
        var at = clock.instant();
        long expires = Math.min(prepared.until().getEpochSecond(), original.expiresAtEpochSecond());
        var request = new ListingHandoffTransferRequest(selection, prepared.subject(), expires);
        request.requireOriginal(original, credentialDigest, ingress, at);
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        var proof = AuthzSignature.sign(new CallerProof(ListingHandoffTransferRequest.MARKETING,
                ListingHandoffTransferRequest.LISTING, AuthzRpcOperation.CHECK_MARKETING_HANDOFF_TRANSFER,
                request.subject().requestNonce().toString(), request.callerHash(ingress),
                Base64.getUrlEncoder().withoutPadding().encodeToString(random),
                at.getEpochSecond(), expires, AuthzContract.ALGORITHM, serviceKeyId, null), serviceKey);
        final ListingHandoffTransferReceipt receipt;
        try {
            receipt = listing.check(request, original, credentialDigest, ingress, proof);
        } catch (AuthzException rejected) {
            throw rejected;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        if (receipt == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        // 回包必须仍在原请求内，而且回包期间的权利撤回、已起 MQ 或归档变更都要拒绝。
        if (AuthzRequestScope.requireCurrent() != ingress) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var deadline = Instant.ofEpochSecond(expires);
        receipt.verify(prepared.subject(), deadline, listingKeys, clock.instant());
        archive.recheckTransferCheck(prepared, ref);
        var checkedAt = clock.instant();
        request.requireOriginal(original, credentialDigest, ingress, checkedAt);
        receipt.verify(prepared.subject(), deadline, listingKeys, checkedAt);
    }
}
