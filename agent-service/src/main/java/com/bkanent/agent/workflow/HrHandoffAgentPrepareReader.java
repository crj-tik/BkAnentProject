package com.bkanent.agent.workflow;

import com.bkanent.common.authz.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 原待首次确认账源只读；不用原经办会话，不触发恢复、登陆或渠道。 */
final class HrHandoffAgentPrepareReader implements HrHandoffAgentPrepareRpc {
    private final JdbcTemplate jdbc;
    private final long company;
    private final Clock clock;
    private final String marketingId,agentId;
    private final PublicKey marketing;
    private final PrivateKey agent;
    private final boolean mysql,originalClickEnabled;
    private final SupervisedPublicationStore store;
    private final TransactionTemplate read;

    HrHandoffAgentPrepareReader(JdbcTemplate jdbc,ObjectMapper json,long company,Clock clock,
            String marketingId,PublicKey marketing,String agentId,PrivateKey agent) {
        this(jdbc,json,company,clock,marketingId,marketing,agentId,agent,false);
    }

    HrHandoffAgentPrepareReader(JdbcTemplate jdbc,ObjectMapper json,long company,Clock clock,
            String marketingId,PublicKey marketing,String agentId,PrivateKey agent,boolean originalClickEnabled) {
        this.originalClickEnabled=originalClickEnabled;
        if (company<1) throw new IllegalArgumentException("须限定同一公司");
        this.jdbc=jdbc; this.company=company; this.clock=clock; this.marketingId=marketingId; this.marketing=marketing;
        this.agentId=agentId; this.agent=agent;
        var dialect=jdbc.execute((ConnectionCallback<String>) c->c.getMetaData().getDatabaseProductName());
        mysql="MySQL".equals(dialect);
        if (!mysql && !"H2".equals(dialect)) throw unavailable();
        var manager=new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource()));
        store=new SupervisedPublicationStore(jdbc,json,manager);
        read=new TransactionTemplate(manager); read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW); read.setTimeout(4);
    }

    @Override public Reply inspect(Request request) {
        if (request==null || request.source().exactCase().company()!=company) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        request.verify(marketingId,marketing,clock.instant());
        final List<SupervisedPublicationStore.ScopedPrepare> evidence;
        try {
            evidence=read.execute(tx->{
                if (mysql && !Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only",Boolean.class))) throw unavailable();
                return store.readHrOriginalPrepare(Long.toString(request.source().exactCase().outgoing()),company,
                        Math.multiplyExact(request.expires(),1000L),64);
            });
        } catch (DataAccessException | TransactionException unreadable) { throw unavailable(); }
        var now=clock.instant(); request.verify(marketingId,marketing,now);
        if (evidence==null) return Reply.issue(request,State.UNPROVEN,List.of(),now,request.expires(),agentId,agent);
        var joins=evidence.stream().map(row->{
            var a=row.anchor();
            return new Anchor(row.department(),a.task(),a.commandHash(),a.draft(),a.revision(),a.draftHash(),a.plan(),a.planVersion(),
                    a.snapshotHash(),a.result(),row.deadline()).join(request.source());
        }).sorted().toList();
        if (joins.stream().distinct().count()!=joins.size()) return Reply.issue(request,State.UNPROVEN,List.of(),now,request.expires(),agentId,agent);
        return Reply.issue(request,State.EXACT,joins,now,request.expires(),agentId,agent);
    }

    @Override public ClickReply inspectOriginalClick(ClickRequest request) {
        if (!originalClickEnabled) throw unavailable();
        if (request==null || request.source().exactCase().company()!=company) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        request.verify(marketingId,marketing,clock.instant());
        final List<ClickFact> evidence;
        try {
            evidence=read.execute(tx->{
                if (mysql && !Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only",Boolean.class))) throw unavailable();
                return store.readHrOriginalClicks(Long.toString(request.source().exactCase().outgoing()),company,
                        Math.multiplyExact(request.expires(),1000L),64);
            });
        } catch (DataAccessException | TransactionException unreadable) { throw unavailable(); }
        var now=clock.instant(); request.verify(marketingId,marketing,now);
        if (evidence==null) return ClickReply.issue(request,State.UNPROVEN,List.of(),now,request.expires(),agentId,agent);
        var joins=evidence.stream().map(row->row.join(request.source())).sorted().toList();
        if (joins.stream().distinct().count()!=joins.size()) return ClickReply.issue(request,State.UNPROVEN,List.of(),now,request.expires(),agentId,agent);
        return ClickReply.issue(request,State.EXACT,joins,now,request.expires(),agentId,agent);
    }

    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
}
