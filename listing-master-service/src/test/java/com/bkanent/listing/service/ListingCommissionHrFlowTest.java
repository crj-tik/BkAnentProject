package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.util.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Pin;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import com.bkanent.common.authz.HrHandoffEffectiveVisibilityRpc;
import java.security.KeyPairGenerator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** 从真实冻结、双侧办结、整域盘点到两次中央受控签名生效，不使用匿名注入的经办结果。 */
class ListingCommissionHrFlowTest {
    @Test void sameSideTransfersFromAtoBtoCOnlyAfterEachCentralCompletion() throws Exception {runCentralTwice(false);}
    @Test void confirmedVoidedSideHasOpenRefundOnlyAndUsesSameCentralTwoHandoffChain() throws Exception {runCentralTwice(true);}
    private void runCentralTwice(boolean refund) throws Exception{
        var ds=new DriverManagerDataSource("jdbc:h2:mem:commission-hr-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var j=new JdbcTemplate(ds);
        install(j);
        var real=ListingCommissionHrSourceFixture.generate(j);var signing=real.signing();var order=real.buyer();var other=real.seller();
        if(refund){
            confirmFeeFixture(j,order);confirmFeeFixture(j,other);
            confirmVoid(j,real.completion(),proposeVoid(j,real.completion()));
        }
        var originalRows=j.queryForList("SELECT * FROM listing_commission_side ORDER BY commission_id");
        var keys=KeyPairGenerator.getInstance("Ed25519");var marketKey=keys.generateKeyPair();var localKey=keys.generateKeyPair();var authKey=keys.generateKeyPair();
        var market=new Pin("commission-market",marketKey.getPublic());var local=new Pin("commission-listing",localKey.getPublic());var auth=new Pin("commission-auth",authKey.getPublic());
        var clock=Clock.systemUTC();var visible=new HashMap<UUID,String>();
        HrHandoffEffectiveVisibilityRpc visibility=q->{q.verify(local,clock.instant());
            if(q.use()!=HrHandoffEffectiveVisibilityRpc.Purpose.VISIBLE_AFTER_COMPLETE||!q.receipt().equals(visible.get(q.caseRef()))) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            return HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),market.id(),marketKey.getPrivate());};
        String pendingRefund=null;List<Map<String,Object>> originalRefundRows=List.of();
        if(refund){
            var before=new ListingHrCommissionResponsibility(j,visibility,market,local,localKey.getPrivate(),clock);
            var firstTarget=new Target(new CaseSource(UUID.randomUUID(),50,103,105,"a".repeat(64)),881,1,"b".repeat(64));
            // 无未结退款的已确认历史不进入交接，即使原交易已正式作废。
            assertTrue(before.bounded(firstTarget,false).isEmpty());
            pendingRefund=seedPendingRefund(j,order);
            originalRefundRows=j.queryForList("SELECT * FROM listing_commission_refund_request ORDER BY refund_request_id");
        }
        for(int round=0;round<2;round++){
        long outgoing=103+2*round,receiver=outgoing+2,nextBroker=receiver+100;
        var scope=new ListingHrScopeAdmission(j,50,clock,visibility,market,local,localKey.getPrivate());
        var fees=new ListingHrCommissionResponsibility(j,visibility,market,local,localKey.getPrivate(),clock);
        if(refund)fees.bindScope(scope);
        var domain=new ListingHrVacantDomain(j,scope,50,market,auth,clock,()->true);domain.bindCommissions(fees);
        assertTrue(fees.installed());
        var target=new Target(new CaseSource(UUID.randomUUID(),50,outgoing,receiver,"a".repeat(64)),881,1,"b".repeat(64));
        assertEquals(List.of(order.toString()),fees.bounded(target,false).stream().map(c->c.side().id()).toList());
        if(round==0){
            assertEquals(List.of(real.completion()),ListingCommissionClosedOrigins.read(j,target,null).stream().map(ListingCommissionClosedOrigins.Handled::completion).toList());
            var foreign=UUID.randomUUID().toString();
            j.update("INSERT INTO listing_signing_collaboration(collaboration_id,seller_user_id,buyer_user_id) VALUES(?,109,103)",foreign);
            // 仅剔除原案已消费的合同，不把其他未核事项误当作已清空。
            assertThrows(AuthzException.class,()->domain.source(target));
            j.update("DELETE FROM listing_signing_collaboration WHERE collaboration_id=?",foreign);
            j.update("UPDATE listing_commission_side SET amount_yuan=11.00 WHERE commission_id=?",order.toString());
            assertThrows(AuthzException.class,()->domain.source(target));
            j.update("UPDATE listing_commission_side SET amount_yuan=10.50 WHERE commission_id=?",order.toString());
            if(refund){
                var before=j.queryForObject("SELECT request_data_hash FROM listing_commission_refund_request WHERE refund_request_id=?",String.class,pendingRefund);
                j.update("UPDATE listing_commission_refund_request SET request_data_hash=? WHERE refund_request_id=?","0".repeat(64),pendingRefund);
                assertThrows(AuthzException.class,()->domain.source(target));
                j.update("UPDATE listing_commission_refund_request SET request_data_hash=? WHERE refund_request_id=?",before,pendingRefund);
            }
        }
        var immutable=fees.boundedPage(target,List.of(order.toString())).get(0).side().t();
        assertEquals(new ListingCommissionAuthority.Handler(outgoing,outgoing+100),refund?fees.currentRefundHandler(immutable,false):fees.currentHandler(immutable));
        assertThrows(AuthzException.class,()->fees.boundedPage(target,List.of(other.toString())));
        var family=Family.LISTING_APPOINTMENTS_AND_OTHER_WORK;
        java.util.function.Supplier<HrHandoffLocalSourcePublication.LocalCut> actual=()->{
            var candidate=fees.boundedPage(target,List.of(order.toString())).get(0);
            var link=HrHandoffStoreDraftJoin.commissionWitness(candidate.item().opaqueRef());
            var member=new HrHandoffLocalSourceIndex.Member(family,candidate.item(),link,"COMMISSION_SIDE",List.of("4",order.toString(),signing,"BUYER",candidate.predecessor()));
            var cuts=domain.source(target);
            assertEquals(List.of(candidate.item()),cuts.stream().filter(f->f.family()==family).findFirst().orElseThrow().items());
            return new HrHandoffLocalSourcePublication.LocalCut(cuts,List.of(member),List.of());
        };
        // 同笔另一侧、已办结侧、冻结经纪与归属日均不得随本侧经办变化。中央和其他域使用受控签名对手。
        var index=new HrHandoffLocalSourceIndex(j,Domain.LISTING,local,clock);var pub=new HrHandoffLocalSourcePublication(Domain.LISTING,index,local,localKey.getPrivate(),clock);
        var peer=ControlledHrDomainSourceFixture.create(target,Domain.LISTING,market,marketKey.getPrivate(),local,localKey.getPrivate(),auth,authKey.getPrivate(),clock,actual.get().cuts());
        var captured=pub.publish(peer.observation(),actual);
        var accepted=seal(Action.RECIPIENT_ACCEPT,target,UUID.randomUUID(),receiver,nextBroker,target.manifestDigest(),auth,authKey.getPrivate(),clock);
        var reviewed=seal(Action.INDEPENDENT_REVIEW,target,UUID.randomUUID(),113,nextBroker,decision(target,accepted),auth,authKey.getPrivate(),clock);
        var approval=decision(target,reviewed);var command=HrHandoffCompletionEvidence.digest("controlled-commission-original-command");var original=reviewed.request();var attempt=UUID.randomUUID();
        var canCommit=new java.util.concurrent.atomic.AtomicBoolean(false);
        HrHandoffCommandStateRpc central=q->{q.verify(local,clock.instant());assertEquals(target,q.target());assertEquals(original,q.request());assertEquals(command,q.command());
            if(q.purpose()!=HrHandoffCommandStateRpc.Purpose.COMMITTED_EFFECT||!canCommit.get())throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            return HrHandoffCommandStateRpc.Proof.sign(q,approval,clock.instant(),market.id(),marketKey.getPrivate());};
        var worker=new ListingHrPartialPreparation(j,50,market,auth,local,localKey.getPrivate(),central,index,domain,clock);
        var pages=peer.pages().stream().map(p->HrHandoffBatchPlan.fromVerifiedSourcePage(target,p)).toList();
        String partial=null;
        for(var page:pages){
            var q=HrHandoffBatchPrepareRpc.Request.sign(target,original,command,approval,attempt,Domain.LISTING,page,clock.instant(),market.id(),marketKey.getPrivate());
            var permit=HrHandoffBatchPrepareRpc.Reply.sign(q,captured.capture(),captured.root(),nextBroker,clock.instant().getEpochSecond()+8,clock.instant(),auth.id(),authKey.getPrivate());
            partial=worker.prepare(q,permit).partialRef();
        }
        assertNotNull(partial);final String partialRef=partial;
        var nextCase=new Target(new CaseSource(UUID.randomUUID(),50,receiver,receiver+2,"a".repeat(64)),881,1,"b".repeat(64));
        var incomingTx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        incomingTx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        assertThrows(AuthzException.class,()->incomingTx.executeWithoutResult(st->domain.lockPartialScope(nextCase)));

        assertEquals(round,j.queryForObject("SELECT COUNT(*) FROM listing_hr_commission_handler",Integer.class));
        var finalPeer=ControlledHrDomainSourceFixture.create(target,Domain.LISTING,market,marketKey.getPrivate(),local,localKey.getPrivate(),auth,authKey.getPrivate(),clock,actual.get().cuts());
        var rechecked=pub.publish(finalPeer.observation(),actual);assertEquals(captured.root(),rechecked.root());
        var finalAttempt=UUID.randomUUID();String prepared=null;
        for(var page:pages){
            var q=HrHandoffFinalPreparePageRpc.Request.sign(target,original,command,approval,attempt,finalAttempt,Domain.LISTING,page,partialRef,clock.instant(),market.id(),marketKey.getPrivate());
            var permit=HrHandoffFinalPreparePageRpc.Reply.sign(q,captured.capture(),rechecked.capture(),rechecked.root(),nextBroker,clock.instant().getEpochSecond()+8,clock.instant(),auth.id(),authKey.getPrivate());
            prepared=worker.finalizePage(q,permit).preparedReceipt();
        }
        assertNotNull(prepared);assertEquals(round,j.queryForObject("SELECT COUNT(*) FROM listing_hr_commission_handler",Integer.class));
        var all=new EnumMap<Domain,String>(Domain.class);
        for(var d:Domain.values())all.put(d,d==Domain.LISTING?prepared:HrHandoffCompletionEvidence.digest("controlled-other-final:"+d));
        String prior=HrHandoffCompletionEvidence.digest(approval+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(all::get).toList()));
        var activation=seal(Action.ACTIVATE,target,HrHandoffAuthorityRpc.activationKey(target,original),113,nextBroker,prior,auth,authKey.getPrivate(),clock);
        var before=j.queryForList("SELECT * FROM listing_commission_side ORDER BY commission_id");
        java.util.function.BiFunction<HrHandoffCommittedPageRpc.Mode,HrHandoffBatchPlan.Page,HrHandoffCommittedPageRpc.View> commit=(mode,page)->{
            var q=HrHandoffCommittedPageRpc.Command.sign(mode,target,command,approval,accepted,reviewed,activation,all,Domain.LISTING,captured.root(),partialRef,finalAttempt,page,clock.instant(),market.id(),marketKey.getPrivate());
            var r=mode==HrHandoffCommittedPageRpc.Mode.APPLY?worker.committedPort().apply(q):worker.committedPort().observe(q);r.verify(q,local,clock.instant());return r;
        };
        assertThrows(AuthzException.class,()->commit.apply(HrHandoffCommittedPageRpc.Mode.APPLY,pages.get(0)));
        canCommit.set(true);HrHandoffCommittedPageRpc.View last=null;
        for(var page:pages){
            last=commit.apply(HrHandoffCommittedPageRpc.Mode.APPLY,page);
            assertEquals(last.localEffect(),commit.apply(HrHandoffCommittedPageRpc.Mode.OBSERVE,page).localEffect());
            assertEquals(last.localEffect(),commit.apply(HrHandoffCommittedPageRpc.Mode.APPLY,page).localEffect());
        }
        assertNotNull(last);assertNotNull(last.effectReceipt());assertEquals(before,j.queryForList("SELECT * FROM listing_commission_side ORDER BY commission_id"));
        assertEquals(1,j.queryForObject("SELECT COUNT(*) FROM listing_hr_commission_handler WHERE next_actor=? AND next_broker=? AND effect_id IS NOT NULL",Integer.class,receiver,nextBroker));
        assertEquals(round+1,j.queryForObject("SELECT COUNT(*) FROM listing_hr_commission_page_member WHERE effect_id IS NOT NULL",Integer.class));
        assertThrows(AuthzException.class,()->{if(refund)fees.currentRefundHandler(immutable,false);else fees.currentHandler(immutable);});
        visible.put(target.source().caseRef(),last.effectReceipt());
        assertEquals(new ListingCommissionAuthority.Handler(receiver,nextBroker),
                incomingTx.execute(st->refund?fees.currentRefundHandler(immutable,true):fees.currentHandler(immutable,true)));
        if(refund)assertThrows(AuthzException.class,()->incomingTx.execute(st->fees.currentHandler(immutable,true))); // 禁止旧原确认写入口仍有效。
        assertTrue(fees.bounded(target,false).isEmpty());
        incomingTx.executeWithoutResult(st->domain.lockPartialScope(nextCase));
        assertEquals(originalRows,j.queryForList("SELECT * FROM listing_commission_side ORDER BY commission_id"));
        if(refund)assertEquals(originalRefundRows,j.queryForList("SELECT * FROM listing_commission_refund_request ORDER BY refund_request_id"));
        }
        assertEquals(2,j.queryForObject("SELECT COUNT(*) FROM listing_hr_commission_handler WHERE commission_id=? AND effect_id IS NOT NULL",Integer.class,order.toString()));
        assertEquals(0,j.queryForObject("SELECT COUNT(*) FROM listing_hr_commission_handler WHERE commission_id<>?",Integer.class,order.toString()));
        var lastOwner=new Target(new CaseSource(UUID.randomUUID(),50,107,117,"a".repeat(64)),881,1,"b".repeat(64));
        var authority=new ListingHrCommissionResponsibility(j,visibility,market,local,localKey.getPrivate(),clock);
        var previous=j.queryForList("SELECT * FROM listing_hr_commission_handler");
        assertEquals(1,authority.bounded(lastOwner,false).size());
        if(refund){
            // 原笔已正式作废；精确退款终态使本侧退出新交接，但原责任链和原确认事实均保留。
            rejectRefundFixture(j,pendingRefund);
            assertTrue(authority.bounded(lastOwner,false).isEmpty());
            assertEquals(new ListingCommissionAuthority.Handler(107,207),authority.currentRefundHandler(ListingCommissionService.verifyHandoffTarget(j,order),false));
            System.out.println("SALES35_REFUND_PENDING_CONFIRMED_VOID_SIDE_CENTRAL_A_B_C_AND_TERMINAL_EXCLUDED_OK");
        }else{
            String proposal=proposeVoid(j,real.completion());
            assertEquals(1,authority.bounded(lastOwner,false).size());
            confirmVoid(j,real.completion(),proposal);
            assertTrue(authority.bounded(lastOwner,false).isEmpty());
            assertEquals(new ListingCommissionAuthority.Handler(107,207),authority.currentHandler(ListingCommissionService.verifyHandoffTarget(j,order)));
            System.out.println("HR_COMMISSION_SIDE_CENTRAL_TWO_SUCCESSIVE_HANDOFFS_KEEP_FROZEN_ATTRIBUTION_OK");
        }
        assertEquals(originalRows,j.queryForList("SELECT * FROM listing_commission_side ORDER BY commission_id"));
        assertEquals(previous,j.queryForList("SELECT * FROM listing_hr_commission_handler"));
    }

    @Test void confirmedSideMissingRefundStorageIsUnknownNotZeroAndUnrelatedActorStillExact()throws Exception{
        var ds=new DriverManagerDataSource("jdbc:h2:mem:refund-storage-gate-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var j=new JdbcTemplate(ds);install(j);var real=ListingCommissionHrSourceFixture.generate(j);
        confirmFeeFixture(j,real.buyer());
        var gen=KeyPairGenerator.getInstance("Ed25519");var mk=gen.generateKeyPair();var lk=gen.generateKeyPair();
        var market=new Pin("market-refund-storage",mk.getPublic());var local=new Pin("listing-refund-storage",lk.getPublic());
        var authority=new ListingHrCommissionResponsibility(j,q->{throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);},
                market,local,lk.getPrivate(),Clock.systemUTC());
        var owner=new Target(new CaseSource(UUID.randomUUID(),50,103,105,"a".repeat(64)),881,1,"b".repeat(64));
        var unrelated=new Target(new CaseSource(UUID.randomUUID(),50,109,111,"c".repeat(64)),881,1,"d".repeat(64));
        assertTrue(authority.bounded(owner,false).isEmpty()); // 表完整且精确核实无未结才是零。
        j.execute("DROP TABLE listing_commission_refund_action");
        assertThrows(AuthzException.class,()->authority.bounded(owner,false)); // 部分迁移缺表。
        j.execute("DROP TABLE listing_commission_refund_actual");
        j.execute("DROP TABLE listing_commission_refund_request");
        assertThrows(AuthzException.class,()->authority.bounded(owner,false)); // 全缺也不是无未结。
        assertEquals(List.of(real.seller().toString()),authority.bounded(unrelated,false).stream().map(c->c.side().id()).toList());
        installRefund(j);
        assertTrue(authority.bounded(owner,false).isEmpty());
        assertEquals(List.of(real.seller().toString()),authority.bounded(unrelated,false).stream().map(c->c.side().id()).toList());
        System.out.println("SALES35_REFUND_FULL_OR_PARTIAL_STORAGE_MISSING_NOT_ZERO_UNRELATED_SCOPE_OK");
    }

    private static void installRefund(JdbcTemplate j)throws Exception{
        String ddl=Files.readString(Path.of("../sql/migrations/20261229_listing_commission_refunds.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","");
        for(String sql:ddl.split(";(?=\n|$)"))if(!sql.isBlank())j.execute(sql);
    }
    // 隔离HR夹具从真实佣金冻结/生成建立合成历史确认与准确退款请求/回执；实际退款HTTP由独立专项验收。
    private static void confirmFeeFixture(JdbcTemplate j,UUID id){
        var target=ListingCommissionService.verifyHandoffTarget(j,id);
        long now=System.currentTimeMillis()+5;
        j.update("UPDATE listing_commission_side SET status='CONFIRMED',version_no=version_no+1 WHERE commission_id=?",id.toString());
        j.update("""
            INSERT INTO listing_commission_action(decision_id,commission_id,actor_user_id,company_id,request_id,request_hash,
                kind,reviewed_version,resulting_version,data_hash,resulting_status,reason,decided_ms)
            VALUES(?,?,?,?,?,?,'COMMISSION_CONFIRMED',?,? ,?,'CONFIRMED',NULL,?)
            """,UUID.randomUUID().toString(),id.toString(),target.originalActor(),target.companyId(),UUID.randomUUID().toString(),
                "b".repeat(64),target.version(),target.version()+1,target.commissionDataHash(),now);
    }
    private static String syntheticDigest(Object... parts){
        return AuthzCanonicalHash.bodyHash(Arrays.stream(parts).map(x->Objects.toString(x,"")).map(x->x.length()+":"+x)
                .collect(java.util.stream.Collectors.joining()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    private static String seedPendingRefund(JdbcTemplate j,UUID id){
        var t=ListingCommissionService.verifyHandoffTarget(j,id);String request=UUID.randomUUID().toString();
        long requested=System.currentTimeMillis()+10;String amount="2.00",reason="合成退款交接";
        String hash=syntheticDigest("listing-refund-request:v1",request,t.commissionId(),t.version(),t.commissionDataHash(),t.signingId(),
                t.listingId(),t.companyId(),t.feeSide(),amount,reason,t.originalActor(),t.originalBroker(),requested);
        j.update("""
            INSERT INTO listing_commission_refund_request(refund_request_id,commission_id,commission_version,commission_data_hash,deal_id,
                listing_id,company_id,fee_side,requested_amount_yuan,reason,requested_by,requested_broker,requested_ms,request_data_hash,version_no,status)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,'PENDING_STORE_MANAGER')
            """,request,t.commissionId(),t.version(),t.commissionDataHash(),t.signingId(),t.listingId(),t.companyId(),t.feeSide(),
                new java.math.BigDecimal(amount),reason,t.originalActor(),t.originalBroker(),requested,hash);
        j.update("""
            INSERT INTO listing_commission_refund_action(decision_id,operator_user_id,request_id,command_hash,kind,refund_request_id,
                refund_id,reviewed_version,resulting_version,fact_hash,result_status,decided_ms)
            VALUES(?,?,?,?,'REFUND_REQUESTED',?,NULL,0,1,?,'PENDING_STORE_MANAGER',?)
            """,UUID.randomUUID().toString(),t.originalActor(),UUID.randomUUID().toString(),syntheticDigest("refund-request-command:v1",
                t.commissionId(),t.version(),t.commissionDataHash(),t.signingId(),t.feeSide(),amount,reason),request,hash,requested);
        return request;
    }
    private static void rejectRefundFixture(JdbcTemplate j,String request){
        String hash=j.queryForObject("SELECT request_data_hash FROM listing_commission_refund_request WHERE refund_request_id=?",String.class,request);
        long reviewed=j.queryForObject("SELECT requested_ms FROM listing_commission_refund_request WHERE refund_request_id=?",Long.class,request)+1;
        String decision=UUID.randomUUID().toString(),reason="合成未退款关闭";
        j.update("""
            UPDATE listing_commission_refund_request SET approval_id=?,approved_by=113,approved_ms=?,decision_reason=?,decision_scope='STORE',
                approval_proof_hash=?,status='REJECTED',version_no=2 WHERE refund_request_id=? AND version_no=1
            """,decision,reviewed,reason,"b".repeat(64),request);
        j.update("""
            INSERT INTO listing_commission_refund_action(decision_id,operator_user_id,request_id,command_hash,kind,refund_request_id,
                refund_id,reviewed_version,resulting_version,fact_hash,result_status,decided_ms)
            VALUES(?,113,?,?,'REFUND_REJECTED',?,NULL,1,2,?,'REJECTED',?)
            """,decision,UUID.randomUUID().toString(),syntheticDigest("refund-decision-command:v1",false,request,1,hash,"REJECT",reason),
                request,hash,reviewed);
    }

    private static String proposeVoid(JdbcTemplate j,String completed){
        String request=UUID.randomUUID().toString();
        j.update("INSERT INTO listing_transfer_void_request(proposal_id,completion_id,company_id,proposer_user_id,proposer_key,completion_digest,proposal_digest,proposed_ms) VALUES(?,?,50,501,?, ?,?,100)",request,completed,request,new byte[32],new byte[32]);
        return request;
    }
    private static void confirmVoid(JdbcTemplate j,String completed,String proposal){
        j.update("INSERT INTO listing_transfer_void_confirmation(confirmation_id,proposal_id,completion_id,proposer_user_id,reviewer_user_id,reviewer_key,decision_digest,confirmed_ms,authority_version,permission_revision,credential_epoch) VALUES(?,?,?,501,502,?,?,101,1,1,1)",UUID.randomUUID().toString(),proposal,completed,proposal,new byte[32]);
        // 真实双人作废的状态效果与旧审批、旧主位、旧版本精确绑定；此处为隔离历史原件。
        j.update("""
            INSERT INTO listing_transfer_void_effect(confirmation_id,completion_id,listing_id,signing_id,approval_id,released_hold_id,
                  revision_before,revision_after,listing_version_before,listing_version_after,status_record_id,index_event_id,effected_ms)
            SELECT vf.confirmation_id,c.completion_id,c.listing_id,c.signing_id,c.approval_id,c.hold_id,c.signing_revision,c.signing_revision+1,
              l.version,l.version+1,1,?,vf.confirmed_ms
            FROM listing_transfer_void_confirmation vf JOIN listing_transfer_completion c ON c.completion_id=vf.completion_id
             JOIN listing_info l ON l.id=c.listing_id WHERE c.completion_id=?
            """,UUID.randomUUID().toString(),completed);
        j.update("UPDATE listing_signing_registration SET status='CANCELLED',registration_revision=registration_revision+1 WHERE signing_id=(SELECT signing_id FROM listing_transfer_completion WHERE completion_id=?)",completed);
        j.update("DELETE FROM listing_signing_primary_hold WHERE signing_id=(SELECT signing_id FROM listing_transfer_completion WHERE completion_id=?)",completed);
        j.update("UPDATE listing_info SET version=version+1 WHERE id=(SELECT listing_id FROM listing_transfer_completion WHERE completion_id=?)",completed);
    }
    @Test void verifiedVoidInvalidatesPreparedCommissionOnlyInExactTransactionAndPreservesHistory()throws Exception{
        var ds=new DriverManagerDataSource("jdbc:h2:mem:commission-void-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        var j=new JdbcTemplate(ds);install(j);
        var seed=ListingCommissionHrSourceFixture.generate(j);
        var keys=KeyPairGenerator.getInstance("Ed25519");var mk=keys.generateKeyPair();var lk=keys.generateKeyPair();var ak=keys.generateKeyPair();
        var market=new Pin("commission-market",mk.getPublic());var local=new Pin("commission-listing",lk.getPublic());var auth=new Pin("commission-auth",ak.getPublic());
        var clock=Clock.systemUTC();var service=new ListingHrCommissionResponsibility(j,q->{throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);},market,local,lk.getPrivate(),clock);
        var target=new Target(new CaseSource(UUID.randomUUID(),50,103,105,"a".repeat(64)),881,1,"b".repeat(64));
        var candidate=service.boundedPage(target,List.of(seed.buyer().toString())).get(0);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        // 作废申请不是作废确认：待确认佣金仍正常准备，不能仅靠房源挂牌状态或提案停办。
        String proposal=proposeVoid(j,seed.completion());
        var prep=tx.execute(st->service.step(target,Effect.PREPARED_NO_EFFECT,null,candidate,205,null));
        assertNotNull(prep);assertEquals(1,service.bounded(target,false).size());
        j.update("UPDATE listing_commission_side SET status='PENDING_ISSUE_REVIEW' WHERE commission_id=?",seed.seller().toString());
        var retained=j.queryForList("SELECT * FROM listing_commission_side ORDER BY commission_id");
        var prepared=j.queryForList("SELECT * FROM listing_hr_commission_handler");
        confirmVoid(j,seed.completion(),proposal);
        assertEquals(retained,j.queryForList("SELECT * FROM listing_commission_side ORDER BY commission_id"));
        assertEquals(prepared,j.queryForList("SELECT * FROM listing_hr_commission_handler"));
        assertTrue(service.bounded(target,false).isEmpty());
        var sellerCase=new Target(new CaseSource(UUID.randomUUID(),50,109,111,"a".repeat(64)),881,1,"b".repeat(64));assertTrue(service.bounded(sellerCase,false).isEmpty());
        // 即使盘点通过后已有同案真实准备，旧页也不可再变为有效经办；不删除历史回执。
        assertThrows(AuthzException.class,()->service.boundedPage(target,List.of(seed.buyer().toString())));
        assertThrows(AuthzException.class,()->tx.execute(st->service.step(target,Effect.PREPARED_NO_EFFECT,null,candidate,205,null)));
        var activation=seal(Action.ACTIVATE,target,UUID.randomUUID(),113,205,"d".repeat(64),auth,ak.getPrivate(),clock);
        assertThrows(AuthzException.class,()->tx.execute(st->service.step(target,Effect.EFFECTIVE,activation,candidate,205,"e".repeat(64))));
        assertThrows(AuthzException.class,()->tx.execute(st->service.currentHandler(candidate.side().t(),true)));
        assertEquals(prepared,j.queryForList("SELECT * FROM listing_hr_commission_handler"));
        assertEquals(new ListingCommissionAuthority.Handler(103,203),service.currentHandler(candidate.side().t()));
        // 同一物理房再次挂牌成交后，只有新精确交易计入未结，不受另一笔确认作废污染。
        assertEquals(List.of(seed.signing()),ListingCommissionClosedOrigins.read(j,target,null).stream().filter(ListingCommissionClosedOrigins.Handled::voided).map(ListingCommissionClosedOrigins.Handled::signing).toList());
        j.update("UPDATE listing_info SET version=8 WHERE id=4");
        var next=ListingCommissionHrSourceFixture.generate(j);
        assertNotEquals(seed.completion(),next.completion());
        assertEquals(List.of(next.buyer().toString()),service.bounded(target,false).stream().map(x->x.side().id()).toList());
        assertEquals(List.of(next.seller().toString()),service.bounded(sellerCase,false).stream().map(x->x.side().id()).toList());
        var scope=new ListingHrScopeAdmission(j,50,clock,q->{throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);},market,local,lk.getPrivate());
        var domain=new ListingHrVacantDomain(j,scope,50,market,auth,clock,()->true);domain.bindCommissions(service);
        var expected=service.bounded(target,false).stream().map(ListingHrCommissionResponsibility.Candidate::item).toList();
        assertEquals(expected,domain.source(target).stream().filter(x->x.family()==Family.LISTING_APPOINTMENTS_AND_OTHER_WORK).findFirst().orElseThrow().items());
        // 同房另一笔完整真实交易仍可进入HR；旧案作废效果缺失则不猜已消费的旧操作。
        var oldEffect=j.queryForList("SELECT confirmation_id FROM listing_transfer_void_effect WHERE completion_id=?",String.class,seed.completion()).get(0);
        j.update("UPDATE listing_transfer_void_effect SET revision_after=99 WHERE confirmation_id=?",oldEffect);
        assertThrows(AuthzException.class,()->domain.source(target));
        System.out.println("HR_COMMISSION_CONFIRMED_VOID_EXCLUDES_OLD_PAGES_NOT_HISTORY_OR_RELISTED_TRADE_OK");
    }
    private static void install(JdbcTemplate j)throws Exception{
        ListingCommissionHrSourceFixture.schema(j);
        for(var path:List.of("../scripts/verification/fixtures/listing-hr-vacant-scope.sql","../sql/migrations/20261228_listing_commission_terms.sql","../sql/migrations/20261228_listing_commission_ledger.sql","../sql/migrations/20261216_listing_completed_transfer_void.sql",
                "../sql/migrations/20261225_hr_local_source_index.sql","../sql/migrations/20261225_hr_local_partial_prepare.sql",
                "../sql/migrations/20261225_hr_final_prepare.sql","../sql/migrations/20261225_hr_committed_page.sql","../sql/migrations/20261223_listing_hr_successor_handler.sql","../sql/migrations/20261225_listing_hr_paged_member.sql","../sql/migrations/20261228_listing_hr_commission_handler.sql")){
            for(var sql:Files.readString(Path.of(path)).replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","").replace(" DEFAULT CHARSET=utf8mb4","").replace(" STORED","")
                    .replace(",KEY ix_listing_hr_scope_actor(actor_id,company_id,original_store)","").split(";(?=\\n|$)"))if(!sql.isBlank())j.execute(sql);
        }
        j.execute("CREATE TABLE listing_transfer_void_effect(confirmation_id CHAR(36) PRIMARY KEY,completion_id CHAR(36),listing_id BIGINT,signing_id CHAR(36),approval_id CHAR(36),released_hold_id CHAR(36),revision_before BIGINT,revision_after BIGINT,listing_version_before BIGINT,listing_version_after BIGINT,status_record_id BIGINT,index_event_id CHAR(36),effected_ms BIGINT)");
        j.execute("CREATE TABLE listing_hr_domain_prepare(domain_prepared CHAR(64),case_ref CHAR(36),version_no BIGINT,target_digest CHAR(64))");
        j.execute("CREATE TABLE listing_hr_domain_prepare_item(domain_prepared CHAR(64),member_key VARCHAR(180))");
        j.execute("CREATE TABLE listing_hr_domain_effect(domain_effect CHAR(64),case_ref CHAR(36),version_no BIGINT,target_digest CHAR(64))");
        j.execute("CREATE TABLE listing_hr_domain_effect_item(domain_effect CHAR(64),member_key VARCHAR(180))");
        installRefund(j);
    }
    @Test void inheritedWorkAtCompletionUsesOnlyTheExactFormalSideAndRechecksCentralVisibility() throws Exception{
        for(String kind:List.of("PENDING_SIGNING","RETURNED_TRANSFER","RETURNED_SIGNING","UNSIGNED_SIGNING")){
            boolean dual=kind.equals("PENDING_SIGNING"), unsigned=kind.equals("UNSIGNED_SIGNING");
            var ds=new DriverManagerDataSource("jdbc:h2:mem:commission-origin-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
            var j=new JdbcTemplate(ds);install(j);
            var keys=KeyPairGenerator.getInstance("Ed25519");
            var mk=keys.generateKeyPair();var lk=keys.generateKeyPair();var market=new Pin("commission-market",mk.getPublic());var local=new Pin("commission-listing",lk.getPublic());
            var clock=Clock.systemUTC();var prior=UUID.randomUUID();var aggregate="e".repeat(64);var known=new java.util.concurrent.atomic.AtomicBoolean(true);
            HrHandoffEffectiveVisibilityRpc central=q->{q.verify(local,clock.instant());
                if(!known.get()||q.use()!=HrHandoffEffectiveVisibilityRpc.Purpose.VISIBLE_AFTER_COMPLETE||!q.caseRef().equals(prior)
                    ||q.version()!=1||!q.target().equals("c".repeat(64))||!q.receipt().equals(aggregate))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
                return HrHandoffEffectiveVisibilityRpc.Proof.sign(q,clock.instant(),market.id(),mk.getPrivate());};
            var actual=new ListingHrCommissionResponsibility(j,central,market,local,lk.getPrivate(),clock);
            actual.bindScope(new ListingHrScopeAdmission(j,50,clock,central,market,local,lk.getPrivate()));

            var seed=ListingCommissionHrSourceFixture.generate(j,dual,actual,k->{
                String hash="c".repeat(64),src="d".repeat(64),prep="b".repeat(64),effect="a".repeat(64);
                if(dual)j.update("""
                   INSERT INTO listing_hr_signing_followup(signing_id,listing_id,case_ref,version_no,target_digest,source_digest,company_id,original_store,
                   original_actor,next_actor,next_broker,prepared_id,effect_id) VALUES(?,4,?,1,?,?,50,881,109,111,211,?,?)
                   """,k.signing(),prior.toString(),hash,src,prep,effect);
                else if(kind.equals("RETURNED_TRANSFER"))j.update("""
                   INSERT INTO listing_hr_transfer_handler(signing_id,listing_id,case_ref,version_no,target_digest,source_digest,company_id,original_store_id,
                     original_actor,original_broker,next_actor,next_broker,prepared_id,effect_id,approval_id,hold_id,registration_revision,return_id,prior_submission_id,prior_evidence_revision,prior_material_digest)
                   VALUES(?,4,?,1,?,?,50,881,109,209,111,211,?,?,?,?,2,?,?,1,?)
                   """,k.signing(),prior.toString(),hash,src,prep,effect,k.approval(),k.hold(),UUID.randomUUID().toString(),UUID.randomUUID().toString(),src);
                else if(kind.equals("RETURNED_SIGNING")){
                    var ev=UUID.randomUUID().toString();
                    j.update("""
                       INSERT INTO listing_hr_returned_signing_handler(signing_id,listing_id,case_ref,version_no,target_digest,source_digest,company_id,
                        original_store,original_actor,original_broker,next_actor,next_broker,prepared_id,effect_id) VALUES(?,4,?,1,?,?,50,881,109,209,111,211,?,?)
                       """,k.signing(),prior.toString(),hash,src,prep,effect);
                    j.update("INSERT INTO listing_hr_returned_signing_continuation(event_id,signing_id,case_ref,version_no,effect_id,actual_actor,actual_broker) VALUES(?,?,?,1,?,111,211)",ev,k.signing(),prior.toString(),effect);
                    j.update("INSERT INTO listing_signing_revision(event_id,actor_user_id,signing_id,listing_id,hold_id,revision_after,action,declared_price_yuan,request_hash) VALUES(?,111,?,4,?,3,'RESUBMIT',715.00,?)",ev,k.signing(),k.hold(),new byte[32]);
                    j.update("UPDATE listing_signing_registration SET registration_revision=4 WHERE signing_id=?",k.signing());
                    j.update("UPDATE listing_signing_approval SET facts_revision=3,revision_after=4 WHERE signing_id=?",k.signing());
                    j.update("UPDATE listing_transfer_submission SET signing_revision=4 WHERE signing_id=?",k.signing());
                    j.update("UPDATE listing_transfer_completion SET signing_revision=4 WHERE signing_id=?",k.signing());
                }else{
                    // 旧草稿经纪人不是签约时的实际办理人。凭原案、主位和日店留证才能继承。
                    j.update("UPDATE listing_signing_draft SET actor_user_id=107,broker_id=207 WHERE draft_id=?",k.draft());
                    j.update("INSERT INTO listing_hr_unsigned_signing_handler(draft_id,listing_id,case_ref,version_no,target_digest,source_digest,company_id,original_store,original_actor,original_broker,next_actor,next_broker,prepared_id,effect_id) VALUES(?,4,?,1,?,?,50,881,107,207,109,209,?,?)",k.draft(),prior.toString(),hash,src,prep,effect);
                    j.update("INSERT INTO listing_hr_unsigned_signing_submission(signing_id,draft_id,listing_id,initial_hold_id,case_ref,version_no,effect_id,original_actor,original_broker,actual_actor,actual_broker,company_id,original_store,receipt_digest) VALUES(?,?,4,?,?,1,?,107,207,109,209,50,881,?)",k.signing(),k.draft(),k.hold(),prior.toString(),effect,src);
                    j.update("INSERT INTO listing_signing_single_submission_day_store_origin(signing_id,draft_id,hold_id,listing_id,actor_user_id,broker_id,company_id,current_store_org_id,receipt_digest,command_id,verified_at_epoch) VALUES(?,?,?,4,109,209,50,881,?,'synthetic-formal-confirm',1)",k.signing(),k.draft(),k.hold(),src);
                }
                j.update("INSERT INTO listing_hr_domain_effect(domain_effect,case_ref,version_no,target_digest) VALUES(?,?,1,?)",aggregate,prior.toString(),hash);
                j.update("INSERT INTO listing_hr_domain_effect_item(domain_effect,member_key) VALUES(?,?)",aggregate,kind+":4:"+(unsigned?k.draft():k.signing())+":"+effect);
            });
            var buyer=ListingCommissionService.verifyHandoffTarget(j,seed.buyer());var seller=ListingCommissionService.verifyHandoffTarget(j,seed.seller());
            var to=new ListingCommissionAuthority.Handler(unsigned?109:111,unsigned?209:211);
            assertEquals(109,seller.originalActor());assertEquals(781,seller.originalStoreOrg());assertEquals(to,actual.currentHandler(seller));
            assertEquals(dual?new ListingCommissionAuthority.Handler(103,203):to,actual.currentHandler(buyer));
            assertEquals(dual?1:2,j.queryForObject("SELECT COUNT(*) FROM listing_hr_commission_origin_handler WHERE prior_case=? AND next_actor=?",Integer.class,prior.toString(),to.actor()));
            var next=new Target(new CaseSource(UUID.randomUUID(),50,to.actor(),115,"a".repeat(64)),881,1,"b".repeat(64));
            assertEquals(dual?1:2,actual.bounded(next,false).size());
            known.set(false);assertThrows(AuthzException.class,()->actual.currentHandler(seller));
            if(dual)assertEquals(new ListingCommissionAuthority.Handler(103,203),actual.currentHandler(buyer));
            known.set(true);
            // 删除继承留证不是交还原经纪；原交易仍有生效经办时即使旧身份仍有效也拒绝回退。
            j.update("DELETE FROM listing_hr_commission_origin_handler WHERE commission_id=?",seed.seller().toString());
            assertThrows(AuthzException.class,()->actual.currentHandler(seller));
        }
        System.out.println("HR_COMMISSION_PENDING_RETURNED_SIGNING_TRANSFER_AND_UNSIGNED_BEFORE_COMPLETION_EXACT_PROOF_OK");
    }
    private static String decision(Target t,UserSeal seal){
        return HrHandoffCompletionEvidence.digest(seal.action().name()+"\n"+t.binding()+"\n"+seal.actor()+"\n"+seal.request()+"\n"+seal.previousStep());
    }
    private static UserSeal seal(Action a,Target t,UUID request,long actor,long broker,String previous,Pin pin,java.security.PrivateKey key,Clock clock){
        long at=clock.instant().getEpochSecond();
        var unsigned=new UserSeal(a,t.binding(),request,actor,broker,"d".repeat(64),previous,at,at+8,pin.id(),null);
        return new UserSeal(a,t.binding(),request,actor,broker,"d".repeat(64),previous,at,at+8,pin.id(),ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(
                "bkanent:hr-handoff:completion:v1:auth:"+HrHandoffCompletionEvidence.purposeToken(a),AuthzContract.ALGORITHM,unsigned.bytes(),key)));
    }
}
