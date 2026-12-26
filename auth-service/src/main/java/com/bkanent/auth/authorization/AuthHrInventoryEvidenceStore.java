package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

/** Auth实际验签页的本库原证，阶段/页/当前权限不由协调器说了算。没有发票或执行能力。 */
final class AuthHrInventoryEvidenceStore {
    enum Purpose { SOURCE_RECHECK, PREPARE_RECHECK, FINAL_RECHECK, COMMIT_RECHECK }
    enum State { COLLECTING, READY, VERIFIED, ABANDONED, FAILED }
    record Attempt(UUID id,Target target,UUID request,String command,Purpose purpose,long started,Map<Domain,UUID> captures,
                   int nextFamily,int nextOffset,State state,String root,AuthzErrorCode failure,Long verifiedEpoch){}
    private record Stored(long verified,HrHandoffManifestPage page){}
    private record ObservedAnchor(long verified,HrHandoffDomainAnchor evidence){}
    private final AuthorizationRepository repo;
    private final AuthHrReviewCommandStore commands;
    private final Clock clock;
    private final AuthHrCentralObservation central;
    private final Map<Domain,Pin> pins;
    private final ObjectMapper json=new ObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    AuthHrInventoryEvidenceStore(AuthorizationRepository repo,AuthHrReviewCommandStore commands,Clock clock,Map<Domain,Pin> pins,AuthHrCentralObservation central){
        this.repo=Objects.requireNonNull(repo);this.commands=Objects.requireNonNull(commands);
        this.clock=Objects.requireNonNull(clock);this.pins=Map.copyOf(pins);this.central=Objects.requireNonNull(central);
        if(!this.pins.keySet().equals(EnumSet.allOf(Domain.class))||this.pins.values().stream()
                .map(p->Base64.getEncoder().encodeToString(p.key().getEncoded())).distinct().count()!=Domain.values().length)throw conflict();
    }
    // 中央当前原案证由本库按限定端点主动取得；调用方不能提供空校验或自报案状态。
    Attempt begin(Target t,UUID request,String command,Purpose purpose){
        if(t==null||request==null||purpose==null)throw conflict();
        var observed=observe(t,request,command,purpose);
        return repo.withWriterLock(()->{
            current(t,request,command,purpose,observed);
            var existing=repo.jdbc().queryForList("""
                   SELECT attempt_id FROM auth_hr_inventory_attempt WHERE case_ref=? AND version_no=? AND purpose=? AND active_slot=1 FOR UPDATE
                   """,String.class,t.source().caseRef().toString(),t.version(),purpose.name());
            if(existing.size()>1)throw conflict();
            if(!existing.isEmpty()){
                var old=match(t,UUID.fromString(existing.get(0)),request,command,purpose);
                // 只读复核的旧根短窗确已逾期，保留原VERIFIED及全部历史页，只释放本次技术游标。
                // 新盘点必须从四域全新实际快照开始；当前原批准请求、当前权限及范围刚在上方独立核实。
                if((purpose!=Purpose.SOURCE_RECHECK&&purpose!=Purpose.COMMIT_RECHECK)||old.state()!=State.VERIFIED||old.verifiedEpoch()==null
                        ||clock.instant().getEpochSecond()<Math.addExact(old.verifiedEpoch(),8))return old;
                one("UPDATE auth_hr_inventory_attempt SET active_slot=NULL WHERE attempt_id=? AND status='VERIFIED' AND active_slot=1",
                        old.id().toString());
            }
            var started=clock.instant().getEpochSecond();
            var id=UUID.randomUUID();var captures=new EnumMap<Domain,UUID>(Domain.class);
            for(var d:Domain.values())captures.put(d,UUID.randomUUID());
            one("""
                INSERT INTO auth_hr_inventory_attempt(attempt_id,case_ref,version_no,target_digest,target_evidence,command_digest,request_id,purpose,started_epoch,
                 customer_capture,listing_capture,marketing_capture,agent_capture,next_family,next_offset,status,verified_root,active_slot)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,0,0,'COLLECTING',NULL,1)
                """,id.toString(),t.source().caseRef().toString(),t.version(),t.binding(),encode(t),command,request.toString(),purpose.name(),started,
                    captures.get(Domain.CUSTOMER).toString(),captures.get(Domain.LISTING).toString(),
                    captures.get(Domain.MARKETING).toString(),captures.get(Domain.AGENT).toString());
            current(t,request,command,purpose,observed);
            return load(t,id);
        });
    }

