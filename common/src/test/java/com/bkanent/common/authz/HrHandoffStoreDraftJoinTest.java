package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class HrHandoffStoreDraftJoinTest {
    @Test void onlySameOriginalListingAndSameStoreSaveCanEnterWholeManifest(){
        var t=new Target(new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,103,105,digest("hr-original")),881,1,digest("sealed-list"));
        var link=HrHandoffStoreDraftJoin.bound(t,123,"run","request","root","resume",digest("root-body"),digest("resume-body"));
        String property=HrHandoffStoreDraftJoin.listingPointer(t,123);
        String draft=HrHandoffStoreDraftJoin.marketingPointer(property);
        var marketing=source(t,Domain.MARKETING,Family.MARKETING_DRAFTS,link,draft);
        var agent=source(t,Domain.AGENT,Family.AGENT_RECOVERY_AND_OTHER_WORK,link,digest("agent-local-pointer"));
        var listing=source(t,Domain.LISTING,Family.LISTING_APPOINTMENTS_AND_OTHER_WORK,digest("real-property-coverage"),property);
        assertDoesNotThrow(()->HrHandoffStoreDraftJoin.requirePaired(List.of(listing,marketing,agent)));
        assertThrows(AuthzException.class,()->HrHandoffStoreDraftJoin.requirePaired(List.of(listing,marketing,
                source(t,Domain.AGENT,Family.AGENT_RECOVERY_AND_OTHER_WORK,digest("another-command"),digest("another-agent")))));
        assertThrows(AuthzException.class,()->HrHandoffStoreDraftJoin.requirePaired(List.of(
                source(t,Domain.LISTING,Family.LISTING_APPOINTMENTS_AND_OTHER_WORK,digest("different-property"),
                        HrHandoffStoreDraftJoin.listingPointer(t,321)),marketing,agent)));
        assertThrows(AuthzException.class,()->HrHandoffStoreDraftJoin.requirePaired(List.of(listing,marketing,
                source(t,Domain.AGENT,Family.AGENT_RECOVERY_AND_OTHER_WORK,link,null))));
        System.out.println("HR_LINKED_ONLY_EXACT_LISTING_AND_TWO_PAIRED_ORIGINAL_DRAFT_SIDES_OK");
    }
    @Test void severalRealPairsOnSameListingAreDistinctAndEveryDomainMustMatch(){
        var t=new Target(new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,103,105,digest("hr-pair-original")),881,1,digest("sealed-multiple"));
        var property=HrHandoffStoreDraftJoin.listingPointer(t,123);
        var other=HrHandoffStoreDraftJoin.listingPointer(t,125);
        var first=digest("real saved pair A");var second=digest("real saved pair B");
        var ma=new HrHandoffStoreDraftJoin.Link(HrHandoffStoreDraftJoin.multiPointer(property,first),property,first);
        var mb=new HrHandoffStoreDraftJoin.Link(HrHandoffStoreDraftJoin.multiPointer(property,second),property,second);
        var aa=new HrHandoffStoreDraftJoin.Link(digest("agent run a"),property,first);
        var ab=new HrHandoffStoreDraftJoin.Link(digest("agent run b"),property,second);
        var market=multi(t,Domain.MARKETING,Family.MARKETING_DRAFTS,List.of(ma,mb));
        var agent=multi(t,Domain.AGENT,Family.AGENT_RECOVERY_AND_OTHER_WORK,List.of(aa,ab));
        var listing=source(t,Domain.LISTING,Family.LISTING_APPOINTMENTS_AND_OTHER_WORK,digest("listing coverage"),property);
        assertDoesNotThrow(()->HrHandoffStoreDraftJoin.requirePaired(List.of(listing,market,agent)));
        assertThrows(AuthzException.class,()->HrHandoffStoreDraftJoin.requirePaired(List.of(listing,market,
                source(t,Domain.AGENT,Family.AGENT_RECOVERY_AND_OTHER_WORK,first,aa.item()))));
        assertThrows(AuthzException.class,()->HrHandoffStoreDraftJoin.requirePaired(List.of(listing,market,
                multi(t,Domain.AGENT,Family.AGENT_RECOVERY_AND_OTHER_WORK,List.of(aa,new HrHandoffStoreDraftJoin.Link(ab.item(),other,second))))));
        assertThrows(AuthzException.class,()->HrHandoffStoreDraftJoin.requirePaired(List.of(
                source(t,Domain.LISTING,Family.LISTING_APPOINTMENTS_AND_OTHER_WORK,digest("missing original listing"),other),market,agent)));
        assertThrows(AuthzException.class,()->new FamilyCut(Family.AGENT_RECOVERY_AND_OTHER_WORK,digest("unbound certificate"),
                HrHandoffStoreDraftJoin.ordered(List.of(aa,ab)).stream().map(e->new Item(e.item(),digest("item:"+e.item()))).toList(),
                HrHandoffStoreDraftJoin.ordered(List.of(aa,ab))));
    }
    @Test void twoOriginalPropertiesNeedTheirOwnExactStorePairsAndCannotOmitEither(){
        var t=new Target(new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,103,105,digest("hr-two-homes")),881,1,digest("sealed-two-homes"));
        var one=HrHandoffStoreDraftJoin.listingPointer(t,123);
        var two=HrHandoffStoreDraftJoin.listingPointer(t,125);
        var pairOne=HrHandoffStoreDraftJoin.bound(t,123,"run1","request1","root1","resume1",digest("body1"),digest("resume1"));
        var pairTwo=HrHandoffStoreDraftJoin.bound(t,125,"run2","request2","root2","resume2",digest("body2"),digest("resume2"));
        var ma=new HrHandoffStoreDraftJoin.Link(HrHandoffStoreDraftJoin.multiPointer(one,pairOne),one,pairOne);
        var mb=new HrHandoffStoreDraftJoin.Link(HrHandoffStoreDraftJoin.multiPointer(two,pairTwo),two,pairTwo);
        var aa=new HrHandoffStoreDraftJoin.Link(digest("run 1"),one,pairOne);
        var ab=new HrHandoffStoreDraftJoin.Link(digest("run 2"),two,pairTwo);
        var m=multi(t,Domain.MARKETING,Family.MARKETING_DRAFTS,List.of(ma,mb));
        var a=multi(t,Domain.AGENT,Family.AGENT_RECOVERY_AND_OTHER_WORK,List.of(aa,ab));
        var exact=listingSource(t,List.of(one,two));
        assertDoesNotThrow(()->HrHandoffStoreDraftJoin.requirePaired(List.of(exact,m,a)));
        // 缺任一原挂牌、拿另一房的待恢复任务或交换两个对应关系均不能归档。
        for(var only:List.of(one,two))
            assertThrows(AuthzException.class,()->HrHandoffStoreDraftJoin.requirePaired(List.of(listingSource(t,List.of(only)),m,a)));
        var wrong=multi(t,Domain.AGENT,Family.AGENT_RECOVERY_AND_OTHER_WORK,List.of(
                new HrHandoffStoreDraftJoin.Link(aa.item(),two,pairOne),new HrHandoffStoreDraftJoin.Link(ab.item(),one,pairTwo)));
        assertThrows(AuthzException.class,()->HrHandoffStoreDraftJoin.requirePaired(List.of(exact,m,wrong)));
        System.out.println("HR_TWO_ORIGINAL_LISTINGS_REQUIRE_DISTINCT_EXACT_STORE_PAIRS_OK");
    }
    @Test void independentTradeUsesTypedCompletedListingAndNeverRequiresOrBorrowsAnotherAgent(){
        var t=new Target(new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,103,105,digest("trade-case")),881,1,digest("trade-manifest"));
        var pointer=HrHandoffStoreDraftJoin.completedListingPointer(t,125,4,"transfer-completion:"+digest("original-completion"));
        var witness=HrHandoffStoreDraftJoin.completedWitness(pointer);
        var ref=HrHandoffStoreDraftJoin.tradeDraftLink(digest("private-trade-original"),pointer);
        var marketing=multi(t,Domain.MARKETING,Family.MARKETING_DRAFTS,List.of(ref));
        var agent=source(t,Domain.AGENT,Family.AGENT_RECOVERY_AND_OTHER_WORK,digest("verified-vacant"),null);
        var listing=multi(t,Domain.LISTING,Family.LISTING_APPOINTMENTS_AND_OTHER_WORK,List.of(witness));
        assertDoesNotThrow(()->HrHandoffStoreDraftJoin.requirePaired(List.of(listing,marketing,agent)));
        assertThrows(AuthzException.class,()->HrHandoffStoreDraftJoin.requirePaired(List.of(listingSource(t,List.of(pointer)),marketing,agent)));
        var wrong=HrHandoffStoreDraftJoin.completedListingPointer(t,125,5,"transfer-completion:"+digest("original-completion"));
        assertThrows(AuthzException.class,()->HrHandoffStoreDraftJoin.requirePaired(List.of(
                multi(t,Domain.LISTING,Family.LISTING_APPOINTMENTS_AND_OTHER_WORK,List.of(HrHandoffStoreDraftJoin.completedWitness(wrong))),marketing,agent)));
        assertThrows(AuthzException.class,()->multi(t,Domain.AGENT,Family.AGENT_RECOVERY_AND_OTHER_WORK,List.of(ref)));
    }
    private SourceSeal listingSource(Target t,List<String> pointers){
        var chosen=Family.LISTING_APPOINTMENTS_AND_OTHER_WORK;
        var members=pointers.stream().sorted().map(x->new Item(x,digest("listing-source:"+x))).toList();
        var cuts=Arrays.stream(Family.values()).filter(f->f.domain()==Domain.LISTING)
                .map(f->new FamilyCut(f,digest(f.name()),f==chosen?members:List.of())).toList();
        return new SourceSeal(Domain.LISTING,caseKey(t.source(),t.originalStore()),UUID.randomUUID(),cuts,50,54,"fixture-scope",null);
    }
    private SourceSeal multi(Target t,Domain d,Family selected,List<HrHandoffStoreDraftJoin.Link> raw){
        var links=HrHandoffStoreDraftJoin.ordered(raw);
        var items=links.stream().map(l->new Item(l.item(),digest("item:"+l.item()))).toList();
        var cuts=Arrays.stream(Family.values()).filter(f->f.domain()==d).map(f->f==selected?
                new FamilyCut(f,HrHandoffStoreDraftJoin.coverage(links),items,links):new FamilyCut(f,digest(f.name()),List.of())).toList();
        return new SourceSeal(d,caseKey(t.source(),t.originalStore()),UUID.randomUUID(),cuts,50,54,"fixture-scope",null);
    }
    private SourceSeal source(Target t,Domain d,Family selected,String revision,String item){
        var members=Arrays.stream(Family.values()).filter(f->f.domain()==d)
            .map(f->new FamilyCut(f,f==selected?revision:digest(f.name()),
                    f==selected&&item!=null?List.of(new Item(item,digest(f.name()+":"+item))):List.of())).toList();
        return new SourceSeal(d,caseKey(t.source(),t.originalStore()),UUID.randomUUID(), members,50,54,"fixture-scope",null);
    }
}
