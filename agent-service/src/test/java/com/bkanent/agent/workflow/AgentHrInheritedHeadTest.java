package com.bkanent.agent.workflow;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

class AgentHrInheritedHeadTest {
    private static final String HASH="a".repeat(64);
    private static final String EFFECT="b".repeat(64);
    private static final String SECOND="c".repeat(64);
    private static final String RUN="original-run", REQUEST="original-request";
    private static Target target(UUID id,long from,long to,long shop){
        return new Target(new HrHandoffCustomerOriginRpc.CaseSource(id,11,from,to,HASH),shop,1,HASH);
    }
    @Test void nextCaseUsesOnlySignedCurrentCompletedHeadAndKeepsOriginalRows() throws Exception {
        var db=new JdbcDataSource();
        db.setURL("jdbc:h2:mem:hr-head-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var j=new JdbcTemplate(db);
        j.execute("CREATE TABLE agent_supervised_draft_workflow(run_id VARCHAR(128) PRIMARY KEY,actor_id VARCHAR(64))");
        j.execute("CREATE TABLE agent_hr_draft_original_scope(run_id VARCHAR(128),request_id VARCHAR(128),actor_id VARCHAR(64),company_id BIGINT,original_store BIGINT)");
        j.execute("CREATE TABLE agent_hr_scope_admission(kind VARCHAR(40),entry_id VARCHAR(128),actor_id BIGINT,company_id BIGINT,original_store BIGINT,ingress_digest VARCHAR(64))");
        j.execute("CREATE TABLE agent_hr_business_domain_state(case_ref VARCHAR(36),version_no BIGINT,target_digest VARCHAR(64),effect_receipt VARCHAR(64),receiver_user BIGINT,original_store BIGINT,prepared_receipt VARCHAR(64),PRIMARY KEY(case_ref,version_no))");
        j.execute("CREATE TABLE agent_hr_business_domain_items(case_ref VARCHAR(36),version_no BIGINT,original_run VARCHAR(128),original_request VARCHAR(128),family VARCHAR(32),item_ref VARCHAR(64),item_version VARCHAR(64),PRIMARY KEY(case_ref,version_no,original_run,family))");
        j.execute("CREATE TABLE agent_hr_current_member(original_run VARCHAR(128),family VARCHAR(32),case_ref VARCHAR(36),version_no BIGINT,PRIMARY KEY(original_run,family),FOREIGN KEY(case_ref,version_no,original_run,family) REFERENCES agent_hr_business_domain_items(case_ref,version_no,original_run,family))");
        var at=Clock.fixed(Instant.parse("2026-12-23T00:00:00Z"),ZoneOffset.UTC);
        var gen=KeyPairGenerator.getInstance("Ed25519");
        var mk=gen.generateKeyPair();var ak=gen.generateKeyPair();
        var market=new Pin("test-market",mk.getPublic());var signer=new Pin("test-agent",ak.getPublic());
        var ab=target(UUID.randomUUID(),42,43,881);var bc=target(UUID.randomUUID(),43,44,881);
        var cd=target(UUID.randomUUID(),44,45,881);
        j.update("INSERT INTO agent_supervised_draft_workflow VALUES(?,?)",RUN,"42");
        j.update("INSERT INTO agent_hr_draft_original_scope VALUES(?,?,?,?,?)",RUN,REQUEST,"42",11,881);
        j.update("INSERT INTO agent_hr_scope_admission VALUES('SUPERVISED_DRAFT',?,42,11,881,?)",RUN,HASH);
        j.update("INSERT INTO agent_hr_business_domain_state VALUES(?,1,?,?,43,881,?)",ab.source().caseRef().toString(),ab.binding(),EFFECT,HASH);
        j.update("INSERT INTO agent_hr_business_domain_items VALUES(?,1,?,?,'AGENT_RECOVERY_AND_OTHER_WORK',?,?)",ab.source().caseRef().toString(),RUN,REQUEST,HASH,HASH);
        var historic=j.queryForList("SELECT * FROM agent_hr_business_domain_items");
        var raw=j.queryForList("SELECT * FROM agent_supervised_draft_workflow");
        var complete=new java.util.concurrent.atomic.AtomicBoolean(false);
        var nextComplete=new java.util.concurrent.atomic.AtomicBoolean(false);
        HrHandoffEffectiveVisibilityRpc channel=q->{
            q.verify(signer,at.instant());
            assertThat(q.use()).isEqualTo(HrHandoffEffectiveVisibilityRpc.Purpose.VISIBLE_AFTER_COMPLETE);
            boolean first=q.caseRef().equals(ab.source().caseRef())&&q.version()==1&&q.target().equals(ab.binding())&&q.receipt().equals(EFFECT)&&complete.get();
            boolean next=q.caseRef().equals(bc.source().caseRef())&&q.version()==1&&q.target().equals(bc.binding())&&q.receipt().equals(SECOND)&&nextComplete.get();
            return !first&&!next?null:HrHandoffEffectiveVisibilityRpc.Proof.sign(q,at.instant(),market.id(),mk.getPrivate());
        };
        var guard=new AgentHrScopeAdmission(j,11,channel,market,signer,ak.getPrivate(),at);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(db));
        assertThatThrownBy(()->tx.execute(s->guard.lineage(bc))).isInstanceOf(AuthzException.class);
        complete.set(true);
        var prior=guard.lineage(bc).inherited().get(RUN);
        assertThat(prior.actor()).isEqualTo("42");
        assertThat(prior.receiver()).isEqualTo(43);
        assertThat(prior.request()).isEqualTo(REQUEST);
        assertThat(guard.lineage(target(UUID.randomUUID(),43,44,882)).inherited()).isEmpty();
        assertThat(guard.lineage(target(UUID.randomUUID(),42,46,881)).retired()).containsExactly(RUN);
        // 本案真实提交的对应成员和指针在同一事务写；不改先前已经核过的历史行。
        tx.executeWithoutResult(s->{
            j.update("INSERT INTO agent_hr_business_domain_state VALUES(?,1,?,?,44,881,?)",bc.source().caseRef().toString(),bc.binding(),SECOND,HASH);
            j.update("INSERT INTO agent_hr_business_domain_items VALUES(?,1,?,?,'AGENT_RECOVERY_AND_OTHER_WORK',?,?)",bc.source().caseRef().toString(),RUN,REQUEST,SECOND,HASH);
            guard.advance(bc,new AgentHrBusinessDomain.Row(Family.AGENT_RECOVERY_AND_OTHER_WORK,RUN,REQUEST,new Item(SECOND,HASH),null,null),prior);
        });
        assertThatThrownBy(()->guard.lineage(cd)).isInstanceOf(AuthzException.class);
        nextComplete.set(true);
        assertThat(guard.lineage(cd).inherited().get(RUN).actor()).isEqualTo("42");
        assertThat(guard.lineage(cd).inherited().get(RUN).ref()).isEqualTo(bc.source().caseRef().toString());
        assertThat(guard.lineage(target(UUID.randomUUID(),43,46,881)).inherited()).isEmpty();
        assertThat(j.queryForList("SELECT * FROM agent_hr_business_domain_items WHERE case_ref=?",ab.source().caseRef().toString())).isEqualTo(historic);
        assertThat(j.queryForList("SELECT * FROM agent_supervised_draft_workflow")).isEqualTo(raw);
        assertThat(j.queryForObject("SELECT COUNT(*) FROM agent_hr_business_domain_items",Integer.class)).isEqualTo(2);
        j.update("UPDATE agent_hr_business_domain_state SET effect_receipt=? WHERE case_ref=?",HASH,bc.source().caseRef().toString());
        assertThatThrownBy(()->guard.lineage(cd)).isInstanceOf(AuthzException.class);
    }
}