    // 短窗口先独立验本域实际源/接手范围签名。后续页只复原此原锚，不能重新刷新原rights。
    Attempt recordAnchor(Target t,UUID attemptId,UUID request,String command,HrHandoffDomainAnchor anchor,Purpose purpose){
        if(anchor==null)throw conflict();
        var observed=observe(t,request,command,purpose);
        return repo.withWriterLock(()->{
            var attempt=match(t,attemptId,request,command,purpose);current(t,request,command,purpose,observed);
            if(attempt.state()!=State.COLLECTING||!attempt.captures().get(anchor.domain()).equals(anchor.capture())
                    ||anchor.observed()<attempt.started())throw conflict();
            var now=clock.instant();anchor.verify(t,pins.get(anchor.domain()),now);
            var existing=anchor(attemptId,anchor.domain());
            if(existing!=null){
                if(!existing.evidence().equals(anchor))throw conflict();
                return attempt;
            }
            one("INSERT INTO auth_hr_inventory_anchor(attempt_id,domain_name,verified_epoch,anchor_evidence) VALUES(?,?,?,?)",
                    attemptId.toString(),anchor.domain().name(),now.getEpochSecond(),encode(anchor));
            current(t,request,command,purpose,observed);return attempt;
        });
    }
    Attempt record(Target t,UUID attemptId,UUID request,String command,HrHandoffManifestPage page,Purpose purpose){
        if(page==null)throw conflict();
        var observed=observe(t,request,command,purpose);
        return repo.withWriterLock(()->{
            var a=match(t,attemptId,request,command,purpose);
            if(a.state()==State.ABANDONED||a.state()==State.FAILED)throw conflict();
            current(t,request,command,purpose,observed);
            var now=clock.instant();
            page.verify(t,pins.get(page.domain()),now);
            if(!a.captures().get(page.domain()).equals(page.capture())||page.observed()<a.started())throw conflict();
            var anchor=verifiedAnchor(t,attemptId,page.domain());
            if(!anchor.matches(page))throw conflict();
            int family=page.family().ordinal();
            var previous=find(attemptId,family,page.from());
            if(previous!=null){
                if(!sameObservation(previous.page(),page)||previous.verified()<previous.page().issued()
                        ||previous.verified()>=previous.page().expires())throw conflict();
                return a; // 保留第一次真正验签的页和时刻；重复传输不覆盖原证。
            }
            if(a.state()!=State.COLLECTING||a.nextFamily()!=family||a.nextOffset()!=page.from())throw conflict();
            one("INSERT INTO auth_hr_inventory_page(attempt_id,family_no,page_offset,verified_epoch,source_page) VALUES(?,?,?,?,?)",
                    attemptId.toString(),family,page.from(),now.getEpochSecond(),encode(page));
            int nextFamily=page.last()?Math.addExact(family,1):family;
            int nextOffset=page.last()?0:Math.addExact(page.from(),page.items().size());
            State next=nextFamily==Family.values().length?State.READY:State.COLLECTING;
            one("""
                UPDATE auth_hr_inventory_attempt SET next_family=?,next_offset=?,status=?
                WHERE attempt_id=? AND next_family=? AND next_offset=? AND status='COLLECTING'
                """,nextFamily,nextOffset,next.name(),attemptId.toString(),family,page.from());
            current(t,request,command,purpose,observed);
            return load(t,attemptId);
        });
    }

