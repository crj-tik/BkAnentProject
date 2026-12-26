package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class HrHandoffBatchPlanTest {
    @Test void sameFrozenCasePagesIncludeAllItemsAndExplicitEmptyFamilies() {
        var ref=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,103,105,digest("original"));
        var seals=new ArrayList<SourceSeal>();
        var all=new ArrayList<Item>();
        for(var domain:Domain.values()){
            var cuts=new ArrayList<FamilyCut>();
            for(var family:Family.values())if(family.domain()==domain){
                var items=new ArrayList<Item>();
                if(family==Family.CUSTOMER_PROFILES){
                    for(int i=1;i<=257;i++)items.add(new Item(String.format("%064x",i),digest("profile:"+i)));
                    all.addAll(items);
                }
                cuts.add(new FamilyCut(family,digest("coverage:"+family.name()),items));
            }
            seals.add(new SourceSeal(domain,caseKey(ref,881),UUID.randomUUID(),cuts,100,108,"test",null));
        }
        var manifest=HrHandoffAuthorityRpc.manifest(ref,881,seals);
        var target=new Target(ref,881,1,digest(manifest));
        var plan=HrHandoffBatchPlan.fromFrozenManifest(target,manifest);
        var observed=new ArrayList<Item>();
        for(int from=0;;from+=HrHandoffJdbcPages.PAGE_SIZE){
            var page=plan.page(Family.CUSTOMER_PROFILES,from);
            assertTrue(plan.matches(page));assertEquals(257,page.total());
            observed.addAll(page.items());
            if(page.last())break;
        }
        assertEquals(all,observed);
        var cursor=plan.first(Domain.CUSTOMER);
        var ordered=new ArrayList<HrHandoffBatchPlan.Page>();
        for(;;){
            ordered.add(cursor);
            var next=plan.next(Domain.CUSTOMER,cursor);
            if(next.isEmpty())break;
            cursor=next.orElseThrow();
        }
        assertEquals(7,ordered.size()); // 257条五页，另两个真实空族各一页
        assertEquals(all,ordered.stream().flatMap(x->x.items().stream()).toList());
        assertEquals(Family.CUSTOMER_SCOPE_CONTINUITY,cursor.family());
        var other=plan.first(Domain.LISTING);
        assertThrows(AuthzException.class,()->plan.next(Domain.CUSTOMER,other));
        var empty=plan.page(Family.CUSTOMER_OPEN_INQUIRIES,0);
        assertTrue(empty.last());assertTrue(empty.items().isEmpty());assertTrue(plan.matches(empty));
        assertThrows(AuthzException.class,()->plan.page(Family.CUSTOMER_PROFILES,257));
        assertThrows(AuthzException.class,()->HrHandoffBatchPlan.fromFrozenManifest(target,manifest+"\n"));
        var old=plan.page(Family.CUSTOMER_PROFILES,0);
        var sameItemsNewVersion=HrHandoffBatchPlan.fromFrozenManifest(new Target(ref,881,2,digest(manifest)),manifest);
        assertFalse(sameItemsNewVersion.matches(old));
        var substituted=new HrHandoffBatchPlan.Page(old.family(),old.coverageRevision(),old.from(),old.total(),old.items(),digest("other"));
        assertFalse(plan.matches(substituted));
        var changed=new ArrayList<>(old.items());changed.set(0,all.get(64));
        assertFalse(plan.matches(new HrHandoffBatchPlan.Page(old.family(),old.coverageRevision(),old.from(),old.total(),changed,old.digest())));
    }
}
