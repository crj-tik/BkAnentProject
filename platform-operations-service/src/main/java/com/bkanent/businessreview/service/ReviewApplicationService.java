package com.bkanent.businessreview.service;

import com.bkanent.businessreview.domain.*;
import com.bkanent.businessreview.domain.ReviewDomain.*;
import com.bkanent.businessreview.persistence.JdbcReviewRepository.ReviewConflictException;
import com.bkanent.businessreview.persistence.JdbcReviewRepository.ReviewNotFoundException;
import com.bkanent.businessreview.persistence.ReviewRepository;
import com.bkanent.businessreview.security.ReviewAssigneePort;
import com.bkanent.businessreview.security.ScopedReviewExecutionScope;
import com.bkanent.businessreview.security.TrustedStoreScopePort;
import com.bkanent.businessreview.security.TrustedStoreScopePort.StoreScope;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.SalesReportScopeReceipt;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Supplier;

/** 正式复盘复用本域月报和原计划账；历史模拟/旧来源只读，不恢复旧跨域授权。 */
@Service
public class ReviewApplicationService {
    public static final String CREATE = "business.review.create.store";
    public static final String READ = "business.review.read.store";
    public static final String PLAN_WRITE = "business.review.plan.write.store";
    public static final String PLAN_CONFIRM = "business.review.plan.confirm.store";
    public static final String ACTION_READ_OWN = "business.review.action.read.own";
    public static final String ACTION_FEEDBACK_OWN = "business.review.action.feedback.own";
    public static final String OBSERVATION_READ = "business.review.observation.read.store";

    private final ReviewRepository repository;
    private final FormalReviewSource sources;
    private final TrustedStoreScopePort scopes;
    private final ReviewAssigneePort assignees;
    private final ObservationCalculator calculator;
    private final ObjectMapper mapper;

    @Autowired
    public ReviewApplicationService(ReviewRepository repository,FormalReviewSource sources,TrustedStoreScopePort scopes,
            ObjectProvider<ReviewAssigneePort> assignees,ObservationCalculator calculator,ObjectMapper mapper) {
        this(repository,sources,scopes,assignees.getIfAvailable(),calculator,mapper);
    }
    public ReviewApplicationService(ReviewRepository repository,FormalReviewSource sources,TrustedStoreScopePort scopes,
            ReviewAssigneePort assignees,ObservationCalculator calculator,ObjectMapper mapper) {
        this.repository=repository;this.sources=sources;this.scopes=scopes;this.assignees=assignees;
        this.calculator=calculator;this.mapper=mapper;
    }