    // 仅真实未封盘点任务已中断/取消时释放本次技术槽；保留原页历史，绝不从旧事务继续盘点。
    Attempt abandonIncomplete(Target t,UUID attempt,UUID request,String command,Purpose purpose){
        var observed=observe(t,request,command,purpose);
        return repo.withWriterLock(()->{
            var actual=match(t,attempt,request,command,purpose);current(t,request,command,purpose,observed);
            if(actual.state()==State.ABANDONED)return actual;
            if(actual.state()!=State.COLLECTING&&actual.state()!=State.READY)throw conflict();
            one("UPDATE auth_hr_inventory_attempt SET status='ABANDONED',active_slot=NULL WHERE attempt_id=? AND status=? AND active_slot=1",
                    attempt.toString(),actual.state().name());
            current(t,request,command,purpose,observed);return load(t,attempt);
        });
    }

    Attempt status(Target t,UUID attempt,UUID request,String command,Purpose purpose){
        var observed=observe(t,request,command,purpose);
        return repo.withWriterLock(()->{
            var actual=match(t,attempt,request,command,purpose);
            current(t,request,command,purpose,observed);
            return actual;
        });
    }
    /** 不持久跨RPC用户票，不用过期原页签发新票；终验只重建过去实际验签的证据，逐页再核当前命令。 */
    String verifyWhole(Target t,UUID id,UUID request,String command,Purpose purpose){
        observe(t,request,command,purpose);
        var a=repo.withWriterLock(()->match(t,id,request,command,purpose));
        if(a.state()!=State.READY&&a.state()!=State.VERIFIED)throw conflict();
        var assembler=new HrHandoffManifestAccumulator(t,pins,a.captures(),Instant.ofEpochSecond(a.started()));
        for(var family:Family.values()){
            int offset=0;var anchor=verifiedAnchor(t,id,family.domain());
            while(true){
                observe(t,request,command,purpose);
                var stored=find(id,family.ordinal(),offset);
                if(stored==null||!anchor.matches(stored.page())||stored.verified()<stored.page().issued()||stored.verified()>=stored.page().expires())throw conflict();
                assembler.accept(stored.page(),Instant.ofEpochSecond(stored.verified()));
                if(stored.page().last())break;
                offset=Math.addExact(offset,stored.page().items().size());
            }
        }
        var verified=assembler.finishVerified();
        String root=digest(verified.manifest());
        var cuts=verified.cuts();
        var departments=new HashSet<Long>();
        for(var domain:Domain.values())departments.addAll(verifiedAnchor(t,id,domain).rights().departments());
        var finalObservation=observe(t,request,command,purpose);
        repo.withWriterLock(()->{
            var existing=match(t,id,request,command,purpose);
            current(t,request,command,purpose,finalObservation);
            // 不能以原审批代替逐族业务许可，或用别的部门的域接手范围完成同案。
            var original=commands.currentFacts(t,request,command);
            if(departments.stream().anyMatch(dept->dept!=original.department()))throw conflict();
            var now=clock.instant();
            var recipient=repo.snapshot(t.source().receiver(),now).orElseThrow(AuthHrInventoryEvidenceStore::conflict);
            HrHandoffAuthorityConfiguration.requireRecipientOperations(t,cuts,op->recipient.hasPermission(op,now),original.originalListingRead());
            if(existing.state()==State.VERIFIED){
                if(!root.equals(existing.root()))throw conflict();
                return null;
            }
            if(existing.state()!=State.READY)throw conflict();
            one("UPDATE auth_hr_inventory_attempt SET status='VERIFIED',verified_root=?,verified_epoch=? WHERE attempt_id=? AND status='READY'",
                    root,clock.instant().getEpochSecond(),id.toString());
            current(t,request,command,purpose,finalObservation);
            return null;
        });
        return root;
    }

