package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.util.*;

/** 现行实际私图/站内素材、原稿及原待办定位；不保存图正文、文案、原会话、渠道凭据或新权利。 */
final class MarketingHrBackgroundSource {
    private final MarketingHrPrivateOnlyScope source;
    private final HrHandoffReadSnapshot snapshot;
    private final HrHandoffLocalSourcePublication publisher;
    MarketingHrBackgroundSource(MarketingHrPrivateOnlyScope source,HrHandoffReadSnapshot snapshot,HrHandoffLocalSourcePublication publisher){
        this.source=Objects.requireNonNull(source);this.snapshot=Objects.requireNonNull(snapshot);this.publisher=Objects.requireNonNull(publisher);
    }
    HrHandoffLocalSourcePublication.Published captureAndPublish(HrHandoffDomainSourceObservation current){
        if(current==null||current.domain()!=Domain.MARKETING)throw conflict();
        return publisher.publish(current,()->local(current.target(),source.captureSnapshot(current.target(),snapshot,current::requireCurrent)));
    }
    static HrHandoffLocalSourcePublication.LocalCut local(Target target,MarketingHrPrivateOnlyScope.Cut cut){
        var families=cut.families();var links=new HashMap<String,HrHandoffStoreDraftJoin.Link>();var assets=new HashMap<String,Item>();
        for(var f:families){
            if(f.family()==Family.MARKETING_MATERIALS)for(var item:f.items())if(assets.putIfAbsent(item.opaqueRef(),item)!=null)throw conflict();
            for(var link:f.storeDraftLinks())if(links.putIfAbsent(link.item(),link)!=null)throw conflict();
        }
        if(!cut.digest().equals(sourceDigest(Domain.MARKETING,caseKey(target.source(),target.originalStore()),families)))throw conflict();
        var result=new ArrayList<HrHandoffLocalSourceIndex.Member>();
        for(var image:cut.images()){
            // 原未共享/未引用闲置私图仍逐项入账；没有查询另一作者或附加权限。
            var asset=assets.remove(MarketingHrPrivateOnlyScope.assetAlias(target,"EXTERNAL_UPLOAD",image));
            if(asset==null)throw conflict();add(result,links,Family.MARKETING_MATERIALS,asset,"PRIVATE_IMAGE",ids(image));
        }
        for(var direct:cut.directs()){
            var s=direct.source();
            var image=assets.remove(MarketingHrPrivateOnlyScope.assetAlias(target,s.kind(),s.image()));
            if(image==null)throw conflict();
            add(result,links,Family.MARKETING_MATERIALS,image,"DIRECT_IMAGE",directLocators(direct));
            if(!s.draftOnly())add(result,links,Family.MARKETING_MATERIAL_RIGHTS,s.item(),"DIRECT_PRIVATE_RIGHT",
                    directLocators(direct));
        }
        if(!assets.isEmpty())throw conflict();
        for(var draft:cut.drafts())add(result,links,Family.MARKETING_DRAFTS,draft.item(),"STORE_SAVE_DRAFT",ids(draft.content(),draft.task(),draft.reviewTask()));
        for(var trade:cut.tradeDrafts())add(result,links,Family.MARKETING_DRAFTS,trade.item(),"TRADE_DRAFT",
                ids(trade.id(),trade.revision(),trade.listing(),trade.listingVersion(),trade.basis()));
        for(var open:cut.publications().open())add(result,links,Family.MARKETING_CONFIRM,open.item(),"STATION_FOLLOWUP",ids(open.id()));
        for(var loss:cut.site().losses())add(result,links,Family.MARKETING_RIGHTS_DISPOSITION,loss.item(),"SITE_LOSS_FOLLOWUP",
                ids(loss.id(),loss.lossAt(),loss.cutoff(),loss.withdrawn()));
        // 现行原站内私用来源，没有营销部门/渠道管理权转接。
        return new HrHandoffLocalSourcePublication.LocalCut(families,result,List.of());
    }
    private static void add(List<HrHandoffLocalSourceIndex.Member> output,Map<String,HrHandoffStoreDraftJoin.Link> links,Family family,Item item,String kind,List<String> locators){
        output.add(new HrHandoffLocalSourceIndex.Member(family,item,links.get(item.opaqueRef()),kind,locators));
    }
    static List<String> directLocators(MarketingHrDirectSourceEffect.Direct direct){
        var s=direct.source();
        // 原不可变出版版、源指纹和真实配对在当前域原页中显式冻结；后续撤权不推导/恢复任何新的权利。
        return List.of(s.image().toString(),Objects.toString(s.publication(),"-"),s.hash(),s.item().opaqueRef(),s.item().versionDigest(),
                Objects.toString(s.batch(),"-"),Long.toString(s.revision()),Objects.toString(direct.upstreamApplication(),"-"));
    }
    static MarketingHrDirectSourceEffect.Source frozenDirect(HrHandoffLocalSourceIndex.Member member){
        var a=member.locators();if(a.size()!=8||!a.get(2).matches("[0-9a-f]{64}"))throw conflict();
        try{
            var image=UUID.fromString(a.get(0));long revision=Long.parseLong(a.get(6));
            if(!image.toString().equals(a.get(0))||revision<=0||!Long.toString(revision).equals(a.get(6)))throw conflict();
            return new MarketingHrDirectSourceEffect.Source(image,"-".equals(a.get(1))?null:a.get(1),a.get(2),new Item(a.get(3),a.get(4)),
                    "-".equals(a.get(5))?null:a.get(5),revision);
        }catch(IllegalArgumentException malformed){throw conflict();}
    }
    private static List<String> ids(Object... actual){return Arrays.stream(actual).filter(Objects::nonNull).map(Object::toString).toList();}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
