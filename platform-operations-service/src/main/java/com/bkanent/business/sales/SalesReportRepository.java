package com.bkanent.business.sales;

import com.bkanent.common.sales.SalesBusinessEvent;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import static com.bkanent.business.sales.SalesReportModel.*;

/** 报告头按可信资源串行提交；跨域源读取在锁外，提交点比较已读版本防止迟到覆盖。 */
@Repository
public class SalesReportRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    public SalesReportRepository(JdbcTemplate jdbc,ObjectMapper json,org.springframework.transaction.PlatformTransactionManager transactions){
        this.jdbc=jdbc;this.json=json;this.tx=new TransactionTemplate(transactions);
    }
    public record Stored(Snapshot snapshot,List<SourceRef> sources){}
    public <T> T lock(Key key,Supplier<T> work){return lock(key,true,work);}
    public <T> T lockExisting(Key key,Supplier<T> work){return lock(key,false,work);}
    private <T> T lock(Key key,boolean create,Supplier<T> work){
        return tx.execute(status->{
            if(create)jdbc.update("""
                INSERT INTO business_sales_report_head(scope_key,business_month,scope_kind,company_id,scope_ref,store_org_id,store_business_id,latest_version)
                VALUES(?,?,?,?,?,?,?,0) ON DUPLICATE KEY UPDATE scope_key=scope_key
                """,key.value(),key.month(),key.scope(),key.company(),key.ref(),key.storeOrg(),key.storeBusiness());
            var actual=jdbc.queryForObject("""
                SELECT company_id,scope_ref,business_month,scope_kind,store_org_id,store_business_id
                  FROM business_sales_report_head WHERE scope_key=? FOR UPDATE
                """,(rs,n)->new Key(key.value(),rs.getString("business_month"),rs.getString("scope_kind"),
                    rs.getLong("company_id"),rs.getLong("scope_ref"),rs.getObject("store_org_id",Long.class),rs.getObject("store_business_id",Long.class)),key.value());
            if(!key.equals(actual))throw invalid();
            return work.get();
        });
    }
    public long headVersion(Key key){
        var rows=jdbc.query("SELECT latest_version FROM business_sales_report_head WHERE scope_key=?",(rs,n)->rs.getLong(1),key.value());
        return rows.isEmpty()?0L:rows.get(0);
    }
    public Stored latest(Key key) {
        var rows=jdbc.query("""
            SELECT v.report_json,v.source_refs_json
              FROM business_sales_report_head h JOIN business_sales_report_version v
                ON v.scope_key=h.scope_key AND v.version_no=h.latest_version
             WHERE h.scope_key=?
            """,(rs,n)->stored(rs.getString(1),rs.getString(2)),key.value());
        return rows.isEmpty()?null:rows.get(0);
    }
    public Snapshot version(Key key,long version){
        if(version<1)throw invalid();
        var rows=jdbc.query("SELECT report_json FROM business_sales_report_version WHERE scope_key=? AND version_no=?",
                (rs,n)->parse(rs.getString(1),Snapshot.class),key.value(),version);
        return rows.isEmpty()?null:rows.get(0);
    }
    public ReportPage page(Key key,Long before,int limit){
        long cursor=before==null?Long.MAX_VALUE:before;
        if(cursor<1)throw invalid();
        var rows=jdbc.query("""
            SELECT report_json FROM business_sales_report_version WHERE scope_key=? AND version_no<?
             ORDER BY version_no DESC LIMIT ?
            """,(rs,n)->parse(rs.getString(1),Snapshot.class),key.value(),cursor,limit+1);
        boolean more=rows.size()>limit;var items=List.copyOf(rows.subList(0,Math.min(rows.size(),limit)));
        return new ReportPage(items,more?Long.toString(items.get(items.size()-1).version()):null);
    }
    public Snapshot priorRefresh(Key key,long actor,String requestId){
        var rows=jdbc.query("""
            SELECT v.report_json FROM business_sales_report_request r JOIN business_sales_report_version v
                ON v.scope_key=r.scope_key AND v.version_no=r.result_version
              WHERE r.scope_key=? AND r.actor_id=? AND r.request_id=?
            """,(rs,n)->parse(rs.getString(1),Snapshot.class),key.value(),actor,requestId);
        return rows.isEmpty()?null:rows.get(0);
    }
    public void recordRefresh(Key key,long actor,String requestId,long version){
        jdbc.update("""
            INSERT INTO business_sales_report_request(scope_key,actor_id,request_id,result_version)
            VALUES(?,?,?,?)
            """,key.value(),actor,requestId,version);
    }
    public Snapshot publish(Key key,String storeRef,String watermark,Instant at,Calculated values){
        Stored old=latest(key);
        Snapshot previous=old==null?null:old.snapshot();
        if(previous!=null&&previous.ruleVersion()==RULE_VERSION&&previous.factWatermark().equals(watermark)
                &&java.util.Objects.equals(previous.currentStoreRef(),storeRef))return previous;
        long version=previous==null?1:Math.addExact(previous.version(),1);
        // 来源投影版本和业务动作独立；重复刷新同水位返回原版，事实真正变更才新增。
        Snapshot snapshot=new Snapshot(UUID.randomUUID().toString(),previous==null?null:previous.reportId(),
                key.month(),key.scope(),Long.toString(key.ref()),storeRef,version,RULE_VERSION,at,watermark,values.metrics(),
                values.current(),values.other(),values.unknownReasons(),
                SalesReportCalculator.changes(old==null?List.of():old.sources(),values.sources()));
        jdbc.update("""
            INSERT INTO business_sales_report_version(scope_key,version_no,report_id,previous_report_id,calculated_ms,rule_version,
              fact_watermark,report_json,source_refs_json) VALUES(?,?,?,?,?,?,?,?,?)
            """,key.value(),version,snapshot.reportId(),snapshot.previousReportRef(),at.toEpochMilli(),RULE_VERSION,watermark,
                write(snapshot),write(values.sources()));
        int n=jdbc.update("UPDATE business_sales_report_head SET latest_version=? WHERE scope_key=? AND latest_version=?",
                version,key.value(),version-1);
        if(n!=1)throw new IllegalStateException("SALES_REPORT_HEAD_CONFLICT");
        return snapshot;
    }
    private static final long IDLE=Long.MAX_VALUE;
    private static final long RETRY_MS=60_000L;
    private static final long LEASE_MS=15_000L;
    public record Claim(Key key,long baseVersion,String projectionRef,String sourceScopeKey,
                        Long classificationOrg,Long classificationStore,String leaseToken,long leaseUntilMs,
                        long generation,long eventEpoch){}
    private record Candidate(Key key,long baseVersion,String ref,String sourceKey,Long org,Long store,long generation,long epoch){}
    private record PeriodWork(String month,long generation){}
    private record Inbox(String eventId,long company,String periods,String routes,int periodCursor,String scopeCursor,String state){}
    /** 正常受权报告发布同一头锁事务登记。旧注册行的定时到期值不再是回算触发器。 */
    public void bindProjection(Key key,String ref,String sourceKey,Long classificationOrg,Long classificationStore,long now){
        if(ref==null||!UUID.fromString(ref).toString().equals(ref)||sourceKey==null||!sourceKey.matches("[a-f0-9]{64}")
                ||headVersion(key)<=0||("COMPANY".equals(key.scope())?(classificationOrg!=null||classificationStore!=null)
                :(classificationOrg==null||classificationOrg<=0||classificationStore==null||classificationStore<=0))
                ||"STORE".equals(key.scope())&&(!Objects.equals(key.storeOrg(),classificationOrg)||!Objects.equals(key.storeBusiness(),classificationStore)))
            throw invalid();
        var existing=jdbc.queryForList("SELECT projection_ref FROM business_sales_report_refresh WHERE scope_key=? FOR UPDATE",String.class,key.value());
        if(existing.isEmpty()){
            jdbc.update("""
                INSERT INTO business_sales_report_refresh(scope_key,projection_ref,projection_scope_key,classification_store_org,
                  classification_store_business,next_refresh_ms,lease_token,lease_until_ms,last_check_state)
                VALUES(?,?,?,?,?,?,NULL,NULL,'SUCCEEDED')
                """,key.value(),ref,sourceKey,classificationOrg,classificationStore,IDLE);
        }else{
            // 正常读取重新核真实范围；不清除事件任务，旧任务提交会核当前登记及头版本。
            jdbc.update("""
                UPDATE business_sales_report_refresh SET projection_ref=?,projection_scope_key=?,classification_store_org=?,
                  classification_store_business=?,next_refresh_ms=?,lease_token=NULL,lease_until_ms=NULL,last_check_state='SUCCEEDED'
                WHERE scope_key=?
                """,ref,sourceKey,classificationOrg,classificationStore,IDLE,key.value());
        }
    }
    public long eventEpoch(Key key){
        var rows=jdbc.queryForList("SELECT generation FROM business_sales_report_event_clock WHERE company_id=? AND business_month=?",
                Long.class,key.company(),key.month());
        return rows.isEmpty()?0L:rows.get(0);
    }
    private long lockEpoch(long company,String month){
        jdbc.update("""
            INSERT INTO business_sales_report_event_clock(company_id,business_month,generation)
            VALUES(?,?,0) ON DUPLICATE KEY UPDATE generation=generation
            """,company,month);
        return Objects.requireNonNull(jdbc.queryForObject("""
            SELECT generation FROM business_sales_report_event_clock WHERE company_id=? AND business_month=? FOR UPDATE
            """,Long.class,company,month));
    }
    /** 正常读与排队读提交都核原月事件进度，防未登记范围在事件到达后提交旧事实。 */
    public boolean eventEpochCurrent(Key key,long epoch){return lockEpoch(key.company(),key.month())==epoch;}

    /** 仅接入已经独立验签的消息。相同事件 ID 必须是同一业务内容，重放不会推进水位。 */
    void acceptVerifiedEvent(SalesBusinessEvent.Event event,long now){
        var months=new TreeSet<>(event.months());var routes=new TreeSet<>(event.routingKeys());
        String eventHash=SalesBusinessEvent.payloadHash(event);
        tx.executeWithoutResult(status->{
            // 单独事件行锁保证同时到达的多次MQ投递只登记一次；月锁按固定顺序取得。
            jdbc.update("""
                INSERT INTO business_sales_report_event_inbox(event_id,event_hash,company_id,periods_json,routing_json,
                  period_cursor,scope_cursor,state,received_ms,completed_ms) VALUES(?,?,?,NULL,NULL,0,NULL,'PENDING',?,NULL)
                ON DUPLICATE KEY UPDATE event_id=event_id
                """,event.eventId(),eventHash,event.companyId(),now);
            var previous=jdbc.queryForObject("""
                SELECT event_hash,periods_json FROM business_sales_report_event_inbox WHERE event_id=? FOR UPDATE
                """,(rs,n)->Arrays.asList(rs.getString(1),rs.getString(2)),event.eventId());
            if(previous==null||!eventHash.equals(previous.get(0)))throw new IllegalStateException("SALES_EVENT_ID_CONFLICT");
            if(previous.get(1)!=null)return;
            var periods=new ArrayList<PeriodWork>();
            for(String month:months){
                long generation=Math.addExact(lockEpoch(event.companyId(),month),1);
                if(jdbc.update("UPDATE business_sales_report_event_clock SET generation=? WHERE company_id=? AND business_month=?",
                        generation,event.companyId(),month)!=1)throw new IllegalStateException("SALES_EVENT_CLOCK_CONFLICT");
                periods.add(new PeriodWork(month,generation));
            }
            if(jdbc.update("UPDATE business_sales_report_event_inbox SET periods_json=?,routing_json=? WHERE event_id=?",
                    write(periods),write(routes),event.eventId())!=1)throw new IllegalStateException("SALES_EVENT_INBOX_CONFLICT");
        });
    }

    /** 每次最多推进有限事件页；只枚举该事件明确公司/原月的已登记报告，不生成新范围。 */
    public int fanoutEvents(long now,int maxPages,int pageSize){
        if(maxPages<1||maxPages>20||pageSize<1||pageSize>100)throw invalid();
        int processed=0;
        for(int page=0;page<maxPages;page++){
            boolean done=Boolean.TRUE.equals(tx.execute(status->{
                var ids=jdbc.queryForList("""
                    SELECT event_id FROM business_sales_report_event_inbox WHERE state='PENDING'
                    ORDER BY received_ms,event_id LIMIT 1
                    """,String.class);
                if(ids.isEmpty())return false;
                Inbox row=jdbc.queryForObject("""
                    SELECT event_id,company_id,periods_json,routing_json,period_cursor,scope_cursor,state
                      FROM business_sales_report_event_inbox WHERE event_id=? FOR UPDATE
                    """,(rs,n)->new Inbox(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),
                        rs.getInt(5),rs.getString(6),rs.getString(7)),ids.get(0));
                if(row==null||!"PENDING".equals(row.state()))return false;
                var periods=readList(row.periods(),new TypeReference<List<PeriodWork>>(){});
                var routes=new HashSet<>(readList(row.routes(),new TypeReference<List<String>>(){}));
                if(row.periodCursor()<0||row.periodCursor()>=periods.size())throw new IllegalStateException("SALES_EVENT_INBOX_INVALID");
                var period=periods.get(row.periodCursor());
                var keys=jdbc.query("""
                    SELECT h.scope_key,h.business_month,h.scope_kind,h.company_id,h.scope_ref,h.store_org_id,h.store_business_id
                      FROM business_sales_report_head h JOIN business_sales_report_refresh r ON r.scope_key=h.scope_key
                     WHERE h.company_id=? AND h.business_month=? AND h.latest_version>0 AND h.scope_key>?
                     ORDER BY h.scope_key LIMIT ?
                    """,(rs,n)->new Key(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4),rs.getLong(5),
                        rs.getObject(6,Long.class),rs.getObject(7,Long.class)),row.company(),period.month(),
                        row.scopeCursor()==null?"":row.scopeCursor(),pageSize);
                for(var key:keys)if(matches(key,routes))enqueue(key,period.generation(),now);
                if(keys.size()==pageSize){
                    jdbc.update("UPDATE business_sales_report_event_inbox SET scope_cursor=? WHERE event_id=?",
                            keys.get(keys.size()-1).value(),row.eventId());
                }else if(row.periodCursor()+1<periods.size()){
                    jdbc.update("UPDATE business_sales_report_event_inbox SET period_cursor=?,scope_cursor=NULL WHERE event_id=?",
                            row.periodCursor()+1,row.eventId());
                }else{
                    jdbc.update("UPDATE business_sales_report_event_inbox SET state='DONE',completed_ms=? WHERE event_id=?",now,row.eventId());
                }
                return true;
            }));
            if(!done)break;processed++;
        }
        return processed;
    }
    private boolean matches(Key key,Set<String> routes){
        return switch(key.scope()){
            case "COMPANY" -> routes.contains(SalesBusinessEvent.companyRoute(key.company()));
            case "PERSONAL" -> routes.contains(SalesBusinessEvent.personalRoute(key.company(),key.ref()));
            case "STORE" -> key.storeOrg()!=null&&key.storeBusiness()!=null&&
                (routes.contains(SalesBusinessEvent.storeRoute(key.company(),key.storeOrg(),key.storeBusiness()))
                    ||routes.contains(SalesBusinessEvent.allStoresRoute(key.company())));
            default -> false;
        };
    }
    private void enqueue(Key key,long generation,long now){
        jdbc.update("""
            INSERT INTO business_sales_report_event_task(scope_key,requested_generation,processed_generation,next_due_ms,
              lease_token,lease_until_ms,last_check_state) VALUES(?,?,0,?,NULL,NULL,'PENDING')
            ON DUPLICATE KEY UPDATE scope_key=scope_key
            """,key.value(),generation,now);
        var current=jdbc.queryForObject("""
            SELECT requested_generation,processed_generation FROM business_sales_report_event_task WHERE scope_key=? FOR UPDATE
            """,(rs,n)->List.of(rs.getLong(1),rs.getLong(2)),key.value());
        if(current==null)throw new IllegalStateException("SALES_EVENT_TASK_MISSING");
        if(generation>current.get(0)){
            // 较迟到的旧消息不能覆盖新任务；新消息保留已有租约，交付终点再核当前事件进度。
            jdbc.update("""
                UPDATE business_sales_report_event_task SET requested_generation=?,next_due_ms=?,last_check_state='PENDING'
                WHERE scope_key=?
                """,generation,now,key.value());
        }
    }
    public List<Claim> claimDue(long now,int limit){
        if(limit<1||limit>20)throw invalid();
        return tx.execute(status->{
            var candidates=jdbc.query("""
                SELECT h.scope_key,h.business_month,h.scope_kind,h.company_id,h.scope_ref,h.store_org_id,h.store_business_id,h.latest_version,
                  r.projection_ref,r.projection_scope_key,r.classification_store_org,r.classification_store_business,t.requested_generation,c.generation
                FROM business_sales_report_event_task t JOIN business_sales_report_head h ON h.scope_key=t.scope_key
                  JOIN business_sales_report_refresh r ON r.scope_key=t.scope_key
                  JOIN business_sales_report_event_clock c ON c.company_id=h.company_id AND c.business_month=h.business_month
                WHERE t.requested_generation>t.processed_generation AND t.next_due_ms<=? AND (t.lease_until_ms IS NULL OR t.lease_until_ms<=?)
                ORDER BY t.next_due_ms,t.scope_key LIMIT ?
                """,(rs,n)->new Candidate(new Key(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4),rs.getLong(5),
                     rs.getObject(6,Long.class),rs.getObject(7,Long.class)),rs.getLong(8),rs.getString(9),rs.getString(10),
                     rs.getObject(11,Long.class),rs.getObject(12,Long.class),rs.getLong(13),rs.getLong(14)),now,now,limit);
            var out=new ArrayList<Claim>();
            for(var row:candidates){
                String token=UUID.randomUUID().toString();long until=now+LEASE_MS;
                int claimed=jdbc.update("""
                    UPDATE business_sales_report_event_task SET lease_token=?,lease_until_ms=?,last_check_state='PROCESSING'
                    WHERE scope_key=? AND requested_generation=? AND requested_generation>processed_generation AND next_due_ms<=?
                      AND (lease_until_ms IS NULL OR lease_until_ms<=?)
                    """,token,until,row.key().value(),row.generation(),now,now);
                if(claimed==1)out.add(new Claim(row.key(),row.baseVersion(),row.ref(),row.sourceKey(),row.org(),row.store(),
                        token,until,row.generation(),row.epoch()));
            }
            return List.copyOf(out);
        });
    }
    public boolean claimCurrent(Claim claim,long now){
        if(now>=claim.leaseUntilMs()||headVersion(claim.key())!=claim.baseVersion()
                ||!eventEpochCurrent(claim.key(),claim.eventEpoch()))return false;
        // 头锁保护当前登记，任务行锁保护租约及进度，远程调用不持有任何这些锁。
        var registered=jdbc.query("""
            SELECT projection_ref,projection_scope_key,classification_store_org,classification_store_business
              FROM business_sales_report_refresh WHERE scope_key=? FOR UPDATE
            """,(rs,n)->Arrays.asList(rs.getString(1),rs.getString(2),rs.getObject(3,Long.class),rs.getObject(4,Long.class)),claim.key().value());
        if(registered.size()!=1||!registered.get(0).equals(Arrays.asList(claim.projectionRef(),claim.sourceScopeKey(),
                claim.classificationOrg(),claim.classificationStore())))return false;
        return !jdbc.queryForList("""
            SELECT scope_key FROM business_sales_report_event_task
              WHERE scope_key=? AND lease_token=? AND lease_until_ms>? AND requested_generation=? AND requested_generation>processed_generation FOR UPDATE
            """,String.class,claim.key().value(),claim.leaseToken(),now,claim.generation()).isEmpty();
    }
    public void finishClaim(Claim claim,long now,boolean success){
        if(success){
            if(jdbc.update("""
                UPDATE business_sales_report_event_task SET processed_generation=?,next_due_ms=?,lease_token=NULL,
                    lease_until_ms=NULL,last_check_state='SUCCEEDED'
                WHERE scope_key=? AND requested_generation=? AND lease_token=? AND lease_until_ms>?
                """,claim.generation(),IDLE,claim.key().value(),claim.generation(),claim.leaseToken(),now)!=1)
                throw new IllegalStateException("SALES_EVENT_TASK_LEASE_CONFLICT");
        }else {
            // 新的事件仍按原样保留；旧任务失败只释放自身租约，不能覆盖后来者。
            jdbc.update("""
                UPDATE business_sales_report_event_task SET next_due_ms=CASE WHEN requested_generation>? THEN ? ELSE ? END,
                    lease_token=NULL,lease_until_ms=NULL,last_check_state='SOURCE_UNAVAILABLE'
                WHERE scope_key=? AND lease_token=?
                """,claim.generation(),now,now+RETRY_MS,claim.key().value(),claim.leaseToken());
        }
    }
    public void releaseClaim(Claim claim,long now){
        jdbc.update("""
            UPDATE business_sales_report_event_task SET next_due_ms=?,lease_token=NULL,lease_until_ms=NULL,last_check_state='PENDING'
            WHERE scope_key=? AND lease_token=?
            """,now,claim.key().value(),claim.leaseToken());
    }

    private <T>T readList(String payload,TypeReference<T> type){
        try{return json.readValue(payload,type);}catch(Exception e){throw new IllegalStateException("SALES_EVENT_DATA_INVALID");}
    }
    private Stored stored(String snapshot,String sources){
        try{return new Stored(parse(snapshot,Snapshot.class),json.readValue(sources,new TypeReference<List<SourceRef>>(){}));}
        catch(Exception e){throw new IllegalStateException("SALES_REPORT_DATA_INVALID");}
    }
    private <T>T parse(String payload,Class<T> type){
        try{return json.readValue(payload,type);}catch(Exception e){throw new IllegalStateException("SALES_REPORT_DATA_INVALID");}
    }
    private String write(Object value){
        try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException("SALES_REPORT_DATA_INVALID");}
    }
}