    // 仅原独审请求的当前已核完整根。真实旧根时间固定，重读历史证绝不延长可签原审批的短窗口。
    record FreshReview(AuthHrReviewCommandStore.Command command,long proofDeadline){}
    FreshReview freshReview(Target target,UUID attempt,UUID request,String command){
        var purpose=Purpose.SOURCE_RECHECK;var observed=observe(target,request,command,purpose);
        return repo.withWriterLock(()->{
            var actual=match(target,attempt,request,command,purpose);
            current(target,request,command,purpose,observed);
            if(actual.state()!=State.VERIFIED||!target.manifestDigest().equals(actual.root())||actual.verifiedEpoch()==null)throw conflict();
            // 已退役的真实历史源证不可再次成为当前审批授权，即使本机时钟调整。
            if(!repo.jdbc().queryForList("SELECT attempt_id FROM auth_hr_inventory_attempt WHERE case_ref=? AND version_no=? AND purpose=? AND active_slot=1",
                    String.class,target.source().caseRef().toString(),target.version(),purpose.name()).equals(List.of(attempt.toString())))
                throw new AuthzException(AuthzErrorCode.EXPIRED);
            var original=commands.currentFacts(target,request,command);
            long expires=Math.min(observed.proof().expires(),Math.min(original.deadline(),Math.addExact(actual.verifiedEpoch(),8)));
            if(expires<=clock.instant().getEpochSecond())throw new AuthzException(AuthzErrorCode.EXPIRED);
            return new FreshReview(original,expires);
        });
    }
    // 只读本案实际已验准备源证的单页。不是执行票；后续本域仍需在锁事务校核真实原项和占位。
    record PreparationPageFact(Target target,UUID attempt,UUID capture,Domain domain,HrHandoffBatchPlan.Page page,
                               String approval,String source,long recipientBroker,long expires){}
    PreparationPageFact preparationPage(Target target,UUID attempt,UUID request,String command,Domain domain,
                                        HrHandoffBatchPlan.Page planned,String approval){
        if(domain==null||planned==null||planned.family().domain()!=domain||approval==null)throw conflict();
        var purpose=Purpose.PREPARE_RECHECK;var observed=observe(target,request,command,purpose);
        return repo.withWriterLock(()->{
            var actual=match(target,attempt,request,command,purpose);
            current(target,request,command,purpose,observed);
            if(actual.state()!=State.VERIFIED||!target.manifestDigest().equals(actual.root())||actual.verifiedEpoch()==null)throw conflict();
            if(!repo.jdbc().queryForList("SELECT attempt_id FROM auth_hr_inventory_attempt WHERE case_ref=? AND version_no=? AND purpose=? AND active_slot=1",
                    String.class,target.source().caseRef().toString(),target.version(),purpose.name()).equals(List.of(attempt.toString())))throw conflict();
            var original=commands.currentFacts(target,request,command);
            var expected=digest(Action.INDEPENDENT_REVIEW.name()+"\n"+target.binding()+"\n"+original.reviewer()+"\n"+original.request()+"\n"+original.accept());
            if(!expected.equals(approval)||!expected.equals(observed.proof().approval()))throw conflict();
            var anchor=verifiedAnchor(target,attempt,domain);
            var stored=find(attempt,planned.family().ordinal(),planned.from());
            if(stored==null||!anchor.matches(stored.page())||!actual.captures().get(domain).equals(stored.page().capture())
                    ||stored.verified()<stored.page().issued()||stored.verified()>=stored.page().expires())throw conflict();
            stored.page().verify(target,pins.get(domain),Instant.ofEpochSecond(stored.verified()));
            if(!planned.equals(HrHandoffBatchPlan.fromVerifiedSourcePage(target,stored.page())))throw conflict();
            if(anchor.rights().departments().stream().anyMatch(dept->dept!=original.department()))throw conflict();
            current(target,request,command,purpose,observed);
            long now=clock.instant().getEpochSecond();
            long deadline=Math.min(original.deadline(),Math.min(observed.proof().expires(),Math.addExact(now,8)));
            if(deadline<=now)throw new AuthzException(AuthzErrorCode.EXPIRED);
            return new PreparationPageFact(target,attempt,stored.page().capture(),domain,planned,expected,
                    stored.page().sourceRoot(),original.recipientBroker(),deadline);
        });
    }

