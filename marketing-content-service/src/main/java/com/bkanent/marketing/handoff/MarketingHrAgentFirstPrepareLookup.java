package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Marketing 与 Agent 只核同案原首次待确认。匹配不允许接手人确认、登陆或外发。 */
public final class MarketingHrAgentFirstPrepareLookup {
    private final JdbcTemplate jdbc;
    private final long company;
    private final MarketingPrepareInventory local;
    private final MarketingClickInventory clicks;
    private final boolean originalClickEnabled;
    private final HrHandoffAgentPrepareRpc agent;
    private final String marketingId,agentId;
    private final PrivateKey marketingKey;
    private final PublicKey agentKey;
    private final Clock clock;
    private final boolean mysql;
    private final TransactionTemplate read;

    public MarketingHrAgentFirstPrepareLookup(JdbcTemplate jdbc,ObjectMapper mapper,long company,HrHandoffAgentPrepareRpc agent,
            String marketingId,PrivateKey marketingKey,String agentId,PublicKey agentKey,Clock clock) {
        this(jdbc,mapper,company,agent,marketingId,marketingKey,agentId,agentKey,clock,false);
    }

    public MarketingHrAgentFirstPrepareLookup(JdbcTemplate jdbc,ObjectMapper mapper,long company,HrHandoffAgentPrepareRpc agent,
            String marketingId,PrivateKey marketingKey,String agentId,PublicKey agentKey,Clock clock,boolean originalClickEnabled) {
        this.originalClickEnabled=originalClickEnabled; this.clicks=new MarketingClickInventory(jdbc,mapper);
        if (company<1) throw new IllegalArgumentException("须限定同一公司");
        this.jdbc=jdbc; this.company=company; this.local=new MarketingPrepareInventory(jdbc,mapper); this.agent=agent;
        this.marketingId=marketingId; this.marketingKey=marketingKey; this.agentId=agentId; this.agentKey=agentKey; this.clock=clock;
        var dialect=jdbc.execute((ConnectionCallback<String>) c->c.getMetaData().getDatabaseProductName());
        mysql="MySQL".equals(dialect);
        if (!mysql && !"H2".equals(dialect)) throw unavailable();
        read=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        read.setReadOnly(true); read.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW); read.setTimeout(4);
    }

    public Observation observe(UUID ref) {
        if (ref==null || TransactionSynchronizationManager.isActualTransactionActive()) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var exact=MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,company,ref);
        var subject=new HrHandoffAgentPrepareRpc.Subject(exact);
        var request=HrHandoffAgentPrepareRpc.Request.issue(subject,UUID.randomUUID(),clock.instant(),marketingId,marketingKey);
        var before=local(ref,subject,request.expires());
        if (before==null || before.isEmpty()) return Observation.unknown();
        final HrHandoffAgentPrepareRpc.Reply reply;
        try { reply=agent.inspect(request); }
        catch (AuthzException failure) { throw failure; }
        catch (RuntimeException failure) { throw unavailable(); }
        if (reply==null) throw unavailable();
        if (!exact.equals(MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,company,ref))) throw conflict();
        var after=local(ref,subject,request.expires());
        reply.verify(request,agentId,agentKey,clock.instant());
        // 一边缺证或两边不同版都保持待核；不以其中一库的空行或成功回包作为完备证明。
        if (after==null || !before.equals(after) || reply.state()!=HrHandoffAgentPrepareRpc.State.EXACT || !before.equals(reply.joins()))
            return Observation.unknown();
        return new Observation(true,before.size());
    }

    private List<String> local(UUID ref,HrHandoffAgentPrepareRpc.Subject subject,long expires) {
        try {
            return read.execute(tx->{
                if (mysql && !Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only",Boolean.class))) throw unavailable();
                if (!subject.exactCase().equals(MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,company,ref))) throw conflict();
                var at=Objects.requireNonNull(jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)",Timestamp.class)).getTime();
                var facts=local.observeOriginalPlans(subject.exactCase().outgoing(),company,at);
                if (!facts.withinBound() || facts.missing()!=0) return null;
                var joins=new ArrayList<String>();
                for (var item:facts.verified()) {
                    if (!"WAITING_CONFIRM".equals(item.stage())) continue;
                    if (item.firstWait()==null || item.firstWait().deadlineMillis()<=Math.multiplyExact(expires,1000L)) return null;
                    joins.add(item.firstWait().join(subject));
                }
                var values=joins.stream().sorted().toList();
                return values.stream().distinct().count()==values.size()?values:null;
            });
        } catch (DataAccessException | TransactionException failure) { throw unavailable(); }
    }
    ClickObservation observeOriginalClicks(UUID ref) {
        if (!originalClickEnabled) return ClickObservation.unknown();
        if (ref==null || TransactionSynchronizationManager.isActualTransactionActive()) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var exact=MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,company,ref);
        var subject=new HrHandoffAgentPrepareRpc.Subject(exact);
        var request=HrHandoffAgentPrepareRpc.ClickRequest.issue(subject,UUID.randomUUID(),clock.instant(),marketingId,marketingKey);
        var before=localClicks(ref,subject,request.expires());
        if (before==null || before.isEmpty()) return ClickObservation.unknown();
        final HrHandoffAgentPrepareRpc.ClickReply reply;
        try { reply=agent.inspectOriginalClick(request); }
        catch (AuthzException failure) { throw failure; }
        catch (RuntimeException failure) { throw unavailable(); }
        if (reply==null) throw unavailable();
        var after=localClicks(ref,subject,request.expires());
        reply.verify(request,agentId,agentKey,clock.instant());
        // 两边都须同一原部门、原人、老稿版、原计划和旧点击与处置态；任何痕迹不同不是已结或空。
        if (after==null || !before.equals(after) || reply.state()!=HrHandoffAgentPrepareRpc.State.EXACT) return ClickObservation.unknown();
        var joins=before.stream().map(a->a.join(subject)).sorted().toList();
        if (joins.stream().distinct().count()!=joins.size() || !joins.equals(reply.joins())) return ClickObservation.unknown();
        return new ClickObservation(true,redacted(before,subject,HrHandoffAgentPrepareRpc.ClickStage.ORIGINAL_WAIT_LOGIN),
                redacted(before,subject,HrHandoffAgentPrepareRpc.ClickStage.ORIGINAL_OUTCOME_UNKNOWN));
    }

    private List<HrHandoffAgentPrepareRpc.ClickFact> localClicks(UUID ref,HrHandoffAgentPrepareRpc.Subject subject,long expires) {
        try {
            return read.execute(tx->{
                if (mysql && !Boolean.TRUE.equals(jdbc.queryForObject("SELECT @@session.transaction_read_only",Boolean.class))) throw unavailable();
                if (!subject.exactCase().equals(MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,company,ref))) throw conflict();
                return clicks.readHr(subject.exactCase().outgoing(),company,Math.multiplyExact(expires,1000L));
            });
        } catch (DataAccessException | TransactionException failure) { throw unavailable(); }
    }

    private List<HrHandoffCustomerOriginRpc.ItemVersion> redacted(List<HrHandoffAgentPrepareRpc.ClickFact> rows,
            HrHandoffAgentPrepareRpc.Subject subject,HrHandoffAgentPrepareRpc.ClickStage type) {
        return rows.stream().filter(a->a.stage()==type).map(a->new HrHandoffCustomerOriginRpc.ItemVersion(
                a.stationPointer(subject),a.join(subject)))
                .sorted(java.util.Comparator.comparing(HrHandoffCustomerOriginRpc.ItemVersion::opaqueRef)).toList();
    }

    record ClickObservation(boolean matched,List<HrHandoffCustomerOriginRpc.ItemVersion> waitingLogin,
            List<HrHandoffCustomerOriginRpc.ItemVersion> outcomeUnknown) {
        static ClickObservation unknown() { return new ClickObservation(false,List.of(),List.of()); }
    }

    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    public record Observation(boolean matchingFirstPrepareSources,Integer exactFirstPrepareCount) {
        static Observation unknown() { return new Observation(false,null); }
    }
}
