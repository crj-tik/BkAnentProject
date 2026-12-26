package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import static org.junit.jupiter.api.Assertions.*;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

class HrHandoffManifestAccumulatorTest {
    @Test void independentSignedPagesRecreateExactOldManifestOnlyWhenAllFamiliesComplete() throws Exception {
        var keys=new EnumMap<Domain,KeyPair>(Domain.class);var pins=new EnumMap<Domain,Pin>(Domain.class);
        var seals=new ArrayList<SourceSeal>();
        var actual=new HrHandoffCustomerOriginRpc.CaseSource(UUID.randomUUID(),50,103,105,digest("registered"));
        var at=Instant.now();
        for(var d:Domain.values()){
            var pair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            keys.put(d,pair);pins.put(d,new Pin("domain-"+d.name().toLowerCase(Locale.ROOT),pair.getPublic()));
            var cuts=new ArrayList<FamilyCut>();
            for(var family:Family.values())if(family.domain()==d){
                var items=new ArrayList<Item>();
                if(family==Family.CUSTOMER_PROFILES)for(int i=1;i<=257;i++)items.add(new Item(String.format("%064x",i),digest("original:"+i)));
                cuts.add(new FamilyCut(family,digest("coverage:"+family.name()),items));
            }
            seals.add(new SourceSeal(d,caseKey(actual,881),UUID.randomUUID(),cuts,at.getEpochSecond(),at.getEpochSecond()+8,pins.get(d).id(),null));
        }
        var manifest=HrHandoffAuthorityRpc.manifest(actual,881,seals);
        var t=new Target(actual,881,1,digest(manifest));
        var pages=new ArrayList<HrHandoffManifestPage>();
        var captures=new EnumMap<Domain,UUID>(Domain.class);
        for(var seal:seals)captures.put(seal.domain(),seal.nonce());
        for(var domain:seals)for(var cut:domain.cuts()){
            int from=0,total=cut.items().size();
            do{
                int end=from+Math.min(HrHandoffJdbcPages.PAGE_SIZE,total-from);
                pages.add(HrHandoffManifestPage.sign(t,domain.nonce(),cut.family(),domain.stableDigest(),cut.coverageRevision(),
                        from,total,cut.items().subList(from,end),List.of(),domain.issued(),at,pins.get(domain.domain()).id(),keys.get(domain.domain()).getPrivate()));
                from=end;
            }while(from<total);
        }
        assertEquals(23,pages.size()); // 19真实族，257项这一族比原单页多四页。
        var incomplete=new HrHandoffManifestAccumulator(t,pins,captures,at);
        incomplete.accept(pages.get(0),at);
        assertThrows(AuthzException.class,incomplete::finish);
        assertThrows(AuthzException.class,()->incomplete.accept(pages.get(0),at));
        var complete=new HrHandoffManifestAccumulator(t,pins,captures,at);
        for(var page:pages)complete.accept(page,at);
        assertEquals(manifest,complete.finish());
        var wrong=new HrHandoffManifestAccumulator(new Target(actual,881,2,digest(manifest)),pins,captures,at);
        assertThrows(AuthzException.class,()->wrong.accept(pages.get(0),at));
        var unordered=new HrHandoffManifestAccumulator(t,pins,captures,at);
        assertThrows(AuthzException.class,()->unordered.accept(pages.get(1),at));
        var expired=new HrHandoffManifestAccumulator(t,pins,captures,at);
        assertThrows(AuthzException.class,()->expired.accept(pages.get(0),at.plusSeconds(8)));
        var p=pages.get(0);
        var fake=HrHandoffManifestPage.sign(t,p.capture(),p.family(),p.sourceRoot(),p.coverage(),p.from(),p.total(),p.items(),p.links(),p.observed(),
                at,pins.get(Domain.CUSTOMER).id(),keys.get(Domain.LISTING).getPrivate());
        assertThrows(AuthzException.class,()->new HrHandoffManifestAccumulator(t,pins,captures,at).accept(fake,at));
        assertThrows(AuthzException.class,()->new HrHandoffManifestAccumulator(t,pins,captures,at.plusSeconds(1)).accept(p,at));
        var otherCaptures=new EnumMap<Domain,UUID>(captures);otherCaptures.put(Domain.CUSTOMER,UUID.randomUUID());
        assertThrows(AuthzException.class,()->new HrHandoffManifestAccumulator(t,pins,otherCaptures,at).accept(p,at));
        // 初次尚无冻结根只形成候选；仍需独立两次实际域签源，且决不能冒充旧根已授权校验。
        var first=new HrHandoffManifestAccumulator.InitialCapture(actual,881,1,pins,captures,at);
        var secondCaptures=new EnumMap<Domain,UUID>(Domain.class);
        for(var d:Domain.values())secondCaptures.put(d,UUID.randomUUID());
        var second=new HrHandoffManifestAccumulator.InitialCapture(actual,881,1,pins,secondCaptures,at);
        var originalRootOnly=new HrHandoffManifestAccumulator(first.challenge(),pins,captures,at);
        assertThrows(AuthzException.class,first::finish);
        for(var oldPage:pages){
            var d=oldPage.domain();
            var one=HrHandoffManifestPage.sign(first.challenge(),captures.get(d),oldPage.family(),oldPage.sourceRoot(),oldPage.coverage(),
                    oldPage.from(),oldPage.total(),oldPage.items(),oldPage.links(),oldPage.observed(),at,pins.get(d).id(),keys.get(d).getPrivate());
            var two=HrHandoffManifestPage.sign(second.challenge(),secondCaptures.get(d),oldPage.family(),oldPage.sourceRoot(),oldPage.coverage(),
                    oldPage.from(),oldPage.total(),oldPage.items(),oldPage.links(),oldPage.observed(),at,pins.get(d).id(),keys.get(d).getPrivate());
            first.accept(one,at);second.accept(two,at);originalRootOnly.accept(one,at);
        }
        var a=first.finish();var b=second.finish();
        assertEquals(t,a.target());assertEquals(manifest,a.manifest());
        assertFalse(a.independentlySame(a));assertTrue(a.independentlySame(b));
        assertThrows(AuthzException.class,originalRootOnly::finish);

    }
}
