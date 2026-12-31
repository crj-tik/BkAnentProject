package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.rag.ListingSigningIdentityRequest;
import com.bkanent.listing.customer.ListingSigningIdentityClient;
import com.bkanent.common.rpc.ListingSigningIdentityReceipt;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Objects;

@Service
public class ListingSigningPrecheckService {
    private final ListingDomainService listings;
    private final ListingSigningIdentityClient identities;

    public ListingSigningPrecheckService(ListingDomainService listings, ListingSigningIdentityClient identities) {
        this.listings = listings;
        this.identities = identities;
    }

    // Deliberately not cached or wrapped in a repeatable-read transaction: re-read after the network call.
    public Result preview(long listingId, Input in) {
        var proof = check(listingId, in);
        return new Result(listingId, proof.binding().version(), "IDENTITIES_PRECHECKED");
    }

    CheckedIdentity check(long listingId, Input in) {
        return checkOwner(listingId,in,null,null,false);
    }

    CheckedIdentity checkAfterReturnHandoff(long listingId,Input in,ListingHrReturnedSigning.Access access){
        if(access==null||!access.admits(listingId,AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity()))throw denied();
        return checkOwner(listingId,in,access.original(),access.originalBroker(),false);
    }

    CheckedIdentity checkAfterUnsignedHandoff(long listingId,Input in,ListingHrUnsignedSigning.Access access){
        if(access==null||!access.admits(listingId,AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity()))throw denied();
        return checkOwner(listingId,in,access.original(),access.originalBroker(),false);
    }

    CheckedIdentity checkForRegistration(long listingId,Input in) {
        return checkOwner(listingId,in,null,null,true);
    }
    CheckedIdentity checkAfterUnsignedHandoffForRegistration(long listingId,Input in,ListingHrUnsignedSigning.Access access) {
        if(access==null||!access.admits(listingId,AuthzRequestScope.actorId(),AuthzRequestScope.requireBrokerIdentity()))throw denied();
        return checkOwner(listingId,in,access.original(),access.originalBroker(),true);
    }

    CheckedIdentity studio(StudioSigningAction.Verified g){g.live();return checkOwner(g.t.listingId(),g.input(),null,null,false,g);}
    void studioRead(com.bkanent.common.listing.StudioSigningPreparation.Read q,com.bkanent.common.authz.AuthzResponse auth,long expires){
        var t=q.target();long user=AuthzRequestScope.actorId(),broker=AuthzRequestScope.requireBrokerIdentity();var first=current(t.listingId(),user,broker);
        if(first.version()!=t.listingVersion())throw conflict();
        identities.studioPair(t,first.seller(),null,null,q,auth,expires);
        if(!first.equals(current(t.listingId(),user,broker)))throw conflict();
    }
    private CheckedIdentity checkOwner(long listingId,Input in,Long lineage,Long lineageBroker,boolean registration){
        return checkOwner(listingId,in,lineage,lineageBroker,registration,null);
    }
    private CheckedIdentity checkOwner(long listingId,Input in,Long lineage,Long lineageBroker,boolean registration,StudioSigningAction.Verified g){
        AuthzRequestScope.requireOperation(ListingSigningIdentityRequest.OPERATION);
        AuthzRequestScope.requireOperation(ListingSigningIdentityRequest.CUSTOMER_OPERATION);
        if (listingId <= 0 || in == null || in.buyerProfileId() == null || in.buyerProfileId() <= 0
                || in.expectedVersion() == null || in.expectedVersion() < 0 || in.requestId() == null
                || !in.requestId().matches("[A-Za-z0-9._:-]{1,96}")) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        long actor = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        // 房源核原属；Customer 仍由同一真实新会话发起 fresh 双方经办核验，不代入原人。
        long original=lineage==null?actor:lineage;
        long originalBroker=lineageBroker==null?broker:lineageBroker;
        var first = current(listingId, original, originalBroker);
        if (first.version() != in.expectedVersion()) throw conflict();
        if (in.buyerProfileId() == first.seller()) throw denied();
        var project=registration?com.bkanent.listing.model.ListingPhysicalAddress.project(listings.getById(listingId)):null;
        if(registration&&project==null)throw ListingDelistConflict.PHYSICAL_IDENTITY_REQUIRED.failure();
        var receipt=g!=null?identities.studioPair(g.t,first.seller(),g.c,g.d,null,null,g.until):registration?identities.verify(in.requestId(),listingId,first.version(),in.buyerProfileId(),first.seller(),project)
                :identities.verify(in.requestId(), listingId, first.version(), in.buyerProfileId(), first.seller());
        if(registration&&!project.equals(com.bkanent.listing.model.ListingPhysicalAddress.project(listings.getById(listingId))))throw conflict();
        if (!first.equals(current(listingId, original, originalBroker))) throw conflict();
        AuthzRequestScope.requireOperation(ListingSigningIdentityRequest.OPERATION);
        AuthzRequestScope.requireOperation(ListingSigningIdentityRequest.CUSTOMER_OPERATION);
        if (Instant.now().getEpochSecond() >= receipt.expiresAtEpochSecond()) throw new AuthzException(AuthzErrorCode.EXPIRED);
        return new CheckedIdentity(first, receipt);
    }

    Binding current(long id, long actor, long broker) {
        var listing = listings.getById(id);
        if (listing == null || !Integer.valueOf(0).equals(listing.getDeleted())
                || !Objects.equals(listing.getId(), id) || !"ON_SALE".equals(listing.getStatus())
                || listing.getVersion() == null || listing.getOwnerCustomerId() == null || listing.getOwnerCustomerId() < 1
                || actor < 1 || broker < 1) throw denied();
        if (listing.getOwnerUserId() == null ? !Objects.equals(listing.getBrokerId(), broker)
                : !Objects.equals(listing.getOwnerUserId(), actor)) throw denied();
        return new Binding(listing.getVersion(), listing.getOwnerCustomerId());
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    public record Input(Long buyerProfileId, Long expectedVersion, String requestId) {}
    public record Result(long listingId, long listingVersion, String status) {}
    record Binding(long version, long seller) {}
    record CheckedIdentity(Binding binding, ListingSigningIdentityReceipt receipt) {}
}
