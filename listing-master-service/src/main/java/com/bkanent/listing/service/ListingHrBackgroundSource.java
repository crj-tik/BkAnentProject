package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.util.*;

/** 房源原预约、原挂牌、实际签约/候补及已完成来源引用的本库盘点定位。绝不修改历史交易。 */
final class ListingHrBackgroundSource {
    private final ListingHrVacantDomain source;
    private final HrHandoffReadSnapshot snapshot;
    private final HrHandoffLocalSourcePublication publisher;
    ListingHrBackgroundSource(ListingHrVacantDomain source,HrHandoffReadSnapshot snapshot,HrHandoffLocalSourcePublication publisher){
        this.source=Objects.requireNonNull(source);this.snapshot=Objects.requireNonNull(snapshot);this.publisher=Objects.requireNonNull(publisher);
    }
    HrHandoffLocalSourcePublication.Published captureAndPublish(HrHandoffDomainSourceObservation current){
        if(current==null||current.domain()!=Domain.LISTING)throw conflict();
        return publisher.publish(current,()->local(current));
    }
    private HrHandoffLocalSourcePublication.LocalCut local(HrHandoffDomainSourceObservation current){
        var target=current.target();var cut=source.captureSnapshot(target,snapshot,current::requireCurrent);
        var families=cut.families();var links=new HashMap<String,HrHandoffStoreDraftJoin.Link>();
        for(var f:families)for(var link:f.storeDraftLinks())if(links.putIfAbsent(link.item(),link)!=null)throw conflict();
        var result=new ArrayList<HrHandoffLocalSourceIndex.Member>();
        var work=Family.LISTING_APPOINTMENTS_AND_OTHER_WORK;
        for(var a:cut.appointments())add(result,links,work,a.item(target),"APPOINTMENT",ids(a.listing(),a.id(),a.planned()));
        for(var p:cut.properties())add(result,links,work,p.item(),"PROPERTY",ids(p.id(),p.link(),p.closedApplication()));
        // 已完成过户仅是原成交稿来源见证，不是未结订单或可再次写交易。
        for(var c:cut.completed())add(result,links,work,c.item(),"COMPLETED_TRADE_WITNESS",
                ids(c.listing(),c.draft(),c.submission(),c.application(),c.predecessor()==null?null:c.predecessor().caseRef()));
        for(var c:cut.commissions())add(result,links,work,c.item(),"COMMISSION_SIDE",
                ids(c.side().listing(),c.side().id(),c.side().t().signingId(),c.side().t().feeSide(),c.predecessor()));
        for(var c:cut.waitlist())add(result,links,work,c.item(),"WAITLIST",
                ids(c.row().listing(),c.row().id(),c.row().cycle(),c.row().sequence(),c.predecessor()));
        for(var t:cut.transfers())add(result,links,Family.LISTING_RETURNED_TRANSFER,ListingHrVacantDomain.returnedTransferItem(target,t),
                "RETURNED_TRANSFER",ids(t.origin().listing(),t.origin().signing(),t.draft(),t.closedApplication()));
        for(var s:cut.signings())add(result,links,Family.LISTING_PENDING_SIGNING,ListingHrVacantDomain.pendingSigningItem(target,s),
                "PENDING_SIGNING",ids(s.origin().listing(),s.origin().signing(),s.draft(),s.closedApplication()));
        return new HrHandoffLocalSourcePublication.LocalCut(families,result,List.of());
    }
    private static void add(List<HrHandoffLocalSourceIndex.Member> output,Map<String,HrHandoffStoreDraftJoin.Link> links,Family family,Item item,String kind,List<String> ids){
        output.add(new HrHandoffLocalSourceIndex.Member(family,item,links.get(item.opaqueRef()),kind,ids));
    }
    private static List<String> ids(Object... actual){return Arrays.stream(actual).filter(Objects::nonNull).map(Object::toString).toList();}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
