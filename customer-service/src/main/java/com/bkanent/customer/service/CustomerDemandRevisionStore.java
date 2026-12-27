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

    /** 只供当前结束冲突预览读取已从真实当前运行头核定的基线版本，不提供历史搜索。 */
    public Baseline requireBoundVersionForPreview(long id,long version){
        requireTransaction();AuthzRequestScope.requireCurrent();
        var rows=jdbc.query("""
            SELECT demand_version,snapshot_json,snapshot_hash,compatibility_json,compatibility_hash
            FROM customer_demand_revision WHERE customer_id=? AND demand_version=? FOR UPDATE
            """,(rs,n)->{
                var snapshot=parse(rs.getString(2));var compatibility=parse(rs.getString(4));
                if(!hash(snapshot).equals(rs.getString(3))||!hash(compatibility).equals(rs.getString(5)))throw conflict();
                return new Baseline(rs.getLong(1),snapshot,compatibility,rs.getString(3));
            },id,version);
        if(rows.size()!=1)throw conflict();
        return rows.get(0);
    }

    /** 明确结束不补造初始基线：该基线应已由真实原运行建立。 */
    public Baseline requireExistingForFinalize(long id){
        requireTransaction();
        var lease=A2aCredentialContext.required();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService()))
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        String operation=lease.requireDelegatedOperation();
        if(!"customer.update.own".equals(operation)&&!"customer.update.all".equals(operation))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var actual=physical(id);var current=current(id);
        if(current==null||!current.compatibility().equals(actual))throw conflict();
        lease.verify();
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

    public void afterEdit(long id,String expectedVersion){
        requireTransaction();
        var next=physical(id);
        var old=current(id);
        if(old==null)throw conflict();
        if(expectedVersion!=null&&!Long.toString(old.version()).equals(expectedVersion))throw conflict();
        if(old.compatibility().equals(next))return;
        boolean closed=authoritative(id);
        if(closed&&expectedVersion==null)throw conflict();
        // 未改的正式字段保持原值；旧表单不能覆盖多区域、独立硬户型、未投影的精确金额等事实。
        var snap=old.snapshot().deepCopy();
        var mapped=formal(next);
        var prior=old.compatibility();
        for(var spec:java.util.List.of(new String[]{"regionExpression","regionRefs"},new String[]{"layoutExpression","preferredLayout"},
                new String[]{"intention","intention"})){
            if(sameDemand(prior.get(spec[0]),next.get(spec[0])))continue;
            var original=snap.path(spec[1]);
            if(closed&&((original.isArray()&&original.size()>1)||(original.isTextual()&&prior.path(spec[0]).isNull())))throw conflict();
            if(closed&&"regionRefs".equals(spec[1])&&next.path(spec[0]).isTextual()&&mapped.path(spec[1]).isEmpty())throw conflict();
            snap.set(spec[1],mapped.path(spec[1]).deepCopy());
        }
        for(var dir:java.util.List.of("Lower","Upper")){
            String legacy="budget"+dir+"Raw",key="budget"+dir+"Yuan";
            if(sameDemand(prior.get(legacy),next.get(legacy)))continue;
            if(closed&&snap.path(key).isTextual()&&prior.path(legacy).isNull())throw conflict();
            // 原表单合同以万元录入；未明确按新版本编辑的历史原数值仍不推定单位。
            String number=next.path(legacy).textValue();
            snap.put(key,expectedVersion!=null&&number!=null?decimal(new BigDecimal(number).movePointRight(4)):null);
        }
        var area=old.snapshot().path("preferredArea").isObject()
                ?(ObjectNode)old.snapshot().path("preferredArea").deepCopy():json.createObjectNode();
        for(var pair:java.util.List.of(new String[]{"areaLowerSquareMetres","minimumSquareMetres"},new String[]{"areaUpperSquareMetres","maximumSquareMetres"})){
            if(sameDemand(prior.get(pair[0]),next.get(pair[0])))continue;
            if(closed&&area.has(pair[1])&&prior.path(pair[0]).isNull())throw conflict();
            if(next.path(pair[0]).isNull())area.remove(pair[1]);else area.set(pair[1],next.path(pair[0]));
        }
        if(area.isEmpty())snap.putNull("preferredArea");else snap.set("preferredArea",area);
        for(var amounts:java.util.List.of(new String[]{"/budgetLowerYuan","/budgetUpperYuan"},new String[]{"/preferredArea/minimumSquareMetres","/preferredArea/maximumSquareMetres"})){
            var lo=snap.at(amounts[0]);var hi=snap.at(amounts[1]);
            if(lo.isTextual()&&hi.isTextual()&&new BigDecimal(lo.asText()).compareTo(new BigDecimal(hi.asText()))>0)throw conflict();
        }
        long version=Math.addExact(old.version(),1L);
        append(id,version,old.version(),expectedVersion==null?"PROFILE_EDIT":"VERSIONED_PROFILE_EDIT",Long.toString(AuthzRequestScope.actorId()),next,snap);
        if(jdbc.update("UPDATE customer_demand_current SET demand_version=? WHERE customer_id=? AND demand_version=?",
                version,id,old.version())!=1)throw conflict();
    }

    public record Committed(boolean updated,long version,java.util.List<String> changedFields) {}

    /** 由明确结束的同一锁事务调用。正式快照、实际兼容列与当前指针不能分开提交。 */
    public Committed commitFinal(long id,Baseline expected,ObjectNode snapshot,ObjectNode compatibility,long observedAt){
        requireTransaction();
        var lease=A2aCredentialContext.required();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService()))throw conflict();
        String operation=lease.requireDelegatedOperation();
        if(!"customer.update.own".equals(operation)&&!"customer.update.all".equals(operation))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var actual=requireExistingForFinalize(id);
        if(actual.version()!=expected.version()||!actual.hash().equals(expected.hash()))throw conflict();
        var changed=new java.util.ArrayList<String>();
        for(String field:java.util.List.of("regionRefs","budgetLowerYuan","budgetUpperYuan","exactLayout","preferredLayout","preferredArea","intention")){
            if(!sameDemand(actual.snapshot().get(field),snapshot.get(field)))changed.add(field);
        }
        if(changed.isEmpty()){
            // 最终恢复到同一正式状态，只生成真实结束回执，原档和版本均不动。
            lease.verify();return new Committed(false,actual.version(),java.util.List.of());
        }
        if(jdbc.update("""
            UPDATE customer_profile SET intention=?,preferred_area=?,preferred_layout=?,budget_min=?,budget_max=?,
            preferred_area_min=?,preferred_area_max=?,updated_at=CURRENT_TIMESTAMP
            WHERE id=? AND profile_type='CUSTOMER' AND deleted=0
            """,compatibility.path("intention").textValue(),compatibility.path("regionExpression").textValue(),
                compatibility.path("layoutExpression").textValue(),numeric(compatibility,"budgetLowerRaw"),
                numeric(compatibility,"budgetUpperRaw"),numeric(compatibility,"areaLowerSquareMetres"),
                numeric(compatibility,"areaUpperSquareMetres"),id)!=1)throw conflict();
        // 不能让数据库隐式截断/舍入，实际读回必须等于可无损的准备投影。
        var persisted=physical(id);
        if(!persisted.equals(compatibility))throw conflict();
        long version=Math.addExact(actual.version(),1L);
        if(jdbc.update("""
            INSERT INTO customer_demand_revision(customer_id,demand_version,previous_version,source_kind,actor_id,
            snapshot_json,snapshot_hash,compatibility_json,compatibility_hash,observed_at_ms) VALUES(?,?,?,?,?,?,?,?,?,?)
            """,id,version,actual.version(),"CONVERSATION_FINALIZE",lease.authorizationContext().actorId(),
            snapshot.toString(),hash(snapshot),persisted.toString(),hash(persisted),observedAt)!=1)throw conflict();
        if(jdbc.update("UPDATE customer_demand_current SET demand_version=? WHERE customer_id=? AND demand_version=?",
                version,id,actual.version())!=1)throw conflict();
        lease.verify();
        return new Committed(true,version,java.util.List.copyOf(changed));
    }

    /** 仅改写本次变更对应的旧列；无法精确表达时留空，不以截断、拼接或舍入伪造旧值。 */
    public static ObjectNode project(Baseline base,ObjectNode snapshot){
        var out=base.compatibility().deepCopy();
        var old=base.snapshot();
        if(!sameDemand(old.get("regionRefs"),snapshot.get("regionRefs"))){
            var regions=snapshot.path("regionRefs");
            out.put("regionExpression",regions.size()==1?regions.get(0).textValue():null);
        }
        if(!sameDemand(old.get("preferredLayout"),snapshot.get("preferredLayout"))){
            String soft=snapshot.path("preferredLayout").textValue();
            out.put("layoutExpression",soft!=null&&soft.codePointCount(0,soft.length())<=64?soft:null);
        }
        for(String direction:java.util.List.of("Lower","Upper")){
            String key="budget"+direction+"Yuan";
            if(!sameDemand(old.get(key),snapshot.get(key)))
                out.put("budget"+direction+"Raw",legacyNumber(snapshot.path(key).textValue(),4,12));
        }
        if(!sameDemand(old.get("preferredArea"),snapshot.get("preferredArea"))){
            var area=snapshot.path("preferredArea");
            out.put("areaLowerSquareMetres",legacyNumber(area.path("minimumSquareMetres").textValue(),0,10));
            out.put("areaUpperSquareMetres",legacyNumber(area.path("maximumSquareMetres").textValue(),0,10));
        }
        if(!sameDemand(old.get("intention"),snapshot.get("intention")))
            out.put("intention",snapshot.path("intention").textValue());
        return out;
    }

    private static String legacyNumber(String value,int shift,int digits){
        if(value==null)return null;
        var n=new BigDecimal(value).movePointLeft(shift).stripTrailingZeros();
        return n.scale()<=2&&n.abs().compareTo(BigDecimal.TEN.pow(digits-2))<0?decimal(n):null;
    }

    /** 已由调用入口校验原买方权属；同步读取现行版本，不写初始基线、不枚举历史。 */
    public Baseline published(long id){
        var rows=jdbc.query("""
            SELECT r.demand_version,r.snapshot_json,r.snapshot_hash,r.compatibility_json,r.compatibility_hash
            FROM customer_demand_current c LEFT JOIN customer_demand_revision r ON r.customer_id=c.customer_id
            AND r.demand_version=c.demand_version WHERE c.customer_id=?
            """,(rs,n)->{
                var snapshot=parse(rs.getString(2));var comp=parse(rs.getString(4));
                if(!hash(snapshot).equals(rs.getString(3))||!hash(comp).equals(rs.getString(5)))throw conflict();
                return new Baseline(rs.getLong(1),snapshot,comp,rs.getString(3));
            },id);
        if(rows.size()>1)throw conflict();
        return rows.isEmpty()?null:rows.get(0);
    }

    private static boolean sameDemand(com.fasterxml.jackson.databind.JsonNode one,com.fasterxml.jackson.databind.JsonNode two){
        if(one==null||two==null)return one==two;
        // JSON同值不受数据库解析IntNode/LongNode区别影响，其他字段仍逐值严格核实。
        return one.equals((a,b)->a.isNumber()&&b.isNumber()?a.decimalValue().compareTo(b.decimalValue()):a.equals(b)?0:1,two);
    }

    private static BigDecimal numeric(ObjectNode value,String field){
        String text=value.path(field).textValue();return text==null?null:new BigDecimal(text);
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
        append(id,version,previous,kind,actor,compatibility,formal(compatibility));
    }

    public Baseline publishedForMatching(long id){
        // 历史观察初版尚未正式确认，不改变首次匹配的来源，避免观察本身改变运行指纹。
        return authoritative(id)?published(id):null;
    }
    private boolean authoritative(long id){
        // 明确版本的原表单编辑和首次会话完成，任一均以正式结构为唯一读取来源。
        if(!jdbc.queryForList("SELECT demand_version FROM customer_demand_revision WHERE customer_id=? AND source_kind='VERSIONED_PROFILE_EDIT' LIMIT 1",Long.class,id).isEmpty())return true;
        return !jdbc.queryForList("SELECT closure_id FROM customer_demand_commit_receipt WHERE customer_id=? LIMIT 1",String.class,id).isEmpty();
    }
    private void append(long id,long version,Long previous,String kind,String actor,ObjectNode compatibility,ObjectNode snapshot){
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
