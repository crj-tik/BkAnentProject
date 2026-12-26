package com.bkanent.common.authz;

import java.util.List;
import java.util.Objects;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;

/** 同案已冻结清单的内部技术分页。这里不产生授权、不写业务、不代表域已准备。 */
public final class HrHandoffBatchPlan {
    private final Target target;
    private final List<FamilyCut> cuts;

    private HrHandoffBatchPlan(Target target, List<FamilyCut> cuts) {
        this.target=target;
        this.cuts=cuts;
    }

    public static HrHandoffBatchPlan fromFrozenManifest(Target target,String manifest) {
        return new HrHandoffBatchPlan(target,HrHandoffAuthorityRpc.parseManifest(target,manifest));
    }

    /** 即使该族确证为空，也保留一张带覆盖证据的空页；缺族不能代替空。 */
    public record Page(Family family,String coverageRevision,int from,int total,List<Item> items,String digest) implements java.io.Serializable {
        public Page {
            Objects.requireNonNull(family);
            AuthzContract.hash(coverageRevision);AuthzContract.hash(digest);
            if(from<0||total<0||from>total||items==null||items.size()>HrHandoffJdbcPages.PAGE_SIZE
                    ||from%HrHandoffJdbcPages.PAGE_SIZE!=0||items.size()!=Math.min(HrHandoffJdbcPages.PAGE_SIZE,total-from)
                    ||(total>0&&from==total))throw conflict();
            items=List.copyOf(items);
        }
        public boolean last(){return from+items.size()==total;}
    }

    public Page page(Family family,int from) {
        if(family==null||from<0||from%HrHandoffJdbcPages.PAGE_SIZE!=0)throw conflict();
        var cut=cuts.get(family.ordinal());
        if(cut.family()!=family)throw conflict();
        int total=cut.items().size();
        if(from>total||(total>0&&from==total))throw conflict();
        int end=from+Math.min(HrHandoffJdbcPages.PAGE_SIZE,total-from);
        var items=cut.items().subList(from,end);
        // 分页标识仅用于同版原工作进度，不替代原清单根或域实际回执。
        return page(target,family,cut.coverageRevision(),from,total,items);
    }

    // Auth按本库实际已验域页重新构造同一旧根技术页；不从协调器提供的页摘要推导授权。
    public static Page fromVerifiedSourcePage(Target target,HrHandoffManifestPage actual){
        if(target==null||actual==null||!target.binding().equals(actual.target()))throw conflict();
        return page(target,actual.family(),actual.coverage(),actual.from(),actual.total(),actual.items());
    }
    public static boolean canonicalPage(Target target,Page actual){
        return target!=null&&actual!=null&&actual.equals(page(target,actual.family(),actual.coverageRevision(),actual.from(),actual.total(),actual.items()));
    }
    private static Page page(Target target,Family family,String coverage,int from,int total,List<Item> items){
        var digest=digest("hr-handoff:batch-page:v1\n"+target.binding()+"\n"+family.name()+"\n"
                +coverage+"\n"+from+"\n"+total+"\n"+String.join("\n",items.stream().map(Item::canonical).toList()));
        return new Page(family,coverage,from,total,items,digest);
    }

    /** 只给指定域生成工作顺序，不把域内结束当作全案完成。 */
    public Page first(Domain domain) {
        if(domain==null)throw conflict();
        for(var family:Family.values())if(family.domain()==domain)return page(family,0);
        throw conflict();
    }

    public java.util.Optional<Page> next(Domain domain,Page previous) {
        if(domain==null||previous==null||previous.family().domain()!=domain||!matches(previous))throw conflict();
        if(!previous.last())return java.util.Optional.of(page(previous.family(),Math.addExact(previous.from(),previous.items().size())));
        int next=previous.family().ordinal()+1;
        var families=Family.values();
        return next<families.length&&families[next].domain()==domain
                ?java.util.Optional.of(page(families[next],0)):java.util.Optional.empty();
    }

    /** 域内从零开始的稳定页序号，按原族序和技术页大小计算，不扫描实际项目内容。 */
    public int sequence(Page candidate) {
        if(!matches(candidate))throw conflict();
        int n=0;
        for(var family:Family.values()){
            if(family.domain()!=candidate.family().domain())continue;
            if(family==candidate.family())return Math.addExact(n,candidate.from()/HrHandoffJdbcPages.PAGE_SIZE);
            int count=cuts.get(family.ordinal()).items().size();
            n=Math.addExact(n,count==0?1:1+(count-1)/HrHandoffJdbcPages.PAGE_SIZE);
        }
        throw conflict();
    }

    /** 读回持久页时再与原清单精确比较，不能只凭数量或摘要标签前进。 */
    public boolean matches(Page candidate) {
        if(candidate==null)return false;
        try{return page(candidate.family(),candidate.from()).equals(candidate);}
        catch(AuthzException bad){return false;}
    }

    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
