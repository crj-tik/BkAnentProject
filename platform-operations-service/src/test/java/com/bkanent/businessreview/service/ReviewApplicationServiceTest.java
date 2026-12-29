package com.bkanent.businessreview.service;

import com.bkanent.business.sales.SalesReportModel.*;
import com.bkanent.business.sales.SalesReportModel;
import com.bkanent.business.sales.SalesReportRepository;
import com.bkanent.businessreview.domain.*;
import com.bkanent.businessreview.domain.ReviewDomain.*;
import com.bkanent.businessreview.persistence.JdbcReviewRepository;
import com.bkanent.businessreview.persistence.JdbcReviewRepositoryTest;
import com.bkanent.businessreview.security.ReviewAssigneePort;
import com.bkanent.businessreview.security.TrustedStoreScopePort;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.SalesReportScopeReceipt;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.*;
import java.util.*;
import java.nio.file.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;
import static com.bkanent.businessreview.service.ReviewApplicationService.*;

class ReviewApplicationServiceTest {
    JdbcTemplate jdbc; DataSourceTransactionManager tx; SalesReportRepository reports; JdbcReviewRepository repository;
    ReviewApplicationService service; ObjectMapper mapper;
    AtomicReference<TrustedStoreScopePort.StoreScope> actor=new AtomicReference<>();
    Set<Long> eligible=new HashSet<>(Set.of(17L,18L,19L));long deadline;
    final String month="2026-11";
    final Key key=key(11,23,4);
    final Set<String> management=Set.of(CREATE,READ,PLAN_WRITE,PLAN_CONFIRM,OBSERVATION_READ,ACTION_READ_OWN,ACTION_FEEDBACK_OWN,SalesReportScopeReceipt.STORE);
    final Set<String> owner=Set.of(ACTION_READ_OWN,ACTION_FEEDBACK_OWN);
    @BeforeEach void setup()throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:review33-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        jdbc=new JdbcTemplate(ds);tx=new DataSourceTransactionManager(ds);mapper=new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        JdbcReviewRepositoryTest.createTables(jdbc);
        String ddl=Files.readString(Path.of("..","sql","migrations","20261228_platform_sales_report_versions.sql"))
                .replaceAll("(?i) CHARACTER SET ascii COLLATE ascii_bin","").replaceAll("(?i) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","");
        for(String sql:ddl.split(";"))if(!sql.isBlank())jdbc.execute(sql);
        reports=new SalesReportRepository(jdbc,mapper,tx);repository=new JdbcReviewRepository(jdbc,mapper);
        deadline=Instant.now().plusSeconds(120).getEpochSecond(); use(17,23,11,4,management);
        ReviewAssigneePort roster=new ReviewAssigneePort(){
            public List<Member> candidates(TrustedStoreScopePort.StoreScope s,String operation) {
                return eligible.stream().sorted().map(id->new Member(id,"合成负责员工"+id)).toList();
            }
            public long requireMembersUntil(TrustedStoreScopePort.StoreScope s,String operation,Set<Long> ids) {
                if(!eligible.containsAll(ids))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                return deadline;
            }
        };
        service=new ReviewApplicationService(repository,new FormalReviewSource(reports),(store,operation)->{
            var s=actor.get();if(store!=null&&store!=s.storeId()||!s.operations().contains(operation))throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            return s;
        },roster,new ObservationCalculator(),mapper);
    }
    static Key key(long org,long store,long company){
        String raw=String.join("|","sales-report-v1","2026-11","STORE",Long.toString(company),Long.toString(org),Long.toString(org),Long.toString(store));
        return new Key(SalesReportModel.hash(raw),"2026-11","STORE",company,org,org,store);
    }
    void use(long id,long store,long org,long co,Set<String> perms){actor.set(new TrustedStoreScopePort.StoreScope(id,store,perms,3,co,org));}
    Snapshot publish(Key key,String watermark,Long count){
        var values=new Calculated(new Metrics(count,count==null?null:"3000000.00",1L,"123.45","123.45","0.00","123.45"),null,null,
                count==null?List.of("SOURCE_UNKNOWN"):List.of(),List.of());
        return reports.lock(key,()->reports.publish(key,null,watermark.repeat(64),Instant.now(),values));
    }
    ReviewMatter create(Snapshot s,String key){return service.create(null,month,s.reportId(),s.version(),key);}
    List<PlanAction> plan(){
        Instant now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        return List.of(new PlanAction("核对正式签约来源",18L,now.plusSeconds(3600)),new PlanAction("核对业务缺失证据",19L,now.plusSeconds(7200)));
    }
    @Test void actualFormalReportPlanAndIndependentOwnerFeedbackDoNotChangeMetrics(){
        var snapshot=publish(key,"a",1L);var matter=create(snapshot,"create-1");
        assertThat(matter.formal()).isTrue();assertThat(matter.evidence()).hasSize(1);
        assertThat(matter.evidence().get(0).source().contentHash()).isEqualTo(snapshot.factWatermark());
        assertThat(matter.evidence().get(0).attributes()).containsEntry("directInterviewSource","NOT_CONNECTED").containsEntry("signedCount","1");
        assertThat(create(snapshot,"create-1").reviewId()).isEqualTo(matter.reviewId());
        assertThat(service.assignees().items()).hasSize(3);
        assertThat(service.diagnosisVersion(matter.reviewId()).diagnosisRevision()).isEqualTo(1);
        var actions=plan();var p=service.writePlan(matter.reviewId(),1,1,"save-1",actions);
        assertThat(service.writePlan(matter.reviewId(),1,1,"save-1",actions)).isEqualTo(p);
        assertThat(p.actions()).containsExactlyElementsOf(actions);
        var receipt=service.confirm(matter.reviewId(),p.version(),"confirm-1",p.parameterHash());
        assertThat(receipt.confirmedByActorId()).isEqualTo(17L);
        assertThat(receipt.actions()).extracting(ReviewAction::ownerActorId).containsExactly(18L,19L);
        assertThat(service.confirm(matter.reviewId(),p.version(),"confirm-1",p.parameterHash())).isEqualTo(receipt);
        assertThat(service.listActions(matter.reviewId())).allMatch(a->!a.canFeedback());
        var first=receipt.actions().get(0);var second=receipt.actions().get(1);
        assertThatThrownBy(()->service.feedback(matter.reviewId(),first.actionId(),ActionStatus.DONE,EvidenceLevel.USER_REPORTED,"代办",1,"manager-1")).isInstanceOf(AuthzException.class);
        use(18,23,11,4,owner);
        assertThat(service.ownActions(null,10).items()).hasSize(1).allMatch(ReviewAction::canFeedback);
        assertThatThrownBy(()->service.get(matter.reviewId())).isInstanceOf(AuthzException.class);
        assertThatThrownBy(()->service.feedback(matter.reviewId(),second.actionId(),ActionStatus.DONE,EvidenceLevel.USER_REPORTED,"越权",1,"owner-cross")).isInstanceOf(AuthzException.class);
        assertThatThrownBy(()->service.feedback(matter.reviewId(),first.actionId(),ActionStatus.DONE,EvidenceLevel.SOURCE_CONFIRMED,"伪源",1,"wrong-source")).isInstanceOf(JdbcReviewRepository.ReviewConflictException.class).hasMessage("SOURCE_RECEIPT_REQUIRED");
        var done=service.feedback(matter.reviewId(),first.actionId(),ActionStatus.DONE,EvidenceLevel.USER_REPORTED,"本人反馈",1,"owner-1");
        assertThat(done.version()).isEqualTo(2);assertThat(done.ownerActorId()).isEqualTo(18L);assertThat(done.actorId()).isEqualTo(18L);
        assertThat(service.feedback(matter.reviewId(),first.actionId(),ActionStatus.DONE,EvidenceLevel.USER_REPORTED,"本人反馈",1,"owner-1")).isEqualTo(done);
        assertThat(service.ownActions(null,10).items()).allMatch(a->!a.canFeedback());
        use(18,24,12,4,owner);assertThat(service.ownActions(null,10).items()).isEmpty();
        assertThatThrownBy(()->service.feedback(matter.reviewId(),first.actionId(),ActionStatus.DONE,EvidenceLevel.USER_REPORTED,"本人反馈",1,"owner-1")).isInstanceOf(AuthzException.class);
        use(17,23,11,4,management);
        assertThat(service.observe(matter.reviewId()).efficiency().reason()).isEqualTo("DIRECT_VIEWING_SOURCE_NOT_CONNECTED");
        assertThat(reports.latest(key).snapshot()).isEqualTo(snapshot);assertThat(repository.listActions(matter.reviewId())).hasSize(2);
    }
    @Test void reportsNeedActualStoreRoleUnknownAndExactVersionsWithoutHistoricalSourceFabrication(){
        var foreign=publish(key(12,24,4),"b",1L);var own=publish(key,"a",null);
        assertThatThrownBy(()->create(foreign,"wrong-store")).isInstanceOf(ReviewDependencyException.class).hasMessage("Published report version changed");
        use(17,23,11,4,Set.of(CREATE,READ));assertThatThrownBy(()->create(own,"no-report-right")).isInstanceOf(AuthzException.class);
        use(17,23,11,4,management);
        var review=create(own,"known-unknown");assertThat(review.evidence().get(0).attributes()).containsEntry("signedCount","UNKNOWN");
        assertThat(review.diagnosis().evidenceGaps()).anyMatch(x->x.contains("未知不当成零"));
        var p=service.writePlan(review.reviewId(),1,1,"s-1",plan());
        var latest=publish(key,"c",2L);
        assertThatThrownBy(()->service.confirm(review.reviewId(),1,"confirm-stale",p.parameterHash())).isInstanceOf(ReviewDependencyException.class);
        assertThat(service.get(review.reviewId()).status()).isEqualTo(MatterStatus.PLAN_PENDING_REVIEW);
        assertThat(service.get(review.reviewId()).evidence()).isEmpty();
        assertThat(service.listPlans(review.reviewId()).get(0).status()).isEqualTo("STALE");
        assertThat(service.listActions(review.reviewId())).isEmpty();
        assertThat(reports.version(key,1)).isEqualTo(own);
        var pending=service.get(review.reviewId());
        var refreshed=service.refresh(review.reviewId(),pending.version(),latest.reportId(),latest.version(),"refresh");
        assertThat(refreshed.reviewId()).isEqualTo(review.reviewId());assertThat(refreshed.reportVersion()).isEqualTo(2L);
        assertThat(service.refresh(review.reviewId(),pending.version(),latest.reportId(),latest.version(),"refresh")).isEqualTo(refreshed);
        assertThat(service.diagnosisVersion(review.reviewId()).diagnosisRevision()).isEqualTo(2);
        assertThat(service.diagnoses(review.reviewId())).extracting(DiagnosisHistory::revision).containsExactly(2,1);
        assertThat(service.diagnoses(review.reviewId()).get(1).evidence().get(0).source().sourceId()).isEqualTo(own.reportId());
        assertThat(create(own,"known-unknown").status()).isEqualTo(MatterStatus.PLAN_PENDING_REVIEW);
        assertThat(service.get(review.reviewId()).status()).isEqualTo(MatterStatus.OPEN); // 原创建回执不覆盖已复核案
        var corrected=service.writePlan(review.reviewId(),refreshed.version(),2,"revised",plan());
        assertThat(corrected.version()).isEqualTo(2);assertThat(service.confirm(review.reviewId(),2,"approved-new",corrected.parameterHash()).actions()).hasSize(2);
        assertThatThrownBy(()->create(own,"stale-create")).isInstanceOf(ReviewDependencyException.class);
    }
    @Test void ownerMustBeEligibleAtSaveAndConfirmAndShortReceiptMustStillBeValid(){
        var m=create(publish(key,"a",1L),"create");
        var items=plan();eligible.remove(19L);
        assertThatThrownBy(()->service.writePlan(m.reviewId(),1,1,"wrong-owner",items)).isInstanceOf(AuthzException.class);
        assertThat(repository.listPlans(m.reviewId())).isEmpty();eligible.add(19L);
        deadline=Instant.now().minusSeconds(1).getEpochSecond();
        assertThatThrownBy(()->service.writePlan(m.reviewId(),1,1,"expired",items)).isInstanceOf(AuthzException.class);
        assertThat(repository.listPlans(m.reviewId())).isEmpty();deadline=Instant.now().plusSeconds(60).getEpochSecond();
        var plan=service.writePlan(m.reviewId(),1,1,"save",items);
        eligible.remove(18L);
        assertThatThrownBy(()->service.confirm(m.reviewId(),1,"stale-member",plan.parameterHash())).isInstanceOf(AuthzException.class);
        assertThat(repository.listActions(m.reviewId())).isEmpty();
        eligible.add(18L);
        var revised=service.writePlan(m.reviewId(),2,1,"replace",List.of(items.get(1)));
        assertThatThrownBy(()->service.confirm(m.reviewId(),1,"old-plan",plan.parameterHash())).hasMessage("PLAN_VERSION_NOT_CURRENT");
        assertThat(service.confirm(m.reviewId(),2,"new-plan",revised.parameterHash()).actions()).hasSize(1);
    }
    @Test void legacyReviewIsReadOnlyAndOwnCursorCannotCrossCurrentActorOrStore(){
        ReviewMatter old=new ReviewMatter("legacy",23,17,"fixture",DataMode.SIMULATED,MatterStatus.OPEN,1,Instant.now(),
                new ReviewDiagnosis(List.of("旧资料"),List.of(),List.of(),List.of()),List.of());
        new TransactionTemplate(tx).executeWithoutResult(t->repository.create(old,new ObservationCalculator().calculate("legacy",
                new FixtureReviewDatasetAdapter().read("store-review-demo-v1",23,CREATE))));
        assertThat(service.get("legacy").legacyHistoryOnly()).isTrue();assertThat(service.get("legacy").evidence()).isEmpty();
        assertThatThrownBy(()->service.writePlan("legacy",1,1,"no-new",plan())).hasMessage("LEGACY_REVIEW_HISTORY_ONLY");
        var m=create(publish(key,"a",1L),"new");var p=service.writePlan(m.reviewId(),1,1,"plan",plan());
        service.confirm(m.reviewId(),p.version(),"confirm",p.parameterHash());
        var page=service.list(null,null,1);assertThat(page.nextCursor()).isNotBlank();
        use(99,23,11,4,management);
        assertThatThrownBy(()->service.list(null,page.nextCursor(),1)).hasMessage("INVALID_CURSOR");
    }
    @Test void oldGrossRuleReviewHistoryReadableButCurrentNeedsAuthorizedNetRuleReport()throws Exception{
        var base=publish(key,"a",1L);
        // 模拟系统升级前已经真实持久的旧金额口径，不调用当前源为旧数据补出净额。
        var legacyJson=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.valueToTree(base);
        legacyJson.put("ruleVersion",1);
        ((com.fasterxml.jackson.databind.node.ObjectNode)legacyJson.get("metrics"))
                .remove(List.of("grossConfirmedCommissionYuan","confirmedRefundYuan","netConfirmedCommissionYuan"));
        String raw=mapper.writeValueAsString(legacyJson);
        jdbc.update("UPDATE business_sales_report_version SET rule_version=1,report_json=? WHERE scope_key=? AND version_no=1",raw,key.value());
        var old=reports.version(key,1);assertThat(old.ruleVersion()).isEqualTo(1);assertThat(old.metrics().confirmedCommissionYuan()).isEqualTo("123.45");
        assertThat(old.metrics().netConfirmedCommissionYuan()).isNull();
        String datasetId="sales-report-v1:"+month+":"+old.reportId()+":1";
        var oldFact=new ReviewFact(FactKind.SALES_REPORT,new SourceReference("platform-sales-report",old.reportId(),"1",old.calculatedAt(),
                null,DataMode.REAL,datasetId,"CURRENT",old.factWatermark()),"旧规则已确认佣金 123.45 元",null,false,
                Map.of("ruleVersion","1","confirmedCommissionYuan","123.45"));
        var dataset=new ReviewDataset(datasetId,DataMode.REAL,old.calculatedAt(),Instant.parse("2026-10-31T16:00:00Z"),
                Instant.parse("2026-11-30T16:00:00Z"),ZoneId.of("Asia/Shanghai"),List.of(oldFact));
        var oldMatter=new ReviewMatter(UUID.randomUUID().toString(),23,17,datasetId,DataMode.REAL,MatterStatus.OPEN,1,Instant.now(),
                new ReviewDiagnosis(List.of(oldFact.summary()),List.of(),List.of(),List.of()),List.of(oldFact),4L,11L,month,old.reportId(),1L,false);
        new TransactionTemplate(tx).executeWithoutResult(st->repository.create(oldMatter,new ObservationCalculator().calculate(oldMatter.reviewId(),dataset)));
        var source=new FormalReviewSource(reports);
        assertThatThrownBy(()->source.latest(actor.get(),month)).isInstanceOf(ReviewDependencyException.class).hasMessage("Current report rule requires authorized refresh");
        assertThatThrownBy(()->create(old,"old-rule-new-work")).isInstanceOf(ReviewDependencyException.class);
        var pending=service.get(oldMatter.reviewId());assertThat(pending.status()).isEqualTo(MatterStatus.PLAN_PENDING_REVIEW);
        assertThat(pending.evidence()).isEmpty();assertThat(service.diagnoses(oldMatter.reviewId())).hasSize(1);
        assertThat(service.diagnoses(oldMatter.reviewId()).get(0).evidence()).containsExactly(oldFact);
        var nextValues=new Calculated(new Metrics(1L,"3000000.00",1L,"100.00","123.45","23.45","100.00"),null,null,List.of(),List.of());
        var latest=reports.lock(key,()->reports.publish(key,null,"c".repeat(64),Instant.now(),nextValues));
        assertThat(latest.ruleVersion()).isEqualTo(2);
        var revisited=service.refresh(oldMatter.reviewId(),pending.version(),latest.reportId(),latest.version(),"net-rule-refresh");
        assertThat(revisited.evidence().get(0).attributes()).containsEntry("ruleVersion","2")
                .containsEntry("grossConfirmedCommissionYuan","123.45").containsEntry("confirmedRefundYuan","23.45").containsEntry("netConfirmedCommissionYuan","100.00");
        assertThat(revisited.evidence().get(0).summary()).contains("确认净佣金（元） 100.00");
        assertThat(service.diagnoses(oldMatter.reviewId()).get(1).evidence()).containsExactly(oldFact);
        assertThat(jdbc.queryForObject("SELECT report_json FROM business_sales_report_version WHERE scope_key=? AND version_no=1",String.class,key.value())).isEqualTo(raw);
    }
}
