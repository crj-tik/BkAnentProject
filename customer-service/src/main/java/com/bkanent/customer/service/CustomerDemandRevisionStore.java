package com.bkanent.customer.service;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.workflow.MatchingHardCriteria;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 正式需求版本真源。旧原档只记录当前观察事实，不反推历史或预算单位。 */
@Service
public class CustomerDemandRevisionStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public CustomerDemandRevisionStore(JdbcTemplate jdbc,ObjectMapper json){this.jdbc=jdbc;this.json=json;}

    public record Baseline(long version,ObjectNode snapshot,ObjectNode compatibility,String hash) {}

    /** 必须在业务方法已核真实原买方权限后调用；初始观察与真实旧档在同一行锁下取得。 */
    @Transactional
    public Baseline observe(long id){
        var lease=A2aCredentialContext.required();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService()))throw conflict();
        String operation=lease.requireDelegatedOperation();
        if(!"customer.match.own".equals(operation)&&!"customer.match.all".equals(operation))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var current=initialize(id,"OBSERVED_LEGACY",null);
        lease.verify();
        return current;
    }

    /** 当前原会话读回只校验已经存在的正式真源，不因查看而建立新档案版本。 */
    public Baseline requireExistingForHttp(long id){
        requireTransaction();
        AuthzRequestScope.requireCurrent();
        var physical=physical(id);var current=current(id);
        if(current==null||!current.compatibility().equals(physical))throw conflict();
        return current;
    }

    /** 原有实际档案创建/编辑是已获准的显式业务写，不是匹配过程的需求修正。 */
    public void created(long id){
        requireTransaction();
        AuthzRequestScope.requireOperation("customer.create");
        initialize(id,"PROFILE_CREATE",Long.toString(AuthzRequestScope.actorId()));
    }

    public void beforeEdit(com.bkanent.customer.entity.CustomerEntity expected){
        requireTransaction();
        // 原有权限判定之后取得原档实际锁；若等待期间经办变化，不用此前已读取的旧身份提交。
        var rows=jdbc.query("SELECT owner_user_id,broker_id FROM customer_profile WHERE id=? AND profile_type='CUSTOMER' AND deleted=0 FOR UPDATE",
                (rs,n)->java.util.Arrays.asList(rs.getObject(1,Long.class),rs.getObject(2,Long.class)),expected.getId());
        if(rows.size()!=1||!rows.get(0).equals(java.util.Arrays.asList(expected.getOwnerUserId(),expected.getBrokerId())))throw conflict();
        initialize(expected.getId(),"OBSERVED_LEGACY",null);
    }

    public void afterEdit(long id){
        requireTransaction();
        var next=physical(id);
        var old=current(id);
        if(old==null)throw conflict();
        if(old.compatibility().equals(next))return;
        long version=Math.addExact(old.version(),1L);
        append(id,version,old.version(),"PROFILE_EDIT",Long.toString(AuthzRequestScope.actorId()),next);
        if(jdbc.update("UPDATE customer_demand_current SET demand_version=? WHERE customer_id=? AND demand_version=?",
                version,id,old.version())!=1)throw conflict();
    }

    private Baseline initialize(long id,String kind,String actor){
        var value=physical(id);
        var current=current(id);
        if(current!=null){
            // 不把既有指针与不一致的业务原档静默合并，更不能猜造修订历史。
            if(!current.compatibility().equals(value))throw conflict();
            return current;
        }
        append(id,1L,null,kind,actor,value);
        if(jdbc.update("INSERT INTO customer_demand_current(customer_id,demand_version) VALUES(?,1)",id)!=1)throw conflict();
        var formal=formal(value);return new Baseline(1L,formal,value,hash(formal));
    }

    private ObjectNode physical(long id){
        var rows=jdbc.query("""
            SELECT intention,preferred_area,preferred_layout,budget_min,budget_max,preferred_area_min,preferred_area_max
            FROM customer_profile WHERE id=? AND profile_type='CUSTOMER' AND deleted=0 FOR UPDATE
            """,(rs,n)->{
                var value=json.createObjectNode();
                value.put("intention",rs.getString(1));value.put("regionExpression",rs.getString(2));
                value.put("layoutExpression",rs.getString(3));value.put("budgetLowerRaw",decimal(rs.getBigDecimal(4)));
                value.put("budgetUpperRaw",decimal(rs.getBigDecimal(5)));
                // 旧数据未持久化金额单位，不能仅凭前端标签换算已有全部记录。
                value.put("budgetUnit","UNKNOWN");
                value.put("areaLowerSquareMetres",decimal(rs.getBigDecimal(6)));
                value.put("areaUpperSquareMetres",decimal(rs.getBigDecimal(7)));
                return value;
            },id);
        if(rows.size()!=1)throw conflict();
        return rows.get(0);
    }

    private Baseline current(long id){
        var rows=jdbc.query("""
            SELECT r.demand_version,r.snapshot_json,r.snapshot_hash,r.compatibility_json,r.compatibility_hash
            FROM customer_demand_current c JOIN customer_demand_revision r
            ON r.customer_id=c.customer_id AND r.demand_version=c.demand_version WHERE c.customer_id=? FOR UPDATE
            """,(rs,n)->{
                var value=parse(rs.getString(2));String digest=rs.getString(3);
                var compatibility=parse(rs.getString(4));
                if(!hash(value).equals(digest)||!hash(compatibility).equals(rs.getString(5))||rs.getLong(1)<1)throw conflict();
                return new Baseline(rs.getLong(1),value,compatibility,digest);
            },id);
        if(rows.size()>1)throw conflict();
        if(rows.isEmpty()){
            if(!jdbc.queryForList("SELECT demand_version FROM customer_demand_revision WHERE customer_id=? ORDER BY demand_version DESC LIMIT 1 FOR UPDATE",Long.class,id).isEmpty())throw conflict();
            return null;
        }
        return rows.get(0);
    }

    private void append(long id,long version,Long previous,String kind,String actor,ObjectNode compatibility){
        var snapshot=formal(compatibility);
        if(jdbc.update("""
            INSERT INTO customer_demand_revision(customer_id,demand_version,previous_version,source_kind,actor_id,
            snapshot_json,snapshot_hash,compatibility_json,compatibility_hash,observed_at_ms) VALUES(?,?,?,?,?,?,?,?,?,?)
            """,id,version,previous,kind,actor,snapshot.toString(),hash(snapshot),compatibility.toString(),hash(compatibility),System.currentTimeMillis())!=1)throw conflict();
    }

    /** 正式 DemandSnapshot 与旧列的原始证据一起保留。旧预算单位、自由区域和未确证硬户型不猜。 */
    private ObjectNode formal(ObjectNode original){
        var value=json.createObjectNode();
        var regions=value.putArray("regionRefs");String region=original.path("regionExpression").textValue();
        if(MatchingHardCriteria.preciseRegion(region))regions.add(MatchingHardCriteria.normalize(region));
        value.putNull("budgetLowerYuan");value.putNull("budgetUpperYuan");value.putNull("exactLayout");
        String preferred=original.path("layoutExpression").textValue();
        value.put("preferredLayout",preferred==null||preferred.isBlank()?null:preferred);
        value.putNull("preferredArea");
        String low=original.path("areaLowerSquareMetres").textValue(),high=original.path("areaUpperSquareMetres").textValue();
        if(low!=null||high!=null){
            var min=low==null?null:new BigDecimal(low);var max=high==null?null:new BigDecimal(high);
            if((min==null||min.signum()>=0)&&(max==null||max.signum()>0)&&(min==null||max==null||min.compareTo(max)<=0)){
                var area=value.putObject("preferredArea");
                if(min!=null)area.put("minimumSquareMetres",low);
                if(max!=null)area.put("maximumSquareMetres",high);
            }
        }
        String intention=original.path("intention").textValue();
        value.put("intention",intention==null||intention.isBlank()?null:intention);
        return value;
    }

    private ObjectNode parse(String value){
        try{if(json.readTree(value) instanceof ObjectNode object)return object;}
        catch(Exception invalid){throw conflict();}
        throw conflict();
    }
    private static String decimal(BigDecimal value){return value==null?null:value.stripTrailingZeros().toPlainString();}
    private static String hash(ObjectNode value){return AuthzCanonicalHash.bodyHash(value.toString().getBytes(StandardCharsets.UTF_8));}
    private static void requireTransaction(){if(!TransactionSynchronizationManager.isActualTransactionActive())throw conflict();}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