    record FinalPageFact(UUID preparedCapture,UUID finalCapture,String source,long broker,long expires){}
    // 最终真源与最初局部准备根独立取证；必须是本库两套实际已核完整根的同一页，不能把旧8秒票续期。
    FinalPageFact finalPreparationPage(Target t,UUID originalAttempt,UUID finalAttempt,UUID request,String command,Domain domain,
                                       HrHandoffBatchPlan.Page planned,String approval){
        if(originalAttempt==null||finalAttempt==null||originalAttempt.equals(finalAttempt)||domain==null||planned==null
                ||planned.family().domain()!=domain||approval==null)throw conflict();
        var first=observe(t,request,command,Purpose.PREPARE_RECHECK);
        var latest=observe(t,request,command,Purpose.FINAL_RECHECK);
        return repo.withWriterLock(()->{
            current(t,request,command,Purpose.PREPARE_RECHECK,first);
            current(t,request,command,Purpose.FINAL_RECHECK,latest);
            var old=activeVerifiedPage(t,originalAttempt,request,command,Purpose.PREPARE_RECHECK,domain,planned);
            var recent=activeVerifiedPage(t,finalAttempt,request,command,Purpose.FINAL_RECHECK,domain,planned);
            var original=commands.currentFacts(t,request,command);
            var expected=digest(Action.INDEPENDENT_REVIEW.name()+"\n"+t.binding()+"\n"+original.reviewer()+"\n"+original.request()+"\n"+original.accept());
            if(!approval.equals(expected)||!approval.equals(first.proof().approval())||!approval.equals(latest.proof().approval())
                    ||old.page().capture().equals(recent.page().capture())||!old.page().sourceRoot().equals(recent.page().sourceRoot()))throw conflict();
            for(var id:List.of(originalAttempt,finalAttempt)){
                var anchor=verifiedAnchor(t,id,domain);
                if(anchor.rights().departments().stream().anyMatch(dept->dept!=original.department()))throw conflict();
            }
            current(t,request,command,Purpose.PREPARE_RECHECK,first);current(t,request,command,Purpose.FINAL_RECHECK,latest);
            long now=clock.instant().getEpochSecond();
            long deadline=Math.min(original.deadline(),Math.min(first.proof().expires(),Math.min(latest.proof().expires(),Math.addExact(now,8))));
            if(deadline<=now)throw new AuthzException(AuthzErrorCode.EXPIRED);
            return new FinalPageFact(old.page().capture(),recent.page().capture(),recent.page().sourceRoot(),original.recipientBroker(),deadline);
        });
    }
    record ActivationFacts(AuthHrReviewCommandStore.Command original,String fence,long deadline){}
    // 既有唯一不可逆动作的实时Auth核准；四域实际完成无效果签收和独立当前真源缺一不可。
    ActivationFacts activationFacts(HrHandoffFinalActivateRpc.Request q,Pin market,Pin auth){
        var t=q.target();
        var prepared=observe(t,q.originalRequest(),q.command(),Purpose.PREPARE_RECHECK);
        var finals=observe(t,q.originalRequest(),q.command(),Purpose.FINAL_RECHECK);
        var latest=observe(t,q.originalRequest(),q.command(),Purpose.COMMIT_RECHECK);
        return repo.withWriterLock(()->{
            current(t,q.originalRequest(),q.command(),Purpose.PREPARE_RECHECK,prepared);
            current(t,q.originalRequest(),q.command(),Purpose.FINAL_RECHECK,finals);
            current(t,q.originalRequest(),q.command(),Purpose.COMMIT_RECHECK,latest);
            var original=commands.currentFacts(t,q.originalRequest(),q.command());
            var expected=digest(Action.INDEPENDENT_REVIEW.name()+"\n"+t.binding()+"\n"+original.reviewer()+"\n"+original.request()+"\n"+original.accept());
            if(!q.approval().equals(expected)||!expected.equals(prepared.proof().approval())||!expected.equals(finals.proof().approval())
                    ||!expected.equals(latest.proof().approval()))throw conflict();
            var fresh=match(t,q.commitAttempt(),q.originalRequest(),q.command(),Purpose.COMMIT_RECHECK);
            if(fresh.state()!=State.VERIFIED||!t.manifestDigest().equals(fresh.root())||fresh.verifiedEpoch()==null)throw conflict();
            var aggregates=new ArrayList<String>();
            for(var d:Domain.values()){
                var nested=q.domains().get(d);if(nested==null)throw conflict();
                var command=nested.command();var view=nested.view();var page=command.request().page();
                var old=activeVerifiedPage(t,q.preparedAttempt(),q.originalRequest(),q.command(),Purpose.PREPARE_RECHECK,d,page);
                var latestFinal=activeVerifiedPage(t,q.finalAttempt(),q.originalRequest(),q.command(),Purpose.FINAL_RECHECK,d,page);
                var atCommit=activeVerifiedPage(t,q.commitAttempt(),q.originalRequest(),q.command(),Purpose.COMMIT_RECHECK,d,page);
                boolean last=page.last()&&(page.family().ordinal()+1==Family.values().length||Family.values()[page.family().ordinal()+1].domain()!=d);
                if(!last||view.state()!=HrHandoffDomainFinalPageRpc.State.VERIFIED_NO_EFFECT||view.preparedReceipt()==null
                        ||!command.request().target().equals(t)||!command.request().originalRequest().equals(q.originalRequest())
                        ||!command.request().command().equals(q.command())||!command.request().approval().equals(expected)||command.request().domain()!=d
                        ||!command.request().preparedAttempt().equals(q.preparedAttempt())||!command.request().finalAttempt().equals(q.finalAttempt())
                        ||!command.permit().preparedCapture().equals(old.page().capture())||!command.permit().finalCapture().equals(latestFinal.page().capture())
                        ||!command.permit().source().equals(old.page().sourceRoot())||!old.page().sourceRoot().equals(latestFinal.page().sourceRoot())
                        ||!latestFinal.page().sourceRoot().equals(atCommit.page().sourceRoot())
                        ||command.permit().recipientBroker()!=original.recipientBroker())throw conflict();
                // 已真实发生的域末页回执是历史事实；这里只核签，不拿历史票当当前执行资格。
                var seen=Instant.ofEpochSecond(view.issued());
                command.verify(command.mode(),d,market,auth,seen);view.verify(command,pins.get(d),seen);
                var actualRights=verifiedAnchor(t,q.commitAttempt(),d);
                if(actualRights.rights().departments().stream().anyMatch(dept->dept!=original.department()))throw conflict();
                aggregates.add(view.preparedReceipt());
            }
            current(t,q.originalRequest(),q.command(),Purpose.PREPARE_RECHECK,prepared);
            current(t,q.originalRequest(),q.command(),Purpose.FINAL_RECHECK,finals);
            current(t,q.originalRequest(),q.command(),Purpose.COMMIT_RECHECK,latest);
            long deadline=Math.min(original.deadline(),Math.min(prepared.proof().expires(),Math.min(finals.proof().expires(),
                    Math.min(latest.proof().expires(),Math.addExact(fresh.verifiedEpoch(),8)))));
            if(deadline<=clock.instant().getEpochSecond())throw new AuthzException(AuthzErrorCode.EXPIRED);
            return new ActivationFacts(original,digest(expected+"\n"+String.join("\n",aggregates)),deadline);
        });
    }
    private Stored activeVerifiedPage(Target t,UUID id,UUID request,String command,Purpose purpose,Domain d,HrHandoffBatchPlan.Page p){
        var a=match(t,id,request,command,purpose);
        if(a.state()!=State.VERIFIED||a.verifiedEpoch()==null||!t.manifestDigest().equals(a.root())
                ||!repo.jdbc().queryForList("SELECT attempt_id FROM auth_hr_inventory_attempt WHERE case_ref=? AND version_no=? AND purpose=? AND active_slot=1",
                        String.class,t.source().caseRef().toString(),t.version(),purpose.name()).equals(List.of(id.toString())))throw conflict();
        var anchor=verifiedAnchor(t,id,d);var stored=find(id,p.family().ordinal(),p.from());
        if(stored==null||!anchor.matches(stored.page())||!a.captures().get(d).equals(stored.page().capture())
                ||stored.verified()<stored.page().issued()||stored.verified()>=stored.page().expires())throw conflict();
        stored.page().verify(t,pins.get(d),Instant.ofEpochSecond(stored.verified()));
        if(!p.equals(HrHandoffBatchPlan.fromVerifiedSourcePage(t,stored.page())))throw conflict();
        return stored;
    }

