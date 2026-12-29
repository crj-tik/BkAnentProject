package com.bkanent.business.sales;

import com.bkanent.business.sales.security.SalesReportAccess;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.SalesReportScopeReceipt;
import com.bkanent.common.sales.SalesReportFacts;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

import static com.bkanent.business.sales.SalesReportModel.*;

/** 现有经营服务共享一个真实事实计算器；榜单从全店真实获权集合排序后再分页。 */
@Service
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix="platform-operations.sales",name="enabled",havingValue="true")
public class SalesReportService {
    private final SalesReportAccess access;
    private final SalesReportRepository repository;
    public SalesReportService(SalesReportAccess access,SalesReportRepository repository){
        this.access=access;this.repository=repository;
    }
    public Snapshot current(String month,SalesReportScopeReceipt.Scope scope){return update(month,scope,null);}
    public Snapshot refresh(String month,SalesReportScopeReceipt.Scope scope,Refresh body){
        if(body==null||body.requestId()==null||!body.requestId().matches("[A-Za-z0-9._:-]{1,96}"))throw invalid();
        return update(month,scope,body.requestId());
    }
    private Snapshot update(String period,SalesReportScopeReceipt.Scope type,String requestId){
        month(period);rejectRanking(type);
        for(int retry=0;retry<2;retry++){
            var scope=access.authorize(period,type);var key=Key.of(scope);
            if(requestId!=null){
                var old=repository.priorRefresh(key,scope.actor(),requestId);
                if(old!=null){fresh(scope);return old;}
            }
            long base=repository.headVersion(key);
            long eventEpoch=repository.eventEpoch(key);
            // 跨域网络调用不持本地数据库锁。读取前取报告版本，提交点重新比较，禁止迟到结果覆盖新报告。
            var facts=access.read(scope);
            var values=SalesReportCalculator.calculate(scope,facts);
            String watermark=SalesReportCalculator.periodWatermark(facts,values);
            fresh(scope);
            try{
                return repository.lock(key,()->{
                    if(requestId!=null){
                        var old=repository.priorRefresh(key,scope.actor(),requestId);
                        if(old!=null){fresh(scope);return old;}
                    }
                    // 事件在读源期间到达时，重读真实源，不能提交错过原期变更的快照。
                    if(!repository.eventEpochCurrent(key,eventEpoch))throw new Changed();
                    long current=repository.headVersion(key);
                    var latest=repository.latest(key);
                    if(current!=base&&(latest==null||!latest.snapshot().factWatermark().equals(watermark)
                            ||!Objects.equals(latest.snapshot().currentStoreRef(),storeRef(scope))))throw new Changed();
                    fresh(scope);
                    var published=repository.publish(key,storeRef(scope),watermark,Instant.ofEpochMilli(facts.observedAtMs()),values);
                    if(requestId!=null)repository.recordRefresh(key,scope.actor(),requestId,published.version());
                    // 仅真实签名来源的当前、精确范围成为自动复核对象，与报告发布原子提交。
                    repository.bindProjection(key,facts.projectionRef(),facts.scopeKey(),scope.storeOrg(),scope.storeBusiness(),Instant.now().toEpochMilli());
                    fresh(scope); // 作用域短票到期整笔回滚；重试须重新获取真实授权和源。
                    return published;
                });
            }catch(Changed changed){/* 不复用过时结果，有限次从真实源重读。 */}
        }
        throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }
    public ReportPage versions(String month,SalesReportScopeReceipt.Scope type,Long before,int limit){
        month(month);rejectRanking(type);limit(limit);
        var scope=access.authorize(month,type);var result=repository.page(Key.of(scope),before,limit);fresh(scope);return result;
    }
    public Snapshot version(String month,SalesReportScopeReceipt.Scope type,long version){
        month(month);rejectRanking(type);var scope=access.authorize(month,type);
        var answer=repository.version(Key.of(scope),version);fresh(scope);
        if(answer==null)throw new NotFound();
        return answer;
    }
    private static void rejectRanking(SalesReportScopeReceipt.Scope scope){
        if(scope==null||"RANKING_STORE".equals(scope.name()))throw invalid();
    }
    private static void fresh(SalesReportScopeReceipt scope){
        if(Instant.now().getEpochSecond()>=scope.expiresAtEpochSecond())throw new AuthzException(AuthzErrorCode.EXPIRED);
    }
    private static String storeRef(SalesReportScopeReceipt scope){
        return "PERSONAL".equals(scope.target().scope().name())&&scope.storeOrg()!=null?
                Long.toString(scope.storeOrg()):null;
    }
    public RankPage rank(String month,Metric metric,String before,int limit){
        month(month);limit(limit);
        if(metric==null)throw invalid();
        var scope=access.authorize(month,SalesReportScopeReceipt.Scope.RANKING_STORE);var facts=access.read(scope);
        var rows=new ArrayList<RankItem>();
        // 名单只来自Auth现时稳定标识；在店且实际BROKER才能参加。未知来源不进入名次。
        var reasons=new TreeSet<String>(facts.unknownReasons());
        for(var member:scope.members()){
            if(member.brokerId()==null)continue;
            var values=SalesReportCalculator.calculate(month,"PERSONAL",member.userId(),scope.storeOrg(),scope.storeBusiness(),facts.facts(),List.copyOf(reasons));
            rows.add(new RankItem(Long.toString(member.userId()),member.displayName(),null,values.metrics()));
        }
        rows.sort(Comparator.comparing((RankItem it)->it.metrics().value(metric),Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparingLong(it->Long.parseLong(it.employeeRef())));
        BigDecimal previous=null;long atRank=0;
        for(int i=0;i<rows.size();i++){
            RankItem it=rows.get(i);BigDecimal value=it.metrics().value(metric);
            Long rank=null;
            if(value!=null){if(previous==null||value.compareTo(previous)!=0)atRank=i+1L;rank=atRank;previous=value;}
            rows.set(i,new RankItem(it.employeeRef(),it.displayName(),rank,it.metrics()));
        }
        // 水位包含现时名单、源事实、当前指标；续页源变化显式冲突而非拼接不同排行榜。
        var rankBinding=new ArrayList<Object>(List.of("sales-ranking-v2",facts.scopeKey(),facts.sourceWatermark(),RULE_VERSION,metric));
        for(var member:scope.members()){rankBinding.add(member.userId());rankBinding.add(member.brokerId());rankBinding.add(member.displayName());}
        String watermark=SalesReportFacts.digest(rankBinding);
        int offset=0;
        if(before!=null){
            String[] cursor;
            try{cursor=new String(Base64.getUrlDecoder().decode(before),StandardCharsets.UTF_8).split("\\|",-1);}
            catch(RuntimeException e){throw invalid();}
            if(cursor.length!=2)throw invalid();
            if(!watermark.equals(cursor[0]))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            for(int i=0;i<rows.size();i++)if(rows.get(i).employeeRef().equals(cursor[1])){offset=i+1;break;}
            if(offset==0)throw invalid();
        }
        int end=Math.min(rows.size(),offset+limit);var items=List.copyOf(rows.subList(offset,end));
        String next=end<rows.size()?Base64.getUrlEncoder().withoutPadding().encodeToString(
                (watermark+"|"+items.get(items.size()-1).employeeRef()).getBytes(StandardCharsets.UTF_8)):null;
        fresh(scope);
        return new RankPage(month,Long.toString(scope.storeOrg()),metric,RULE_VERSION,Instant.ofEpochMilli(facts.observedAtMs()),
                watermark,List.copyOf(reasons),items,next);
    }
    private static class Changed extends RuntimeException {}
    public static class NotFound extends RuntimeException {}
}
