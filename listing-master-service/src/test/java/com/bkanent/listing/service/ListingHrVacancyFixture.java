package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

public final class ListingHrVacancyFixture {
    private ListingHrVacancyFixture(){}
    public record Native(HrHandoffListingVacantRpc rpc,HrHandoffListingVacantRpc.ScopeRequest inquire,DomainReceipt prepared,
                         HrHandoffListingVacantRpc.Order effect,Pin listing,Clock clock,AtomicBoolean release){}
    public static Native prepare(JdbcTemplate j,ListingSigningCollaborationService collaboration) throws Exception {
        j.execute("SET MODE MySQL");
        for(var sql:Files.readString(Path.of("../scripts/verification/fixtures/listing-hr-vacant-scope.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","")
                .replace(",KEY ix_listing_hr_scope_actor(actor_id,company_id,original_store)","").split(";\\s*\\n"))
            if(!sql.isBlank())j.execute(sql);
        // 非本用例实际写入口的家族使用现有表列同名的 H2 投影；不合成任何活动房源、过户或其它域收据。
        j.execute("CREATE TABLE IF NOT EXISTS listing_application(application_id CHAR(36),actor_user_id BIGINT,submitted_owner_user_id BIGINT)");
        j.execute("CREATE TABLE IF NOT EXISTS listing_transfer_submission(submission_id CHAR(36),actor_user_id BIGINT)");
        for(var t:List.of("listing_hr_appointment_handler","listing_hr_temporary_appointment_handler","listing_hr_collaboration_buyer_handler",
                "listing_hr_signing_followup","listing_hr_returned_signing_handler","listing_hr_unsigned_signing_handler","listing_hr_transfer_handler"))
            j.execute("CREATE TABLE IF NOT EXISTS "+t+"(next_actor BIGINT)");
        j.execute("CREATE TABLE IF NOT EXISTS listing_hr_collaboration_registration_buyer(actual_buyer BIGINT)");
        j.execute("CREATE TABLE IF NOT EXISTS listing_hr_application_origin(actor_user_id BIGINT,original_store BIGINT)");
        j.execute("CREATE TABLE IF NOT EXISTS listing_hr_collaboration_side(actor_user_id BIGINT,original_store BIGINT)");
        var gen=KeyPairGenerator.getInstance("Ed25519");var m=gen.generateKeyPair();var l=gen.generateKeyPair();var a=gen.generateKeyPair();
        var market=new Pin("scope-market",m.getPublic());var listing=new Pin("scope-listing",l.getPublic());var auth=new Pin("scope-auth",a.getPublic());
        var clock=Clock.systemUTC();long now=clock.instant().getEpochSecond();
        var released=new AtomicBoolean(false);
        HrHandoffEffectiveVisibilityRpc visibility=q->{
            q.verify(listing,clock.instant());
            assertEquals(HrHandoffEffectiveVisibilityRpc.Purpose.RELEASE_PREPARED,q.use());
            return released.get()?HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),market.id(),m.getPrivate()):null;
        };
        var fence=new ListingHrScopeAdmission(j,101,clock,visibility,market,listing,l.getPrivate());
        var off=new AtomicBoolean(true);
        var service=new ListingHrVacantDomain(j,fence,101,market,auth,clock,off::get);
        var rpc=ListingHrVacantConfiguration.provider(service,market,listing,l.getPrivate(),clock);
        collaboration.bindHrScopeAdmission(fence);
        var src=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),101,456,457,"a".repeat(64));
        var sketch=new Target(src,881,1,"b".repeat(64));
        var q=HrHandoffListingVacantRpc.ScopeRequest.sign(HrHandoffListingVacantRpc.Read.SOURCE,sketch,null,UUID.randomUUID(),clock.instant(),market,m.getPrivate());
        off.set(false);assertThrows(AuthzException.class,()->rpc.source(q));off.set(true);
        j.execute("CREATE TABLE listing_signing_waitlist(id BIGINT PRIMARY KEY)");
        assertThrows(AuthzException.class,()->rpc.source(q));
        j.execute("DROP TABLE listing_signing_waitlist");
        var priorOwner=j.queryForObject("SELECT owner_user_id FROM listing_info WHERE id=12",Long.class);
        assertNotNull(priorOwner);
        j.update("UPDATE listing_info SET owner_user_id=NULL WHERE id=12");
        assertThrows(AuthzException.class,()->rpc.source(q));
        j.update("UPDATE listing_info SET owner_user_id=? WHERE id=12",priorOwner);
        var source=rpc.source(q);source.verify(Domain.LISTING,HrHandoffCompletionEvidence.caseKey(src,881),q.nonce(),listing,clock.instant());
        assertEquals(6,source.cuts().size());assertTrue(source.cuts().stream().allMatch(f->f.items().isEmpty()));
        var lines=new ArrayList<String>(); lines.add("HR_CASE_SET_V1:"+source.caseKey());
        lines.add("CUSTOMER:"+"1".repeat(64));lines.add("LISTING:"+source.stableDigest());
        for(var f:source.cuts())lines.add(f.family().name()+":"+f.coverageRevision()+":0");
        lines.add("MARKETING:"+"2".repeat(64));lines.add("AGENT:"+"3".repeat(64));
        String manifest=String.join("\n",lines);
        var t=new Target(src,881,1,HrHandoffCompletionEvidence.digest(manifest));
        var rights=HrHandoffListingVacantRpc.ScopeRequest.sign(HrHandoffListingVacantRpc.Read.RIGHTS,t,source,UUID.randomUUID(),clock.instant(),market,m.getPrivate());
        rpc.rights(rights).verify(t,source,listing,clock.instant());
        var accept=signed(a,Action.RECIPIENT_ACCEPT,t,UUID.randomUUID(),457,t.manifestDigest(),now);
        var approve=signed(a,Action.INDEPENDENT_REVIEW,t,UUID.randomUUID(),600,step(t,accept),now);
        var p=HrHandoffListingVacantRpc.sign(Effect.PREPARED_NO_EFFECT,t,manifest,step(t,approve),source.stableDigest(),UUID.randomUUID(),now,now+8,
                accept,approve,null,Map.of(),market,m.getPrivate());
        var receipt=rpc.apply(p);receipt.verify(Domain.LISTING,Effect.PREPARED_NO_EFFECT,t,step(t,approve),source.stableDigest(),p.nonce(),listing,clock.instant());
        var parents=Map.of(Domain.CUSTOMER,"1".repeat(64),Domain.LISTING,receipt.receiptId(),Domain.MARKETING,"2".repeat(64),Domain.AGENT,"3".repeat(64));
        String f=HrHandoffCompletionEvidence.digest(step(t,approve)+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(parents::get).toList()));
        var activate=signed(a,Action.ACTIVATE,t,HrHandoffAuthorityRpc.activationKey(t,approve.request()),600,f,now);
        var cmd=HrHandoffListingVacantRpc.sign(Effect.EFFECTIVE,t,manifest,step(t,approve),source.stableDigest(),UUID.randomUUID(),now,now+8,
                accept,approve,activate,parents,market,m.getPrivate());
        return new Native(rpc,q,receipt,cmd,listing,clock,released);
    }
    private static UserSeal signed(KeyPair authority,Action action,Target t,UUID request,long actor,String previous,long now){
        var no=new UserSeal(action,t.binding(),request,actor,43,"d".repeat(64),previous,now,now+8,"scope-auth",null);
        var signature=ServiceIdentityCrypto.sign("bkanent:hr-handoff:completion:v1:auth:"+HrHandoffCompletionEvidence.purposeToken(action),
                AuthzContract.ALGORITHM,no.bytes(),authority.getPrivate());
        return new UserSeal(action,t.binding(),request,actor,43,"d".repeat(64),previous,now,now+8,"scope-auth",ServiceIdentityCrypto.encodeSignature(signature));
    }
    private static String step(Target t,UserSeal s){return HrHandoffCompletionEvidence.digest(s.action().name()+"\n"+t.binding()+"\n"+s.actor()
            +"\n"+s.request()+"\n"+s.previousStep());}
}