    // 后台核全不需要保存原人短票、调用方对象或猜测目标。只取实际已持久的READY原案，重启仍按原命令复核。
    record ReadyCandidate(UUID id,Target target,UUID request,String command,Purpose purpose){}
    ReadyCandidate nextReady(){
        var candidates=repo.jdbc().query("""
                SELECT attempt_id,target_digest,target_evidence,request_id,command_digest,purpose
                FROM auth_hr_inventory_attempt WHERE status='READY' AND active_slot=1
                ORDER BY COALESCE(last_checked_epoch,0),started_epoch,attempt_id LIMIT 1
                """,(r,n)->{
            var target=decodeTarget(r.getString(3));
            if(!target.binding().equals(r.getString(2)))throw conflict();
            return new ReadyCandidate(UUID.fromString(r.getString(1)),target,UUID.fromString(r.getString(4)),r.getString(5),Purpose.valueOf(r.getString(6)));
        });
        if(candidates.size()>1)throw conflict();
        return candidates.isEmpty()?null:candidates.get(0);
    }
    // 这里只记录真实后台核验的本库结果。不可更新中央审批、原业务状态或签出技术执行权。
    void recordReadyFailure(ReadyCandidate candidate,AuthzErrorCode code){
        if(candidate==null||code==null)throw conflict();
        boolean unavailable=code==AuthzErrorCode.AUTHORIZATION_UNAVAILABLE;
        repo.withWriterLock(()->{
            var actual=match(candidate.target(),candidate.id(),candidate.request(),candidate.command(),candidate.purpose());
            if(actual.state()!=State.READY)return null; // 别的真实处理已落定，历史不可覆盖
            var now=clock.instant().getEpochSecond();
            if(unavailable){
                one("UPDATE auth_hr_inventory_attempt SET last_checked_epoch=? WHERE attempt_id=? AND status='READY'",now,candidate.id().toString());
            }else{
                one("UPDATE auth_hr_inventory_attempt SET status='FAILED',failure_code=?,last_checked_epoch=? WHERE attempt_id=? AND status='READY'",
                        code.name(),now,candidate.id().toString());
            }
            return null;
        });
    }
    private Target decodeTarget(String wire){
        try{return json.readValue(wire,Target.class);}catch(com.fasterxml.jackson.core.JsonProcessingException bad){throw conflict();}
    }
    AuthHrReviewCommandStore.CurrentObservation inspectCurrent(Target t,UUID request,String command,Purpose purpose){
        if(Thread.currentThread().isInterrupted())throw unavailable();
        // 先独立核中央当前原请求阶段，再按本库同一原命令读取当前授权事实；无新attempt、无票。
        var observed=central.observe(t,request,command,purpose);
        return repo.withWriterLock(()->{
            central.verify(observed,t,request,command,purpose);
            var current=commands.inspectCurrent(t,request,command);
            central.verify(observed,t,request,command,purpose);return current;
        });
    }
    private AuthHrCentralObservation.Observed observe(Target t,UUID request,String command,Purpose purpose){
        // 关停/取消时没有整根完成证据，绝不能把暂停当作完成。
        if(Thread.currentThread().isInterrupted())throw unavailable();
        commands.currentFacts(t,request,command);
        var observed=central.observe(t,request,command,purpose);
        current(t,request,command,purpose,observed);
        return observed;
    }
    private void current(Target t,UUID request,String command,Purpose purpose,AuthHrCentralObservation.Observed observed){
        if(Thread.currentThread().isInterrupted())throw unavailable();
        central.verify(observed,t,request,command,purpose);
        commands.currentFacts(t,request,command);
    }
    private Attempt match(Target t,UUID id,UUID request,String command,Purpose purpose){
        var a=load(t,id);
        if(a==null||!a.request().equals(request)||!a.command().equals(command)||a.purpose()!=purpose)throw conflict();
        return a;
    }
    private Attempt load(Target t,UUID id){
        if(t==null||id==null)throw conflict();
        var rows=repo.jdbc().query("""
                SELECT case_ref,version_no,target_digest,command_digest,request_id,purpose,started_epoch,customer_capture,
                 listing_capture,marketing_capture,agent_capture,next_family,next_offset,status,verified_root,target_evidence,failure_code,verified_epoch
                FROM auth_hr_inventory_attempt WHERE attempt_id=? FOR UPDATE
                """,(r,n)->{
            if(!t.source().caseRef().toString().equals(r.getString(1))||t.version()!=r.getLong(2)||!t.binding().equals(r.getString(3))||!t.equals(decodeTarget(r.getString(16))))throw conflict();
            var captures=new EnumMap<Domain,UUID>(Domain.class);
            for(var d:Domain.values())captures.put(d,UUID.fromString(r.getString(8+d.ordinal())));
            var state=State.valueOf(r.getString(14));var wire=r.getString(17);
            var failure=wire==null?null:AuthzErrorCode.valueOf(wire);
            var verifiedEpoch=r.getObject(18,Long.class);
            if((state==State.FAILED)!=(failure!=null)||(state==State.VERIFIED)!=(verifiedEpoch!=null))throw conflict();
            return new Attempt(id,t,UUID.fromString(r.getString(5)),r.getString(4),Purpose.valueOf(r.getString(6)),r.getLong(7),
                    Map.copyOf(captures),r.getInt(12),r.getInt(13),state,r.getString(15),failure,verifiedEpoch);
        },id.toString());
        if(rows.size()!=1)throw conflict();
        return rows.get(0);
    }
    private Stored find(UUID id,int family,int offset){
        var rows=repo.jdbc().query("SELECT verified_epoch,source_page FROM auth_hr_inventory_page WHERE attempt_id=? AND family_no=? AND page_offset=?",
                (r,n)->new Stored(r.getLong(1),decode(r.getString(2))),id.toString(),family,offset);
        if(rows.size()>1)throw conflict();
        return rows.isEmpty()?null:rows.get(0);
    }
    private ObservedAnchor anchor(UUID id,Domain domain){
        var rows=repo.jdbc().query("SELECT verified_epoch,anchor_evidence FROM auth_hr_inventory_anchor WHERE attempt_id=? AND domain_name=?",
                (r,n)->new ObservedAnchor(r.getLong(1),decodeAnchor(r.getString(2))),id.toString(),domain.name());
        if(rows.size()>1)throw conflict();
        return rows.isEmpty()?null:rows.get(0);
    }
    private HrHandoffDomainAnchor verifiedAnchor(Target t,UUID id,Domain domain){
        var recorded=anchor(id,domain);
        if(recorded==null||recorded.evidence().domain()!=domain)throw conflict();
        // 只核原实际收到时的源和rights短签，绝不把历史时刻当作当前许可。
        recorded.evidence().verify(t,pins.get(domain),Instant.ofEpochSecond(recorded.verified()));
        return recorded.evidence();
    }
    private HrHandoffDomainAnchor decodeAnchor(String wire){
        try{return json.readValue(wire,HrHandoffDomainAnchor.class);}catch(com.fasterxml.jackson.core.JsonProcessingException bad){throw conflict();}
    }
    private static boolean sameObservation(HrHandoffManifestPage a,HrHandoffManifestPage b){
        return a.target().equals(b.target())&&a.capture().equals(b.capture())&&a.family()==b.family()&&a.sourceRoot().equals(b.sourceRoot())
                &&a.coverage().equals(b.coverage())&&a.from()==b.from()&&a.total()==b.total()&&a.items().equals(b.items())
                &&a.links().equals(b.links())&&a.observed()==b.observed();
    }
    private String encode(Object page){
        try{return json.writeValueAsString(page);}catch(com.fasterxml.jackson.core.JsonProcessingException bad){throw conflict();}
    }
    private HrHandoffManifestPage decode(String wire){
        try{return json.readValue(wire,HrHandoffManifestPage.class);}catch(com.fasterxml.jackson.core.JsonProcessingException bad){throw conflict();}
    }
    private void one(String sql,Object... args){if(repo.jdbc().update(sql,args)!=1)throw conflict();}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
