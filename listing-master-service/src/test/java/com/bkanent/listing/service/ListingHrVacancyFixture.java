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
    @FunctionalInterface public interface PartialGuardCheck { void blocked() throws Exception; }
    public static Native prepare(JdbcTemplate j,ListingSigningCollaborationService collaboration,PartialGuardCheck check) throws Exception {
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
        var controlled=com.bkanent.common.authz.ControlledHrSnapshotFixture.h2(j.getDataSource());
        var captured=service.captureSnapshot(sketch,controlled,()->{});
        assertEquals(source.cuts(),captured.families());
        assertTrue(captured.appointments().isEmpty()&&captured.properties().isEmpty()&&captured.signings().isEmpty()&&captured.waitlist().isEmpty());
        System.out.println("HR_LISTING_SNAPSHOT_EXACT_SIX_FAMILY_SOURCE_EMPTY_PROVEN_OK");
        var pageTx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(j.getDataSource()));
        pageTx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        for(var family:source.cuts())pageTx.executeWithoutResult(st->service.validateSnapshotPage(sketch,
                new HrHandoffLocalSourceIndex.Page(family.family(),family.coverageRevision(),0,0,source.issued(),List.of())));
        assertEquals(0,j.queryForObject("SELECT COUNT(*) FROM listing_hr_vacant_receipt",Integer.class));
        System.out.println("HR_LISTING_CURRENT_LOCKED_SIX_EXPLICIT_EMPTY_PAGES_NO_PARENT_OK");
        for(var sql:Files.readString(Path.of("../sql/migrations/20261225_hr_local_source_index.sql"))
                .replace(" ENGINE=InnoDB","").replace(" CHARACTER SET ascii COLLATE ascii_bin","").split(";\\s*\\n"))
            if(!sql.isBlank())j.execute(sql);
        var observation=com.bkanent.common.authz.ControlledHrDomainSourceFixture.create(sketch,Domain.LISTING,market,m.getPrivate(),listing,l.getPrivate(),
                auth,a.getPrivate(),clock,source.cuts());
        var index=new HrHandoffLocalSourceIndex(j,Domain.LISTING,listing,clock);
        var publication=new HrHandoffLocalSourcePublication(Domain.LISTING,index,listing,l.getPrivate(),clock);
        var background=new ListingHrBackgroundSource(service,controlled,publication);
        var backgroundResult=background.captureAndPublish(observation.observation());
        assertEquals(source.stableDigest(),backgroundResult.root());assertEquals(6,backgroundResult.pages());
        assertEquals(6,observation.pages().size());assertTrue(observation.pages().stream().allMatch(x->x.items().isEmpty()));
        assertEquals("SEALED",j.queryForObject("SELECT status FROM hr_local_source_capture WHERE capture_id=?",String.class,backgroundResult.capture().toString()));
        assertEquals(6,j.queryForObject("SELECT COUNT(*) FROM hr_local_source_family WHERE capture_id=?",Integer.class,backgroundResult.capture().toString()));
        assertEquals(0,j.queryForObject("SELECT COUNT(*) FROM hr_local_source_member WHERE capture_id=?",Integer.class,backgroundResult.capture().toString()));
        System.out.println("HR_LISTING_BACKGROUND_TWO_ACTUAL_EMPTY_SOURCES_SIX_EXPLICIT_PAGES_NO_EFFECT_OK");
        // 不同真实同店空域合成案，先完成六张实际空页的逐页无效果准备。
        for(var sql:Files.readString(Path.of("../sql/migrations/20261225_hr_local_partial_prepare.sql"))
                .replace(" ENGINE=InnoDB","").replace(" CHARACTER SET ascii COLLATE ascii_bin","").split(";\\s*\\n"))
            if(!sql.isBlank())j.execute(sql);
        for(var sql:Files.readString(Path.of("../sql/migrations/20261225_hr_final_prepare.sql"))
                .replace(" ENGINE=InnoDB","").replace(" CHARACTER SET ascii COLLATE ascii_bin","").split(";\s*\n"))
            if(!sql.isBlank())j.execute(sql);
        for(var file:List.of("20261225_hr_committed_page.sql","20261225_listing_hr_paged_member.sql"))
            for(var sql:Files.readString(Path.of("../sql/migrations/"+file))
                    .replace(" ENGINE=InnoDB","").replace(" CHARACTER SET ascii COLLATE ascii_bin","").split(";\\s*\\n"))
                if(!sql.isBlank())j.execute(sql);
        var otherSource=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),101,456,457,"f".repeat(64));
        var other=new Target(otherSource,881,1,"c".repeat(64));
        var otherCut=service.captureSnapshot(other,controlled,()->{});
        var partialPeer=com.bkanent.common.authz.ControlledHrDomainSourceFixture.create(other,Domain.LISTING,market,m.getPrivate(),listing,l.getPrivate(),
                auth,a.getPrivate(),clock,otherCut.families());
        var partialCapture=background.captureAndPublish(partialPeer.observation());
        var original=UUID.randomUUID();var attempt=UUID.randomUUID();String command=HrHandoffCompletionEvidence.digest("controlled-listing-partial-command"),approved=HrHandoffCompletionEvidence.digest("controlled-listing-partial-approved");
        var partialReleased=new AtomicBoolean(false);
        HrHandoffCommandStateRpc state=req->{
            req.verify(listing,clock.instant());assertEquals(other,req.target());assertEquals(original,req.request());
            assertEquals(command,req.command());assertEquals(HrHandoffCommandStateRpc.Purpose.RELEASE_PARTIAL,req.purpose());
            if(!partialReleased.get())throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            return HrHandoffCommandStateRpc.Proof.sign(req,null,clock.instant(),market.id(),m.getPrivate());
        };
        var worker=new ListingHrPartialPreparation(j,101,market,auth,listing,l.getPrivate(),state,index,service,clock);
        var pages=partialPeer.pages().stream().map(x->HrHandoffBatchPlan.fromVerifiedSourcePage(other,x)).toList();
        java.util.function.Function<HrHandoffBatchPlan.Page,HrHandoffLocalPartialPreparation.Receipt> perform=page->{
            var req=HrHandoffBatchPrepareRpc.Request.sign(other,original,command,approved,attempt,Domain.LISTING,page,clock.instant(),market.id(),m.getPrivate());
            var permit=HrHandoffBatchPrepareRpc.Reply.sign(req,partialCapture.capture(),partialCapture.root(),43,clock.instant().getEpochSecond()+8,clock.instant(),auth.id(),a.getPrivate());
            var originalPageObserved=worker.observe(req,permit);
            var lookup=HrHandoffDomainPreparePageRpc.Command.sign(HrHandoffDomainPreparePageRpc.Action.OBSERVE,
                    req,permit,clock.instant(),market.id(),m.getPrivate());
            var view=worker.port().observe(lookup);view.verify(lookup,listing,clock.instant());
            if(originalPageObserved==null) {assertEquals(HrHandoffDomainPreparePageRpc.State.NOT_ACCEPTED,view.state());}
            var delivery=HrHandoffDomainPreparePageRpc.Command.sign(HrHandoffDomainPreparePageRpc.Action.PREPARE,
                    req,permit,clock.instant(),market.id(),m.getPrivate());
            var acceptedPage=worker.port().prepare(delivery);acceptedPage.verify(delivery,listing,clock.instant());
            var received=worker.observe(req,permit);
            assertEquals(received.receipt(),acceptedPage.receipt());
            assertEquals(received,worker.observe(req,permit));
            if(originalPageObserved!=null)assertEquals(received,originalPageObserved);
            return received;
        };
        assertThrows(AuthzException.class,()->perform.apply(pages.get(1)));
        assertEquals(0,j.queryForObject("SELECT COUNT(*) FROM hr_local_partial_scope",Integer.class));
        var pageReceipt=perform.apply(pages.get(0));assertEquals(pageReceipt,perform.apply(pages.get(0)));
        check.blocked(); // 实际原签名普通HTTP路径，旧整域父票尚未存在。
        for(int i=1;i<pages.size();i++)assertEquals(i+1==pages.size(),perform.apply(pages.get(i)).pagesSealed());
        assertEquals(6,j.queryForObject("SELECT COUNT(*) FROM hr_local_partial_page",Integer.class));
        assertEquals(0,j.queryForObject("SELECT COUNT(*) FROM hr_local_partial_member",Integer.class));
        assertEquals(0,j.queryForObject("SELECT COUNT(*) FROM listing_hr_vacant_receipt",Integer.class));
        var finalPeer=com.bkanent.common.authz.ControlledHrDomainSourceFixture.create(other,Domain.LISTING,market,m.getPrivate(),listing,l.getPrivate(),
                auth,a.getPrivate(),clock,otherCut.families());
        var finalCapture=background.captureAndPublish(finalPeer.observation());assertEquals(partialCapture.root(),finalCapture.root());
        assertNotEquals(partialCapture.capture(),finalCapture.capture());var finalAttempt=UUID.randomUUID();
        HrHandoffFinalPageJournal.Result aggregate=null;
        for(var p:pages){
            var qf=HrHandoffFinalPreparePageRpc.Request.sign(other,original,command,approved,attempt,finalAttempt,Domain.LISTING,p,pageReceipt.partialRef(),
                    clock.instant(),market.id(),m.getPrivate());
            var pf=HrHandoffFinalPreparePageRpc.Reply.sign(qf,partialCapture.capture(),finalCapture.capture(),finalCapture.root(),43,
                    clock.instant().getEpochSecond()+8,clock.instant(),auth.id(),a.getPrivate());
            var lookup=HrHandoffDomainFinalPageRpc.Command.sign(HrHandoffDomainFinalPageRpc.Mode.OBSERVE,qf,pf,clock.instant(),market.id(),m.getPrivate());
            var absent=worker.finalPort().observe(lookup);absent.verify(lookup,listing,clock.instant());
            assertEquals(HrHandoffDomainFinalPageRpc.State.NOT_ACCEPTED,absent.state());
            var execute=HrHandoffDomainFinalPageRpc.Command.sign(HrHandoffDomainFinalPageRpc.Mode.FINALIZE,qf,pf,clock.instant(),market.id(),m.getPrivate());
            var v=worker.finalPort().finalizePage(execute);v.verify(execute,listing,clock.instant());
            aggregate=worker.finalizePage(qf,pf);assertEquals(v.finalPageProof(),aggregate.proof());
            var reread=worker.finalPort().observe(lookup);reread.verify(lookup,listing,clock.instant());
            assertEquals(aggregate.proof(),reread.finalPageProof());assertEquals(aggregate.preparedReceipt(),reread.preparedReceipt());
        }
        assertNotNull(aggregate);assertNotNull(aggregate.preparedReceipt());
        assertEquals(6,j.queryForObject("SELECT COUNT(*) FROM hr_final_prepare_page",Integer.class));
        assertEquals(0,j.queryForObject("SELECT COUNT(*) FROM listing_hr_vacant_receipt",Integer.class));
        System.out.println("HR_LISTING_FINAL_CURRENT_SIX_REAL_EXPLICIT_EMPTY_PAGES_AGGREGATE_NO_EFFECT_OK");
        partialReleased.set(true);
        pageTx.executeWithoutResult(st->fence.allowCreation(fence.buyer(456L,new SigningBrokerPair.Receipt(101,41,42,
                Instant.now().getEpochSecond()+10,"fixture","auth-fixture-pair-store",881L))));
        assertEquals("RELEASED",j.queryForObject("SELECT status FROM hr_local_partial_scope",String.class));
        assertEquals(6,j.queryForObject("SELECT COUNT(*) FROM hr_local_partial_page",Integer.class));
        assertThrows(AuthzException.class,()->perform.apply(pages.get(0)));
        System.out.println("HR_LISTING_ACTUAL_NATIVE_SIX_PARTIAL_EMPTY_PAGES_SIGNED_INVITE_FENCE_ORIGINAL_RELEASE_NO_PARENT_OK");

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