    public record Assignees(long storeId,List<ReviewAssigneePort.Member> items) {
        public Assignees { items=List.copyOf(items); }
    }
    public Assignees assignees() {
        StoreScope scope=requireStore(null,PLAN_WRITE,true);
        return new Assignees(scope.storeId(),requireAssignees().candidates(scope,PLAN_WRITE));
    }
    public ReviewMatter create(Long requestedStoreId,String month,String reportId,long reportVersion,String requestId) {
        StoreScope scope=requireStore(requestedStoreId,CREATE,true);
        request(requestId);
        if(month==null||reportId==null||reportVersion<1)throw invalid();
        String key="create:"+scope.companyId()+":"+scope.storeOrgId()+":"+scope.actorId();
        String payload=hash(List.of("create-v1",scope.companyId(),scope.storeOrgId(),scope.storeId(),scope.actorId(),month,reportId,reportVersion));
        var previous=prior(key,requestId,payload,ReviewMatter.class);
        if(previous.isPresent()){
            ReviewMatter original=previous.get();requireMatter(original,scope);
            return replayVisible(original,scope);
        }
        return sources.withExact(scope,month,reportId,reportVersion,dataset->{
            recheck(scope,CREATE,true,Long.MAX_VALUE);
            ReviewMatter matter=new ReviewMatter(UUID.randomUUID().toString(),scope.storeId(),scope.actorId(),
                    dataset.datasetId(),DataMode.REAL,MatterStatus.OPEN,1,Instant.now(),
                    diagnose(dataset),dataset.facts(),scope.companyId(),scope.storeOrgId(),month,reportId,reportVersion,false);
            var result=repository.createWithReceipt(matter,calculator.calculate(matter.reviewId(),dataset),key,requestId,payload);
            recheck(scope,CREATE,true,Long.MAX_VALUE);return result;
        });
    }
    public ReviewMatter get(String reviewId) {
        ReviewMatter matter=matter(reviewId);
        StoreScope scope=requireStore(matter.storeId(),READ,true);
        requireMatter(matter,scope);
        return visible(matter,scope);
    }
    private ReviewMatter visible(ReviewMatter matter,StoreScope scope) {
        if(!matter.formal())return legacy(matter);
        if(matter.status()==MatterStatus.PLAN_PENDING_REVIEW)return maskedPending(matter);
        if(!sources.current(scope,matter)){
            repository.markPendingReview(matter.reviewId(),matter.version());
            var latest=matter(matter.reviewId());
            if(latest.status()==MatterStatus.PLAN_PENDING_REVIEW)return maskedPending(latest);
            if(sources.current(scope,latest))return latest; // 并发刷新已完成，不能因迟到旧读覆盖新诊断。
            repository.markPendingReview(latest.reviewId(),latest.version());return maskedPending(matter(latest.reviewId()));
        }
        return matter;
    }
    private ReviewMatter replayVisible(ReviewMatter original,StoreScope scope){
        // 只回原同键事实，不用旧回执的来源版本把已经复核的新案写回待审核。
        return sources.current(scope,original)?original:maskedPending(original);
    }
    public ReviewMatter refresh(String reviewId,long expectedMatterVersion,String reportId,long reportVersion,String requestId){
        var row=matter(reviewId);var scope=requireStore(row.storeId(),PLAN_WRITE,true);requireMatter(row,scope);requireFormal(row);
        if(!scope.operations().contains(CREATE))throw denied();
        request(requestId);if(expectedMatterVersion<1||reportId==null||reportVersion<1)throw invalid();
        String key="refresh:"+reviewId+":"+scope.actorId();
        String payload=hash(List.of("review-refresh-v1",reviewId,scope.actorId(),expectedMatterVersion,row.month(),reportId,reportVersion));
        var replay=prior(key,requestId,payload,ReviewMatter.class);
        if(replay.isPresent())return replayVisible(replay.get(),scope);
        if(row.version()!=expectedMatterVersion)throw new ReviewConflictException("REVIEW_VERSION_CONFLICT");
        if(row.reportId().equals(reportId))throw new ReviewConflictException("REVIEW_SOURCE_UNCHANGED");
        return sources.withExact(scope,row.month(),reportId,reportVersion,dataset->{
            recheck(scope,PLAN_WRITE,true,Long.MAX_VALUE);recheck(scope,CREATE,true,Long.MAX_VALUE);
            var replacement=new ReviewMatter(row.reviewId(),row.storeId(),row.actorId(),dataset.datasetId(),DataMode.REAL,MatterStatus.OPEN,
                    expectedMatterVersion+1,row.createdAt(),diagnose(dataset),dataset.facts(),row.companyId(),row.storeOrgId(),
                    row.month(),reportId,reportVersion,false);
            var result=repository.refreshWithReceipt(replacement,calculator.calculate(reviewId,dataset),expectedMatterVersion,key,requestId,payload);
            recheck(scope,PLAN_WRITE,true,Long.MAX_VALUE);recheck(scope,CREATE,true,Long.MAX_VALUE);
            return result;
        });
    }
    public List<DiagnosisHistory> diagnoses(String reviewId){
        var row=matter(reviewId);var scope=requireStore(row.storeId(),READ,true);requireMatter(row,scope);requireFormal(row);
        // 仅本店正式历史月报产生的诊断可被读回，旧模拟/已退役来源及原始资料从不附到此入口。
        return repository.diagnosisHistory(reviewId).stream()
                .filter(d->!d.evidence().isEmpty()&&d.evidence().stream().allMatch(f->f.kind()==FactKind.SALES_REPORT)).toList();
    }
    public record DiagnosisVersion(String reviewId,long matterVersion,int diagnosisRevision) {}
    public DiagnosisVersion diagnosisVersion(String reviewId) {
        ReviewMatter result=get(reviewId);
        requireFormal(result);
        if(result.status()==MatterStatus.PLAN_PENDING_REVIEW)throw new ReviewConflictException("REVIEW_REQUIRES_REFRESH");
        int rev=repository.latestDiagnosisRevision(reviewId);
        if(rev<1)throw new ReviewConflictException("DIAGNOSIS_REVISION_UNAVAILABLE");
        return new DiagnosisVersion(reviewId,result.version(),rev);
    }
    public CursorPage<ReviewMatter> list(Long requestedStoreId,String cursor,int limit) {
        checkLimit(limit);
        StoreScope scope=requireStore(requestedStoreId,READ,true);
        int offset=decodeCursor(cursor,scope,"reviews");
        // 同一实际门店历史可保留元数据；新记录须严格同公司/组织门店。
        var stored=repository.listMatters(scope.storeId(),limit+1,offset);
        var result=new ArrayList<ReviewMatter>();
        for(var row:stored.subList(0,Math.min(limit,stored.size()))){
            if(row.formal()&&(!Objects.equals(row.companyId(),scope.companyId())||!Objects.equals(row.storeOrgId(),scope.storeOrgId())))continue;
            result.add(visible(row,scope));
        }
        return new CursorPage<>(result,stored.size()>limit?encodeCursor(offset+limit,scope,"reviews"):null);
    }
    public List<ReviewPlan> listPlans(String reviewId) {
        var row=matter(reviewId);var scope=requireStore(row.storeId(),READ,true);requireMatter(row,scope);
        var view=visible(row,scope);
        return repository.listPlans(reviewId).stream().map(plan->{
            if(!row.formal()||plan.legacyHistoryOnly())return new ReviewPlan(plan.reviewId(),plan.version(),plan.diagnosisRevision(),
                    plan.actions(),List.of(),plan.parameterHash(),plan.status(),plan.createdAt(),plan.createdByActorId(),true);
            if("STALE".equals(plan.status())||view.status()==MatterStatus.PLAN_PENDING_REVIEW&&"PENDING".equals(plan.status()))
                return new ReviewPlan(plan.reviewId(),plan.version(),plan.diagnosisRevision(),List.of(),List.of(),plan.parameterHash(),"STALE",plan.createdAt(),plan.createdByActorId(),false);
            return plan;
        }).toList();
    }
    public List<ReviewAction> listActions(String reviewId) {
        var row=matter(reviewId);var scope=requireStore(row.storeId(),READ,true);requireMatter(row,scope);
        visible(row,scope);
        return repository.listActions(reviewId).stream().map(action->row.formal()?gate(action,scope):historicalAction(action)).toList();
    }
    public CursorPage<ReviewAction> ownActions(String cursor,int limit) {
        checkLimit(limit);
        var scope=requireStore(null,ACTION_READ_OWN,false);
        int offset=decodeCursor(cursor,scope,"own-actions");
        var items=repository.listOwnActions(scope.companyId(),scope.storeOrgId(),scope.storeId(),scope.actorId(),limit+1,offset);
        return new CursorPage<>(items.subList(0,Math.min(limit,items.size())).stream().map(a->gate(a,scope)).toList(),
                items.size()>limit?encodeCursor(offset+limit,scope,"own-actions"):null);
    }
    public ReviewPlan writePlan(String reviewId,long expectedMatterVersion,int expectedDiagnosisRevision,String requestId,List<PlanAction> actions) {
        var row=matter(reviewId);var scope=requireStore(row.storeId(),PLAN_WRITE,true);requireMatter(row,scope);requireFormal(row);
        request(requestId);
        List<PlanAction> normalized=normalize(actions,false);
        if(expectedMatterVersion<1||expectedDiagnosisRevision<1)throw invalid();
        String key="plan:"+reviewId+":"+scope.actorId();
        String payload=hash(List.of("plan-v1",reviewId,scope.actorId(),expectedMatterVersion,expectedDiagnosisRevision,normalized));
        var previous=prior(key,requestId,payload,ReviewPlan.class);
        if(previous.isPresent())return previous.get();
        normalize(normalized,true);
        requireOpenVersion(row,expectedMatterVersion,expectedDiagnosisRevision);
        // 负责人名单是独立Auth当前事实，远程核验先于平台本地事务；提交处检查同短票未过期。
        long deadline=currentPlanMembers(scope,PLAN_WRITE,owners(normalized));
        return refreshOrPending(row,()->sources.withCurrent(scope,row,dataset->{
            var original=prior(key,requestId,payload,ReviewPlan.class); if(original.isPresent())return original.get();
            requireOpenVersion(matter(reviewId),expectedMatterVersion,expectedDiagnosisRevision);
            recheck(scope,PLAN_WRITE,true,deadline);
            int version=repository.findLatestPlan(reviewId).map(p->p.version()+1).orElse(1);
            List<String> revisions=dataset.facts().stream().map(f->sourceKey(f.source())).sorted().toList();
            String planHash=hash(List.of("review-plan-v2",reviewId,version,expectedMatterVersion,expectedDiagnosisRevision,
                    scope.actorId(),normalized,revisions));
            var plan=new ReviewPlan(reviewId,version,expectedDiagnosisRevision,normalized,revisions,planHash,"PENDING",Instant.now(),scope.actorId(),false);
            var result=repository.appendPlanWithReceipt(plan,expectedMatterVersion,key,requestId,payload);
            recheck(scope,PLAN_WRITE,true,deadline);return result;
        }));
    }
    public ConfirmationReceipt confirm(String reviewId,int version,String requestId,String parameterHash) {
        var row=matter(reviewId);var scope=requireStore(row.storeId(),PLAN_CONFIRM,true);requireMatter(row,scope);requireFormal(row);
        request(requestId);if(version<1||parameterHash==null||!parameterHash.matches("[a-f0-9]{64}"))throw invalid();
        var plan=repository.findPlan(reviewId,version).orElseThrow(ReviewNotFoundException::new);
        // 只对受限对话委托额外要求同一真人确认本人已准备的确切计划；原工作台规则不变。
        if(ScopedReviewExecutionScope.active())ScopedReviewExecutionScope.requirePlanOwner(reviewId,plan.createdByActorId());

        if(!parameterHash.equals(plan.parameterHash()))throw new ReviewConflictException("PLAN_PARAMETER_HASH_MISMATCH");
        var replay=prior("confirm:"+reviewId,requestId,parameterHash,ConfirmationReceipt.class);
        if(replay.isPresent()){
            if(!Objects.equals(replay.get().confirmedByActorId(),scope.actorId()))throw denied();
            return replay.get();
        }
        if(plan.legacyHistoryOnly()||!"PENDING".equals(plan.status())||row.status()==MatterStatus.PLAN_PENDING_REVIEW)
            throw new ReviewConflictException("PLAN_NOT_CONFIRMABLE");
        if(version!=repository.findLatestPlan(reviewId).map(ReviewPlan::version).orElse(-1))
            throw new ReviewConflictException("PLAN_VERSION_NOT_CURRENT");
        // 确认锁定已保存的逐项期限，不在确认时擅自改写或另设迟到审批规则。
        normalize(plan.actions(),false);
        long deadline=currentPlanMembers(scope,PLAN_CONFIRM,owners(plan.actions()));
        return refreshOrPending(row,()->sources.withCurrent(scope,row,dataset->{
            recheck(scope,PLAN_CONFIRM,true,deadline);
            var original=prior("confirm:"+reviewId,requestId,parameterHash,ConfirmationReceipt.class);
            if(original.isPresent()){
                if(!Objects.equals(original.get().confirmedByActorId(),scope.actorId()))throw denied();
                return original.get();
            }
            if(!plan.sourceRevisions().equals(dataset.facts().stream().map(f->sourceKey(f.source())).sorted().toList()))
                throw new ReviewDependencyException("SOURCE_VERSION_CONFLICT","Plan source changed");
            var receipt=repository.confirm(plan,requestId,parameterHash,scope.actorId());
            recheck(scope,PLAN_CONFIRM,true,deadline);return receipt;
        }));
    }
    @org.springframework.transaction.annotation.Transactional
    public ReviewAction feedback(String reviewId,String actionId,ActionStatus status,EvidenceLevel evidenceLevel,String note,
            long expectedActionVersion,String requestId) {
        var row=matter(reviewId);var scope=requireStore(row.storeId(),ACTION_FEEDBACK_OWN,false);
        if(!scope.operations().contains(ACTION_READ_OWN))throw denied();
        requireMatter(row,scope);requireFormal(row);
        var action=repository.findAction(actionId).orElseThrow(ReviewNotFoundException::new);
        if(!action.reviewId().equals(reviewId))throw new ReviewNotFoundException();
        if(action.ownerActorId()==null||action.ownerActorId()!=scope.actorId()||action.legacyHistoryOnly())throw denied();
        if(evidenceLevel!=EvidenceLevel.USER_REPORTED)throw new ReviewConflictException("SOURCE_RECEIPT_REQUIRED");
        request(requestId);if(status==null||expectedActionVersion<1||note!=null&&note.length()>2000)throw invalid();
        String payload=hash(List.of("action-feedback-v1",reviewId,actionId,expectedActionVersion,status.name(),
                EvidenceLevel.USER_REPORTED.name(),note==null?"":note,scope.actorId()));
        recheck(scope,ACTION_FEEDBACK_OWN,false,Long.MAX_VALUE);
        var receipt=repository.recordUserFeedback(reviewId,actionId,status,note,scope.actorId(),expectedActionVersion,requestId,payload);
        recheck(scope,ACTION_FEEDBACK_OWN,false,Long.MAX_VALUE);return receipt;
    }
    public ReviewObservation observe(String reviewId) {
        var row=matter(reviewId);var scope=requireStore(row.storeId(),OBSERVATION_READ,true);requireMatter(row,scope);requireFormal(row);
        if(row.status()==MatterStatus.PLAN_PENDING_REVIEW)throw new ReviewConflictException("REVIEW_REQUIRES_REFRESH");
        return refreshOrPending(row,()->sources.withCurrent(scope,row,dataset->{
            recheck(scope,OBSERVATION_READ,true,Long.MAX_VALUE);
            var observation=repository.saveObservation(calculator.calculate(reviewId,dataset));
            recheck(scope,OBSERVATION_READ,true,Long.MAX_VALUE);return observation;
        }));
    }

