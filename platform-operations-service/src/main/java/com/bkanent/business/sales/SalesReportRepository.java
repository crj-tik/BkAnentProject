package com.bkanent.business.sales;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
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
    public static final long REFRESH_INTERVAL_MS=60_000L;
    private static final long LEASE_MS=15_000L;
    public record Claim(Key key,long baseVersion,String projectionRef,String sourceScopeKey,
                        Long classificationOrg,Long classificationStore,String leaseToken,long leaseUntilMs){}
    private record Candidate(Key key,long baseVersion,String ref,String sourceKey,Long org,Long store){}
    /** 必须在正常受权报告发布的同一头锁事务中登记；后台没有新增报告范围的入口。 */
    public void bindProjection(Key key,String ref,String sourceKey,Long classificationOrg,Long classificationStore,long now){
        if(ref==null||!UUID.fromString(ref).toString().equals(ref)||sourceKey==null||!sourceKey.matches("[a-f0-9]{64}")
                ||headVersion(key)<=0||("COMPANY".equals(key.scope())?(classificationOrg!=null||classificationStore!=null)
                :(classificationOrg==null||classificationOrg<=0||classificationStore==null||classificationStore<=0))
                ||"STORE".equals(key.scope())&&(!java.util.Objects.equals(key.storeOrg(),classificationOrg)||!java.util.Objects.equals(key.storeBusiness(),classificationStore)))
            throw invalid();
        var existing=jdbc.queryForList("SELECT projection_ref FROM business_sales_report_refresh WHERE scope_key=? FOR UPDATE",String.class,key.value());
        if(existing.isEmpty()){
            jdbc.update("""
                INSERT INTO business_sales_report_refresh(scope_key,projection_ref,projection_scope_key,classification_store_org,
                  classification_store_business,next_refresh_ms,lease_token,lease_until_ms,last_check_state)
                VALUES(?,?,?,?,?,?,NULL,NULL,'SUCCEEDED')
                """,key.value(),ref,sourceKey,classificationOrg,classificationStore,now+REFRESH_INTERVAL_MS);
        }else{
            // 正常读取已重新核权、看过新源；清理旧租约，防止迟到后台覆盖新归店分类。
            jdbc.update("""
                UPDATE business_sales_report_refresh SET projection_ref=?,projection_scope_key=?,classification_store_org=?,
                  classification_store_business=?,next_refresh_ms=?,lease_token=NULL,lease_until_ms=NULL,last_check_state='SUCCEEDED'
                WHERE scope_key=?
                """,ref,sourceKey,classificationOrg,classificationStore,now+REFRESH_INTERVAL_MS,key.value());
        }
    }
    public List<Claim> claimDue(long now,int limit){
        if(limit<1||limit>20)throw invalid();
        return tx.execute(status->{
            var candidates=jdbc.query("""
                SELECT h.scope_key,h.business_month,h.scope_kind,h.company_id,h.scope_ref,h.store_org_id,h.store_business_id,h.latest_version,
                  r.projection_ref,r.projection_scope_key,r.classification_store_org,r.classification_store_business
                FROM business_sales_report_refresh r JOIN business_sales_report_head h ON h.scope_key=r.scope_key
                WHERE h.latest_version>0 AND r.next_refresh_ms<=? AND (r.lease_until_ms IS NULL OR r.lease_until_ms<=?)
                ORDER BY r.next_refresh_ms,r.scope_key LIMIT ?
                """,(rs,n)->new Candidate(new Key(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4),rs.getLong(5),
                     rs.getObject(6,Long.class),rs.getObject(7,Long.class)),rs.getLong(8),rs.getString(9),rs.getString(10),
                     rs.getObject(11,Long.class),rs.getObject(12,Long.class)),now,now,limit);
            var out=new java.util.ArrayList<Claim>();
            for(var row:candidates){
                String token=UUID.randomUUID().toString();long until=now+LEASE_MS;
                int claimed=jdbc.update("""
                    UPDATE business_sales_report_refresh SET lease_token=?,lease_until_ms=?
                    WHERE scope_key=? AND projection_ref=? AND next_refresh_ms<=?
                      AND (lease_until_ms IS NULL OR lease_until_ms<=?)
                    """,token,until,row.key().value(),row.ref(),now,now);
                if(claimed==1)out.add(new Claim(row.key(),row.baseVersion(),row.ref(),row.sourceKey(),row.org(),row.store(),token,until));
            }
            return List.copyOf(out);
        });
    }
    public boolean claimCurrent(Claim claim,long now){
        if(now>=claim.leaseUntilMs()||headVersion(claim.key())!=claim.baseVersion())return false;
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM business_sales_report_refresh
              WHERE scope_key=? AND projection_ref=? AND projection_scope_key=? AND lease_token=? AND lease_until_ms>?)
            """,Boolean.class,claim.key().value(),claim.projectionRef(),claim.sourceScopeKey(),claim.leaseToken(),now));
    }
    public void finishClaim(Claim claim,long now,boolean success){
        jdbc.update("""
            UPDATE business_sales_report_refresh SET next_refresh_ms=?,lease_token=NULL,lease_until_ms=NULL,last_check_state=?
            WHERE scope_key=? AND projection_ref=? AND lease_token=?
            """,now+REFRESH_INTERVAL_MS,success?"SUCCEEDED":"SOURCE_UNAVAILABLE",
                claim.key().value(),claim.projectionRef(),claim.leaseToken());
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