    private StoreScope requireStore(Long storeId,String operation,boolean reportRead){
        var scope=scopes.requireStore(storeId,operation);
        if(scope==null||scope.companyId()==null||scope.storeOrgId()==null||scope.companyId()<=0||scope.storeOrgId()<=0
                ||scope.storeId()<=0||scope.actorId()<=0||!scope.operations().contains(operation)
                ||(storeId!=null&&storeId!=scope.storeId())||(reportRead&&!scope.operations().contains(SalesReportScopeReceipt.STORE)))throw denied();
        return scope;
    }
    private void recheck(StoreScope original,String operation,boolean reportRead,long deadline){
        // 入口签名及独立名单短票每次提交均仍须有效，不缓存或续用过期身份。
        var current=requireStore(original.storeId(),operation,reportRead);
        if(!Objects.equals(original.companyId(),current.companyId())||!Objects.equals(original.storeOrgId(),current.storeOrgId())
                ||original.actorId()!=current.actorId()||original.permissionRevision()!=current.permissionRevision())throw denied();
        if(Instant.now().getEpochSecond()>=deadline)throw new AuthzException(AuthzErrorCode.EXPIRED);
    }
    private void requireMatter(ReviewMatter row,StoreScope scope){
        if(row.storeId()!=scope.storeId()||row.companyId()!=null&&!row.companyId().equals(scope.companyId())
                ||row.storeOrgId()!=null&&!row.storeOrgId().equals(scope.storeOrgId()))throw denied();
    }
    private ReviewMatter matter(String id){return repository.findMatter(id).orElseThrow(ReviewNotFoundException::new);}
    private static void requireFormal(ReviewMatter row){if(!row.formal())throw new ReviewConflictException("LEGACY_REVIEW_HISTORY_ONLY");}
    private void requireOpenVersion(ReviewMatter row,long expected,int diagnosis){
        if(row.status()==MatterStatus.PLAN_PENDING_REVIEW)throw new ReviewConflictException("REVIEW_REQUIRES_REFRESH");
        if(row.version()!=expected)throw new ReviewConflictException("REVIEW_VERSION_CONFLICT");
        if(repository.latestDiagnosisRevision(row.reviewId())!=diagnosis)throw new ReviewConflictException("DIAGNOSIS_REVISION_CONFLICT");
    }
    private long currentPlanMembers(StoreScope scope,String operation,Set<Long> members){
        if(ScopedReviewExecutionScope.active())return ScopedReviewExecutionScope.members(scope,operation,members);
        return requireAssignees().requireMembersUntil(scope,operation,members);
    }
    private ReviewAssigneePort requireAssignees(){
        if(assignees==null)throw new ReviewDependencyException("REVIEW_ASSIGNEE_UNAVAILABLE","Current role-assignee directory unavailable");
        return assignees;
    }
    private <T> T refreshOrPending(ReviewMatter matter,Supplier<T> call){
        try{return call.get();}
        catch(ReviewDependencyException e){if("SOURCE_VERSION_CONFLICT".equals(e.code()))repository.markPendingReview(matter.reviewId(),matter.version());throw e;}
    }
    private static Set<Long> owners(List<PlanAction> actions){
        var set=new TreeSet<Long>();for(var item:actions)set.add(item.ownerActorId());return set;
    }
    private static List<PlanAction> normalize(List<PlanAction> actions,boolean checkDeadline){
        if(actions==null||actions.isEmpty()||actions.size()>12)throw new ReviewConflictException("PLAN_ACTIONS_REQUIRED");
        var normalized=new ArrayList<PlanAction>();var unique=new HashSet<PlanAction>();
        Instant now=Instant.now(),last=now.plus(90,ChronoUnit.DAYS);
        for(var action:actions){
            if(action==null||action.description()==null||action.description().strip().isBlank()
                    ||action.description().strip().length()>500||action.ownerActorId()==null||action.ownerActorId()<=0)throw invalid();
            if(action.dueAt()==null||(checkDeadline&&(!action.dueAt().isAfter(now)||action.dueAt().isAfter(last))))
                throw new ReviewConflictException("INVALID_PLAN_DEADLINE");
            var item=new PlanAction(action.description().strip(),action.ownerActorId(),action.dueAt().truncatedTo(ChronoUnit.MILLIS));
            if(!unique.add(item))throw new ReviewConflictException("DUPLICATE_PLAN_ACTION");
            normalized.add(item);
        }
        return List.copyOf(normalized);
    }
    private static ReviewAction gate(ReviewAction action,StoreScope scope){
        boolean can=scope.operations().contains(ACTION_FEEDBACK_OWN)&&scope.operations().contains(ACTION_READ_OWN)&&!action.legacyHistoryOnly()
                &&Objects.equals(action.ownerActorId(),scope.actorId())&&(action.status()==ActionStatus.CONFIRMED||action.status()==ActionStatus.IN_PROGRESS);
        return action.withGate(can);
    }
    private static ReviewAction historicalAction(ReviewAction a){
        return new ReviewAction(a.actionId(),a.reviewId(),a.planVersion(),a.version(),a.description(),a.status(),a.evidenceLevel(),
                a.actorId(),a.updatedAt(),a.sourceReceiptId(),a.feedbackNote(),a.ownerActorId(),a.dueAt(),false,true);
    }
    private static ReviewDiagnosis diagnose(ReviewDataset dataset){
        var facts=dataset.facts().stream().map(ReviewFact::summary).toList();var gaps=new ArrayList<String>();var actions=new ArrayList<String>();
        gaps.add("本版依据已发布正式月报汇总，不是逐笔交易、实际带看或直接访谈取证。");
        gaps.add("直接受权访谈、自动分析及业务Agent建议交付尚待独立跨域授权联验；不以访谈次数增加成交。");
        if(dataset.facts().stream().anyMatch(f->f.attributes().containsValue("UNKNOWN"))){
            gaps.add("至少一项正式指标缺少确切证据，未知不当成零。");actions.add("逐项核对月报缺失的业务依据，并记录可核实来源。");
        }
        actions.add("核对本店该月已确认业务事实与月报来源版本，明确下一步责任人。");
        return new ReviewDiagnosis(facts,List.of(),gaps,actions);
    }
    private static ReviewMatter legacy(ReviewMatter row){
        return new ReviewMatter(row.reviewId(),row.storeId(),row.actorId(),row.datasetId(),row.dataMode(),row.status(),row.version(),
                row.createdAt(),new ReviewDiagnosis(List.of(),List.of(),List.of("旧来源复盘历史，只读保留；不是正式月报或直接访谈依据。"),List.of()),
                List.of(),row.companyId(),row.storeOrgId(),null,null,null,true);
    }
    private static ReviewMatter maskedPending(ReviewMatter row){
        return new ReviewMatter(row.reviewId(),row.storeId(),row.actorId(),row.datasetId(),row.dataMode(),MatterStatus.PLAN_PENDING_REVIEW,
            row.version(),row.createdAt(),new ReviewDiagnosis(List.of(),List.of(),List.of("来源版本已变化或撤回，原始建议正文待重新复核。"),List.of()),
            List.of(),row.companyId(),row.storeOrgId(),row.month(),row.reportId(),row.reportVersion(),row.legacyHistoryOnly());
    }
    private static String sourceKey(SourceReference source){
        return source.sourceSystem()+":"+source.sourceId()+"@"+source.revision()+":"+source.sourceStatus()+":"+source.contentHash();
    }
    private <T> Optional<T> prior(String key,String request,String payload,Class<T> type){
        return repository.priorReceipt(key,request,payload).map(value->{try{return mapper.readValue(value,type);}
            catch(Exception e){throw new IllegalStateException("Invalid stored review receipt",e);}});
    }
    private String hash(Object value){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(value)));}
        catch(Exception e){throw new IllegalStateException("Could not hash review operation",e);}
    }
    private static void request(String id){if(id==null||!id.matches("[A-Za-z0-9._:-]{1,128}"))throw invalid();}
    private static void checkLimit(int limit){if(limit<1||limit>100)throw invalid();}
    private static ReviewConflictException invalid(){return new ReviewConflictException("INVALID_ARGUMENT");}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static String binding(StoreScope s,String kind){return kind+":"+s.companyId()+":"+s.storeOrgId()+":"+s.storeId()+":"+s.actorId()+":";}
    private static String encodeCursor(int offset,StoreScope s,String kind){
        return Base64.getUrlEncoder().withoutPadding().encodeToString((binding(s,kind)+offset).getBytes(StandardCharsets.UTF_8));
    }
    private static int decodeCursor(String cursor,StoreScope s,String kind){
        if(cursor==null||cursor.isBlank())return 0;
        try{String decoded=new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8),prefix=binding(s,kind);
            if(!decoded.startsWith(prefix))throw new IllegalArgumentException();int offset=Integer.parseInt(decoded.substring(prefix.length()));
            if(offset<0||offset>100_000)throw new IllegalArgumentException();return offset;
        }catch(RuntimeException e){throw new ReviewConflictException("INVALID_CURSOR");}
    }
    public record CursorPage<T>(List<T> items,String nextCursor){public CursorPage{items=List.copyOf(items);}}
}
